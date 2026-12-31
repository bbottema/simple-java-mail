package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.internal.batchsupport.PoolLeaseScope;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Keeps deadline signals and terminal application callbacks on separate, lazily started Mailer-owned workers. */
final class MailSendOperations {
    private static final Logger LOGGER = LoggerFactory.getLogger(MailSendOperations.class);
    private final AtomicBoolean warnedAboutRetryAlarm = new AtomicBoolean();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final ThreadLocal<ExecutingScope> CURRENT_OPERATION = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> READING_SETTINGS = new ThreadLocal<>();

    final Object connectionCheckLock = new Object();
    private final OperationalConfig config;
    @Nullable private final MailSendExecutor ownedExecutor;
    @Nullable private final MailSendExecutor borrowedExecutor;
    @Nullable private final ClassLoader providerLoader = Thread.currentThread().getContextClassLoader();
    private final ScheduledThreadPoolExecutor deadlines;
    private final LinkedBlockingQueue<Runnable> pendingReports = new LinkedBlockingQueue<>();
    private final ThreadPoolExecutor completions;
    private volatile CompletableFuture<Void> restartReporter = new CompletableFuture<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private int active;
    // A competing worker may need to know that an earlier waiter now depends
    // only on an independent reporter. Never acquire a second lifecycle monitor.
    private volatile int workerDemand;
    // Callback entry can observe shutdown while holding the capacity decision lock.
    private volatile boolean closing;
    private boolean cleanupStarted;
    private MailSendRetryCoordinator retries;
    private MailSendReplayBudget replayBudget;

    MailSendOperations(final OperationalConfig config) {
        this(config, null);
    }

