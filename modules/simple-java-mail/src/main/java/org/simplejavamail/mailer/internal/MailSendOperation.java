package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Arbitrates execution versus removal without completing a future or invoking application code on a deadline thread. */
final class MailSendOperation<T> implements MailSendOperations.Participants {
    private enum State { CREATED, ADMITTING, PENDING_TURN, RUNNING, WAITING_FOR_RETRY, COMPLETING, FINISHED }

    private final MailSendOperations owner;
    private final MailSendControl control;
    private final Consumer<T> success;
    private final Consumer<Throwable> failure;
    private final CompletableFuture<T> completion = new CompletableFuture<>();
    // The control monitor orders turn decisions with stop and deadline publication. No scheduler,
    // application callback or resource cleanup runs under that monitor.
    private volatile State state = State.CREATED;
    @Nullable private Turn current;
    private Supplier<T> work;
    private boolean synchronous;
    private boolean needsBorrowedWorker;
    // A close check can run on a submitting thread while the worker is releasing its participants.
    @Nullable private volatile RetryingWork<T> retryingWork;
    @Nullable private volatile MailSendRetryCoordinator.Ticket retryTicket;
    @Nullable private Supplier<MailSendTelemetryBridge.Scope> telemetryScope;

    void observeWith(final MailSendAttempt attempt) {
        if (attempt.observesTelemetry()) {
            telemetryScope = attempt::attachTelemetry;
        }
    }

    void observeWith(@Nullable final MailSendTelemetryBridge.CapturedContext context) {
        if (context != null) {
            telemetryScope = () -> MailSendTelemetryRecorder.attach(context);
        }
    }

    @Nullable
    private MailSendTelemetryBridge.Scope attachTelemetry() {
        return telemetryScope == null ? null : telemetryScope.get();
    }

    /** One physical submission per execution turn. A refused turn is parked only after its ordinary resources have been released. */
    interface RetryingWork<T> extends AutoCloseable, MailSendOperations.Participants {
        RetryResult<T> execute();
        @Nullable RuntimeException lastFailure();
        default RuntimeException retainSubmissionReceipt(final RuntimeException failure) { return failure; }
        void waiting();
        void resumed();
        default void retryScheduled(final Duration delay) { }
        default void failed() { }

        /** A retained scope and a synchronous send both wait here with the latest refusal still authoritative. */
        default void awaitRetry(final Duration delay, final MailSendControl control) {
            try {
                retryScheduled(delay);
                MailSendRetryWait.await(delay, control);
            } catch (RuntimeException failure) {
                throw control.isStopRequested() ? control.stoppedFailure(lastFailure()) : retainSubmissionReceipt(failure);
            }
            resumed();
        }

        @Override void close();
    }

    static final class RetryResult<T> {
        final T value;
        final Duration nextDelay;
        private RetryResult(final T value, final Duration nextDelay) { this.value = value; this.nextDelay = nextDelay; }
        static <T> RetryResult<T> completed(final T value) { return new RetryResult<>(value, null); }
        static <T> RetryResult<T> retry(final Duration delay) { return new RetryResult<>(null, delay); }
    }

    MailSendOperation(final MailSendOperations owner, final MailSendControl control,
            final Consumer<T> success, final Consumer<Throwable> failure, final boolean needsBorrowedWorker) {
        this.owner = owner;
        this.needsBorrowedWorker = needsBorrowedWorker;
        this.control = control;
        this.success = success;
        this.failure = failure;
        control.onStop(this::retireQueuedOperation);
    }

    MailSendControl control() {
        return control;
    }

    MailSend<T> handle() {
        return new MailSend<>(completion, control::requestCancellation);
    }

    CompletionStage<T> completion() {
        return completion;
    }

    @Override
    public boolean retains(final MailSendOperations participant) {
        final RetryingWork<T> participants = retryingWork;
        return participant == owner ? state != State.FINISHED : participants != null && participants.retains(participant);
    }

    void withinParticipants(final Runnable handoff) {
        owner.withinOperation(this, () -> {
            handoff.run();
            return null;
        });
    }

    /** A task handed to an executor is valid for one turn, even if a decorator keeps it indefinitely. */
    static final class Turn implements MailSendExecutor.WorkerTask {
        private final ReportHandoff reporting = new ReportHandoff();
        private final MailSendControl control;
        private final boolean resuming;
        @Nullable private volatile MailSendOperation<?> operation;
        @Nullable private MailSendRejectedException admissionRefusal;
        private boolean handedOffToWorker;

        private Turn(final MailSendOperation<?> operation, final boolean resuming) {
            this.operation = operation;
            this.control = operation.control;
            this.resuming = resuming;
        }