    /** Internal scheduler injection lets race tests force timer handoff without wall-clock sleeps. */
    MailSendOperations(final OperationalConfig config, final ScheduledThreadPoolExecutor suppliedTimers) {
        this.config = config;
        final ExecutorService executor = config.getExecutorService();
        final MailSendExecutor builtIn = executor instanceof MailSendExecutor ? (MailSendExecutor) executor : null;
        final boolean supplied = config.isExecutorServiceIsUserProvided();
        ownedExecutor = supplied ? null : builtIn;
        borrowedExecutor = supplied ? builtIn : null;
        final int number = SEQUENCE.incrementAndGet();
        deadlines = suppliedTimers == null ? new ScheduledThreadPoolExecutor(1, serviceThreads(() -> "sjm-deadline-" + number)) : suppliedTimers;
        deadlines.setRemoveOnCancelPolicy(true);
        completions = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, pendingReports,
                serviceThreads(() -> "sjm-control-completion-" + number));
    }

    MailSendOperation<MailSubmissionReceipt> beginEmail(final MailSendAttempt attempt) {
        return beginEmail(attempt, false);
    }

    MailSendOperation<MailSubmissionReceipt> beginAsyncEmail(final MailSendAttempt attempt) {
        return beginEmail(attempt, true);
    }

    /** Publish a closed-Mailer refusal outside the lifecycle lock, including for sends on an open connection. */
    private MailSendOperation<MailSubmissionReceipt> beginEmail(final MailSendAttempt attempt, final boolean async) {
        final MailSendOperation<MailSubmissionReceipt> operation;
        try {
            operation = begin(attempt::completeSuccessfully, attempt::completeWithFailure, async);
        } catch (RuntimeException failure) {
            if (failure instanceof MailSendRejectedException) {
                attempt.admissionRejected(((MailSendRejectedException) failure).getReason());
            }
            attempt.completeWithFailure(failure);
            throw failure;
        }
        attempt.attachControl(operation.control());
        operation.observeWith(attempt);
        return operation;
    }

    <T> MailSendOperation<T> begin(final Consumer<T> success, final Consumer<Throwable> failure) {
        return begin(success, failure, false);
    }

    <T> MailSendOperation<T> beginAsync(final Consumer<T> success, final Consumer<Throwable> failure) {
        return begin(success, failure, true);
    }

    private <T> MailSendOperation<T> begin(final Consumer<T> success, final Consumer<Throwable> failure, final boolean async) {
        final boolean needsWorker = async && borrowedExecutor != null;
        if (!enter(needsWorker)) {
            throw closedRejection();
        }
        try {
            final Duration timeout = config.getMailSendTimeout();
            // The first alarm can call back into the submitting thread while constructing its worker.
            final MailSendControl control = timeout == null ? new MailSendControl(null, deadlines)
                    : withinOperation(() -> new MailSendControl(timeout, deadlines));
            return new MailSendOperation<>(this, control, success, failure, needsWorker);
        } catch (RuntimeException | Error startupFailure) {
            finished(needsWorker);
            throw startupFailure;
        }
    }

    private synchronized boolean enter(final boolean needsWorker) {
        if (isClosing()) {
            return false;
        }
        active++;
        if (needsWorker) {
            workerDemand++;
        }
        return true;
    }

    synchronized void releaseBorrowedWorker() {
        workerDemand--;
    }

    boolean needsBorrowedWorker() {
        return workerDemand != 0;
    }

    boolean onBorrowedWorker() {
        return borrowedExecutor != null && MailSendExecutor.isCurrentWorker(borrowedExecutor);
    }

    /**
     * Count a direct dependency before a send can enter the executor queue. Checking a
     * snapshot here would miss a concurrent handoff. Seal the borrower against new sends
     * in this same decision, including when there is currently nothing to wait for.
     */
    @Nullable
    synchronized WorkerCloseWaits.Wait beginBorrowerClose() {
        if (borrowedExecutor == null || !MailSendExecutor.isCurrentWorker(borrowedExecutor)) {
            return null;
        }
        // Even a borrower with no queued work can retain a worker in a
        // synchronous operation or while launching an existing shutdown.
        final WorkerCloseWaits.Wait wait = borrowedExecutor.beginCloseWait(this);
        closing = true;
        return wait;
    }

    ScheduledThreadPoolExecutor timers() {
        return deadlines;
    }

    boolean isClosing() {
        // The gate publishes the one closing decision. Reading it never takes the admission lock.
        return ownedExecutor == null ? closing : ownedExecutor.admission.isClosed();
    }

    boolean ownsMailSendExecutor() {
        return ownedExecutor != null;
    }

    void schedule(final MailSendOperation<?> operation, final MailSendOperation.Turn turn,
            @Nullable final MailSendAdmission.Place place) {
        // A thread factory or rejection handler can call back into the Mailer before execute returns.
        withinOperation(operation, turn, () -> {
            if (place == null) {
                config.getExecutorService().execute(turn);
            } else {
                ((MailSendExecutor) config.getExecutorService()).executeReserved(turn, place);
            }
            return null;
        });
    }

    MailSendRetryCoordinator.Ticket reserveRetry(final MailSendOperation<?> operation, final Duration delay) {
        return retryCoordinator().reserve(operation, delay);
    }

    /** A parked send may retain other borrowers of this executor. The ticket bounds their need for another turn. */
    void updateRetryDemand(final Participants work, final boolean pending) {
        final MailSendExecutor executor = borrowedExecutor == null ? ownedExecutor : borrowedExecutor;
        if (executor != null) {
            work.forEachDelegate(scope -> scope.updateRetryDemand(executor, pending));
        }
    }

    void warnRetryAlarmFailure() {
        if (warnedAboutRetryAlarm.compareAndSet(false, true)) {
            try {
                LOGGER.warn("Could not cancel an obsolete retry timer. Its callback can no longer start a send.");
            } catch (RuntimeException ignored) {
                // A failed appender cannot take away a stopped send's result.
            }
        }
    }

    private synchronized MailSendRetryCoordinator retryCoordinator() {
        if (retries == null) {
            retries = new MailSendRetryCoordinator(config.getMailSendRetryPolicy().getWaitingCapacity(),
                    deadlines, serviceThreads(() -> "sjm-retry-dispatcher"));
        }
        return retries;
    }

    synchronized MailSendReplayBudget replayBudget() {
        if (replayBudget == null) { replayBudget = new MailSendReplayBudget(config); }
        return replayBudget;
    }

    void completeUnstarted(@Nullable final MailSendOperation.Turn turn, final Runnable completion) {
        if (turn != null && config.getExecutorService() instanceof MailSendExecutor) {
            ((MailSendExecutor) config.getExecutorService()).remove(turn);
        }
        // An admitted operation keeps this private pool open until its report finishes.
        // Publish once before starting the worker. A failed launch must leave the report available.
        pendingReports.add(completion);
        startReporter();
    }

    private void startReporter() {
        try {
            completions.prestartCoreThread();
        } catch (RuntimeException | Error first) {
            // Another caller may already have queued a report behind this worker's construction.
            try {
                completions.prestartCoreThread();
            } catch (RuntimeException | Error second) {
                restartReporter.complete(null);
                if (second instanceof Error && !(first instanceof Error)) {
                    second.addSuppressed(first);
                    throw second;
                }
                if (first != second) { first.addSuppressed(second); }
                throw first;
            }
            if (first instanceof Error) { throw (Error) first; }
        }
    }

    void withinOperation(final Runnable action) {
        withinOperation(() -> {
            action.run();
            return null;
        });
    }

    <T> T withinOperation(final Supplier<T> action) {
        return withinOperation(null, action);
    }

    /**
     * A nested handoff can finish before its caller returns. Close decisions on another worker can read
     * these participants under the executor lock. Use only immutable identities and volatile lifecycle state.
     */
    interface Participants {
        boolean retains(MailSendOperations participant);

        /** Only the retry owner visits delegates, outside the close decision and any lifecycle lock. */
        default void forEachDelegate(final Consumer<Scope> action) { }
    }

    <T> T withinOperation(@Nullable final Participants participants, final Supplier<T> action) {
        return withinOperation(participants, null, action);
    }

    private <T> T withinOperation(@Nullable final Participants participants, @Nullable final MailSendOperation.Turn handoff,
            final Supplier<T> action) {
        final ExecutingScope previous = CURRENT_OPERATION.get();
        CURRENT_OPERATION.set(new ExecutingScope(this, participants, handoff, previous));
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT_OPERATION.remove();
            } else {
                CURRENT_OPERATION.set(previous);
            }
        }
    }

    Scope openScope() {
        final Scope scope = tryOpenScope();
        if (scope == null) {
            throw closedRejection();
        }
        return scope;
    }

    /** Selection may race a peer's retirement. Only an acquired scope may use its configuration. */
    @Nullable
    Scope tryOpenScope() {
        return enter(false) ? new Scope() : null;
    }

    /** A route already admitted this participant. Keep it alive past selection, including during graceful drain. */
    synchronized Scope retainCurrentScope() {
        if (!isCurrentOperation()) {
            throw new IllegalStateException("Only a running mail operation can retain its participant scope.");
        }
        active++;
        return new Scope();
    }

    /** A caller's open-connection scope owns resources, but its application work has no send deadline. */
    final class Scope implements AutoCloseable {
        private volatile boolean closed;

        private Scope() {
        }

        boolean retains(final MailSendOperations participant) {
            return MailSendOperations.this == participant && !closed;
        }

        private void updateRetryDemand(final MailSendExecutor executor, final boolean pending) {
            if (borrowedExecutor == executor) {
                synchronized (MailSendOperations.this) {
                    workerDemand += pending ? 1 : -1;
                }
            }
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                finished(false);
            }
        }
    }

    /**
     * A getter can hold the very monitor a competing check needs. An offline preview or shutdown
     * copy can run outside any Mailer operation. Only the outermost reader releases this restriction.
     */
    static <T> T whileReadingSessionSettings(final Supplier<T> capture) {
        if (READING_SETTINGS.get() != null) {
            return capture.get();
        }
        READING_SETTINGS.set(Boolean.TRUE);
        try {
            return capture.get();
        } finally {
            READING_SETTINGS.remove();
        }
    }

    /** A health check ahead of a probe can need either a borrowed connection or the allocator preparing one. */
    static void rejectNestedConnectionCheck() {
        if (PoolCallbackScope.isActive()) {
            throw new IllegalStateException("A connection test or probe can wait for the pooled SMTP work running this callback. "
                    + "Run the check before starting that work or after the callback returns.");
        }
        if (PoolLeaseScope.isActive()) {
            throw new IllegalStateException("You are holding a pooled SMTP connection. A connection test or probe could wait "
                    + "for that connection to be returned. Run the check before borrowing the connection or after returning it.");
        }
        if (READING_SETTINGS.get() != null) {
            throw new IllegalStateException("Let the Session settings callback return before starting a connection test or probe, "
                    + "even on another Mailer. A check may need the settings you are reading.");
        }
        // A credential supplier can call back into any Mailer, even through an intervening operation.
        for (ExecutingScope scope = CURRENT_OPERATION.get(); scope != null; scope = scope.previous) {
            if (Thread.holdsLock(scope.owner.connectionCheckLock)) {
                throw new IllegalStateException("Finish the current connection check before starting another connection check. "
                        + "Let the settings lookup or credential supplier return before testing another Mailer.");
            }
        }
    }

    boolean isCurrentOperation() {
        for (ExecutingScope scope = CURRENT_OPERATION.get(); scope != null; scope = scope.previous) {
            if (scope.retains(this)) {
                return true;
            }
        }
        return false;
    }

    /** Capture this worker's immutable scope chain. Handoffs can finish before a later close decision. */
    static Owners currentOwners() {
        return new Owners(CURRENT_OPERATION.get());
    }

    static final class Owners {
        @Nullable private final ExecutingScope callers;

        private Owners(@Nullable final ExecutingScope callers) {
            this.callers = callers;
        }

        boolean contains(final MailSendOperations participant) {
            for (ExecutingScope scope = callers; scope != null; scope = scope.previous) {
                // Both pickup and retirement clear the turn. The submitter can still be in execute(),
                // but the worker that took the send now owns its participants and any later delegates.
                if (scope.retains(participant) && (scope.handoff == null || !scope.handoff.retiredBeforeExecution())) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Delegated sends belong to every participating owner until they return, not just to the innermost selected Mailer. */
    private static final class ExecutingScope {
        private final MailSendOperations owner;
        @Nullable private final Participants participants;
        @Nullable private final MailSendOperation.Turn handoff;
        @Nullable private final ExecutingScope previous;

        private ExecutingScope(final MailSendOperations owner, @Nullable final Participants participants,
                @Nullable final MailSendOperation.Turn handoff, @Nullable final ExecutingScope previous) {
            this.owner = owner;
            this.participants = participants;
            this.handoff = handoff;
            this.previous = previous;
        }

        private boolean retains(final MailSendOperations participant) {
            return participants == null ? owner == participant : participants.retains(participant);
        }
    }

    private RuntimeException closedRejection() {
        return ownedExecutor != null
                ? ownedExecutor.rejectAfterShutdown()
                : new MailSendRejectedException(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
    }

    void finished(final boolean needsBorrowedWorker) {
        synchronized (this) {
            if (needsBorrowedWorker) {
                workerDemand--;
            }
            active--;
            if (!claimCleanup()) {
                return;
            }
        }
        finishShutdown();
    }

    /** Share the existing admission decision with the Mailer's choice of shutdown owner. */
    Object admissionMonitor() {
        return ownedExecutor == null ? this : ownedExecutor.admission;
    }

    void sealAdmission() {
        assert Thread.holdsLock(admissionMonitor());
        if (ownedExecutor == null) {
            closing = true;
        } else {
            ownedExecutor.admission.sealForShutdown();
        }
    }

    CompletableFuture<Void> shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.admission.beginDraining();
        }
        synchronized (this) {
            closing = true;
            if (!claimCleanup()) {
                return drained;
            }
        }
        finishShutdown();
        return drained;
    }

    /** Only the cleanup worker waits here. A cancelling application thread can reject every launch. */
    void awaitShutdown() throws ExecutionException, InterruptedException {
        final CompletableFuture<Void> done = shutdown();
        while (!done.isDone()) {
            CompletableFuture.anyOf(done, restartReporter).get();
            if (!done.isDone()) {
                // Arm the next wake first. A competing caller can still be constructing the worker.
                restartReporter = new CompletableFuture<>();
                if (!pendingReports.isEmpty()) { startReporter(); }
            }
        }
        done.get();
    }

    private boolean claimCleanup() {
        if (!closing || active != 0 || cleanupStarted) {
            return false;
        }
        cleanupStarted = true;
        return true;
    }

    private void finishShutdown() {
        if (retries != null) { retries.close(); }
        deadlines.shutdown();
        completions.shutdown();
        drained.complete(null);
    }

    ThreadFactory serviceThreads(final Supplier<String> name) {
        // A retained scheduler should hold only the loader and the thread name, never the entire Mailer.
        final ClassLoader loader = providerLoader;
        return action -> newServiceThread(action, name.get(), loader);
    }

    /**
     * A capacity change or a new timer can start a thread while holding a bookkeeping lock.
     * Skip application thread-local inheritance hooks, but keep the Mailer's provider loader.
     * In a packaged application the system loader may not see the SMTP adapter at all.
     */
    private static Thread newServiceThread(final Runnable action, final String name, @Nullable final ClassLoader loader) {
        final Thread thread = new Thread(null, action, name, 0, false);
        thread.setContextClassLoader(loader);
        thread.setDaemon(true);
        return thread;
    }
}