        MailSendControl control() { return control; }
        boolean isResuming() { return resuming; }
        void refusedByGate(final MailSendRejectedException refusal) { admissionRefusal = refusal; }
        void startingWorkerHandoff() { handedOffToWorker = true; }
        boolean retiredBeforeExecution() { return operation == null; }

        boolean holdPlaceUntilReporting(final MailSendAdmission admission) {
            return reporting.deferRelease(admission);
        }

        private void awaitReporting() {
            reporting.expectReport();
            operation = null;
        }

        private void reportingStarted() {
            reporting.releaseDeferredPlace();
        }

        /** The physical executor can see the failure first. A surrounding executor may then rethrow it. */
        void retryHandoffFailed(final Throwable rejection) {
            if (operation != null) {
                final MailerException explanation = new MailerException(MailFailureKind.CAPACITY,
                        "The configured executor could not resume this email's retry. "
                        + "Keep it open until the Mailer has drained, and check its admission capacity. No further submission was started.", null);
                explanation.addSuppressed(rejection);
                workerUnavailable(explanation);
            }
        }

        @Override public void workerUnavailable(final RuntimeException failure) {
            final MailSendOperation<?> send = operation;
            if (send != null) {
                send.rejectTurn(this, failure);
            }
        }

        @Override public void run() {
            final MailSendRetryCoordinator.Ticket parked = runTurn();
            if (parked != null) {
                parked.activate();
            }
        }

        @Nullable MailSendRetryCoordinator.Ticket runTurn() {
            final MailSendOperation<?> send = readOperation(this);
            return send == null ? null : send.runTurn(this);
        }

        // A worker can be paused after this volatile read. Only the later check under control
        // authorizes work. Keep the read separate so a regression can hold this exact interval.
        @Nullable static MailSendOperation<?> readOperation(final Turn turn) {
            return turn.operation;
        }
    }

    /**
     * The executor and the reporter can arrive in either order. The executor supplies the real gate,
     * even behind a borrowed facade. The second arrival releases the place without nesting locks.
     */
    private static final class ReportHandoff {
        private static final Runnable AWAITING_REPORT = () -> { };
        private final AtomicReference<Runnable> release = new AtomicReference<>();

        void expectReport() {
            release.set(AWAITING_REPORT);
        }

        boolean deferRelease(final MailSendAdmission admission) {
            return release.get() == AWAITING_REPORT && release.compareAndSet(AWAITING_REPORT, admission::reportingStarted);
        }

        void releaseDeferredPlace() {
            final Runnable deferred = release.getAndSet(null);
            if (deferred != null && deferred != AWAITING_REPORT) {
                deferred.run();
            }
        }
    }

    void schedule(final Supplier<T> action) {
        schedule(action, null, null);
    }

    void schedule(final Supplier<T> action, @Nullable final MailSendAdmission.Place place, @Nullable final MailSendAttempt attempt) {
        final Turn turn = new Turn(this, false);
        synchronized (control) {
            work = action;
            current = turn;
            state = State.ADMITTING;
        }
        try {
            control.checkStopped();
            owner.schedule(this, turn, place);
            synchronized (control) {
                if (current != turn || state != State.ADMITTING) {
                    return;
                }
                state = State.PENDING_TURN;
            }
            if (control.isStopRequested()) {
                retireQueuedOperation();
            }
        } catch (RuntimeException | Error rejection) {
            finishRejectedAdmission(turn, rejection, attempt);
            if (rejection instanceof Error) {
                throw (Error) rejection;
            }
        }
    }

    private void finishRejectedAdmission(final Turn turn, final Throwable rejection, @Nullable final MailSendAttempt attempt) {
        // A caller-runs executor may already have started or even finished the operation.
        synchronized (control) {
            if (current != turn || state != State.ADMITTING) {
                return;
            }
            control.freezeFailure();
            turn.operation = null;
            current = null;
            state = State.COMPLETING;
        }
        final boolean callerRefused = !turn.handedOffToWorker && rejection instanceof RejectedExecutionException;
        final Throwable cause = callerRefused
                ? new MailSendRejectedException(AsyncQueueRejectionReason.EXECUTOR_REJECTED, rejection)
                : rejection;
        final Throwable failure = cause instanceof RuntimeException ? control.translateFailure((RuntimeException) cause) : cause;
        if (attempt != null && failure instanceof MailSendRejectedException
                && (rejection == turn.admissionRefusal || callerRefused)) {
            attempt.admissionRejected(((MailSendRejectedException) failure).getReason());
        }
        owner.withinOperation(this, () -> finish(null, failure));
    }

    T executeSync(final Supplier<T> action) {
        work = action;
        synchronous = true;
        synchronized (control) {
            state = State.RUNNING;
        }
        return executeWork();
    }

    /** Return this turn's retry ticket so the executor can activate it after giving back the worker's place. */
    @Nullable
    private MailSendRetryCoordinator.Ticket runTurn(final Turn turn) {
        synchronized (control) {
            if (current != turn) {
                return null;
            }
            turn.operation = null;
            current = null;
            state = State.RUNNING;
        }
        try {
            executeWork();
            return retryTicket;
        } catch (RuntimeException ignored) {
            // The exact failure is already on the result and has been reported to the observer.
            return null;
        }
    }

    private T executeWork() {
        return owner.withinOperation(this, this::executeAndComplete);
    }

    private boolean finishRunningTurn() {
        synchronized (control) {
            if (state != State.RUNNING) {
                return false;
            }
            state = State.COMPLETING;
            return true;
        }
    }

    private T executeAndComplete() {
        releaseRetryTicket();
        final T result;
        try (MailSendTelemetryBridge.Scope ignored = attachTelemetry()) {
            control.checkStopped();
            result = work.get();
        } catch (RuntimeException | Error cause) {
            final Throwable terminal = retainRefusalWhenStopped(cause);
            if (finishRunningTurn()) {
                finish(null, terminal);
            }
            if (terminal instanceof Error) { throw (Error) terminal; }
            throw (RuntimeException) terminal;
        }
        // A parked turn leaves completion to the retry or a stop request.
        if (finishRunningTurn()) {
            final Throwable cleanupFailure = finish(result, null);
            if (cleanupFailure instanceof RuntimeException) { throw (RuntimeException) cleanupFailure; }
            if (cleanupFailure instanceof Error) { throw (Error) cleanupFailure; }
        }
        return result;
    }

    private Throwable retainRefusalWhenStopped(final Throwable cause) {
        if (retryingWork == null || !(cause instanceof RuntimeException)) {
            return cause;
        }
        return SubmissionEvidence.retainRefusalOnStop((RuntimeException) cause, retryingWork.lastFailure(), control);
    }

    T executeRetrying(final RetryingWork<T> action) {
        retryingWork = action;
        work = this::resumeRetrying;
        return resumeRetrying();
    }

    private T resumeRetrying() {
        retryingWork.resumed();
        for (;;) {
            control.checkStopped();
            final RetryResult<T> result = retryingWork.execute();
            if (result.nextDelay == null) {
                return result.value;
            }
            retryingWork.waiting();
            if (!synchronous) {
                parkRetry(result.nextDelay);
                return null;
            }
            retryingWork.awaitRetry(result.nextDelay, control);
        }
    }

    private void parkRetry(final Duration delay) {
        final MailSendRetryCoordinator.Ticket ticket;
        try {
            ticket = owner.reserveRetry(this, delay);
        } catch (RuntimeException unavailableCapacity) {
            throw finalRetryAdmissionFailure(unavailableCapacity);
        }
        retryTicket = ticket;
        owner.updateRetryDemand(retryingWork, true);
        retryingWork.retryScheduled(delay);
        // No attempt state is mutated after publishing WAITING. A cancellation completion may now release the replay snapshot.
        synchronized (control) {
            state = State.WAITING_FOR_RETRY;
        }
        if (control.isStopRequested()) {
            retireQueuedOperation();
        }
    }

    void resume(final MailSendRetryCoordinator.Ticket ticket) {
        final Turn turn;
        synchronized (control) {
            if (state != State.WAITING_FOR_RETRY || retryTicket != ticket) {
                return;
            }
            turn = new Turn(this, true);
            current = turn;
            state = State.PENDING_TURN;
        }
        try {
            control.checkStopped();
            owner.schedule(this, turn, null);
        } catch (RuntimeException | Error rejection) {
            turn.retryHandoffFailed(rejection);
        }
    }

    void retryTimerRejected(final MailSendRetryCoordinator.Ticket ticket, final RuntimeException rejection) {
        final boolean stopped;
        synchronized (control) {
            if (state != State.WAITING_FOR_RETRY || retryTicket != ticket) {
                return;
            }
            stopped = control.freezeFailure();
            claimReport();
        }
        reportRetryFailure(null, rejection, stopped);
    }

    // Both worker loss and an executor throwing after inline execution identify the original turn.
    private void rejectTurn(final Turn turn, final RuntimeException rejection) {
        final boolean stopped;
        synchronized (control) {
            if (current != turn) {
                return;
            }
            stopped = control.freezeFailure();
            claimReport();
        }
        if (turn.isResuming()) {
            reportRetryFailure(turn, rejection, stopped);
        } else {
            reportUnstarted(turn, control.translateFailure(rejection));
        }
    }

    private void reportRetryFailure(@Nullable final Turn turn, final RuntimeException rejection, final boolean stopped) {
        final RuntimeException refusal = retryingWork.lastFailure();
        if (stopped) {
            reportUnstarted(turn, control.translateKnownFailure(refusal));
        } else {
            refusal.addSuppressed(rejection);
            reportUnstarted(turn, refusal);
        }
    }

    private RuntimeException finalRetryAdmissionFailure(final RuntimeException rejection) {
        final RuntimeException refusal = retryingWork.lastFailure();
        if (control.freezeFailure()) {
            return control.translateKnownFailure(refusal);
        }
        // Admission/resumption failure did not produce another SMTP result. Keep the genuine refusal primary and explain why retrying stopped.
        refusal.addSuppressed(rejection);
        return control.translateKnownFailure(refusal);
    }

    private void releaseRetryTicket() {
        final MailSendRetryCoordinator.Ticket ticket = retryTicket;
        if (ticket != null) {
            retryTicket = null;
            owner.updateRetryDemand(retryingWork, false);
            try {
                ticket.close();
            } catch (RuntimeException alarmFailure) {
                // The coordinator already returned the permit. A late alarm cannot start this turn again.
                owner.warnRetryAlarmFailure();
            }
        }
    }

    private void retireQueuedOperation() {
        final Turn turn;
        synchronized (control) {
            if (state != State.PENDING_TURN && state != State.WAITING_FOR_RETRY) {
                return;
            }
            turn = claimReport();
        }
        reportUnstarted(turn, control.stoppedFailure(retryingWork == null ? null : retryingWork.lastFailure()));
    }

    /** Called under the decision monitor. Detach this one turn before the executor can see it retired. */
    @Nullable
    private Turn claimReport() {
        final Turn retired = current;
        if (retired != null) {
            retired.awaitReporting();
        }
        current = null;
        state = State.COMPLETING;
        work = null;
        return retired;
    }

    private void reportUnstarted(@Nullable final Turn turn, final RuntimeException terminal) {
        final MailSendRetryCoordinator.Ticket ticket = retryTicket;
        if (ticket != null) {
            try {
                ticket.withdraw();
            } catch (RuntimeException alarmFailure) {
                // The stopped operation still owes its report. Keep the original refusal or stop primary.
                if (terminal != alarmFailure) {
                    terminal.addSuppressed(alarmFailure);
                }
            }
        }
        // The caller can be the only thread able to start the reporter, including during cancellation.
        withinParticipants(() -> owner.completeUnstarted(turn, () -> {
            if (turn != null) {
                turn.reportingStarted();
            }
            owner.withinOperation(this, () -> finish(null, terminal));
        }));
    }

    private Throwable finish(final T result, final Throwable cause) {
        // A cancelled or rejected send can finish on a separate reporter. On the
        // borrowed worker itself the inline observer and continuations still need it.
        if (needsBorrowedWorker && !owner.onBorrowedWorker()) {
            owner.releaseBorrowedWorker();
            needsBorrowedWorker = false;
        }
        releaseRetryTicket();
        work = null;
        final Throwable terminalFailure;
        try (MailSendTelemetryBridge.Scope ignored = attachTelemetry()) {
            terminalFailure = closeRetryingWork(cause);
        }
        telemetryScope = null;
        control.close();
        publishOutcomeAndComplete(result, terminalFailure);
        return terminalFailure;
    }

    private Throwable closeRetryingWork(final Throwable cause) {
        Throwable terminalFailure = cause;
        if (retryingWork != null && cause != null) {
            try {
                retryingWork.failed();
            } catch (RuntimeException | Error reportingFailure) {
                if (reportingFailure != cause) { cause.addSuppressed(reportingFailure); }
            }
        }
        try {
            if (retryingWork != null) { retryingWork.close(); }
        } catch (RuntimeException | Error cleanupFailure) {
            if (terminalFailure == null) { terminalFailure = cleanupFailure; }
            else if (terminalFailure != cleanupFailure) { terminalFailure.addSuppressed(cleanupFailure); }
        } finally {
            retryingWork = null;
        }
        return terminalFailure;
    }

    private void publishOutcomeAndComplete(final T result, final Throwable outcomeFailure) {
        try {
            if (outcomeFailure == null) {
                success.accept(result);
            } else {
                failure.accept(outcomeFailure);
            }
        } finally {
            try {
                if (outcomeFailure == null) {
                    completion.complete(result);
                } else {
                    completion.completeExceptionally(outcomeFailure);
                }
            } finally {
                owner.finished(needsBorrowedWorker);
                synchronized (control) {
                    state = State.FINISHED;
                }
            }
        }
    }
}
