package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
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

    private final OperationalConfig config;
    @Nullable private final MailSendExecutor ownedExecutor;
    @Nullable private final MailSendExecutor borrowedExecutor;
    @Nullable private final ClassLoader providerLoader = Thread.currentThread().getContextClassLoader();
    private final ScheduledThreadPoolExecutor deadlines;
    private final ExecutorService completions;
    private final CompletableFuture<Void> drained = new CompletableFuture<>();
    private int active;
    private int asynchronousSends;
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
        completions = Executors.newSingleThreadExecutor(serviceThreads(() -> "sjm-control-completion-" + number));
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
            return new MailSendOperation<>(this, new MailSendControl(config.getMailSendTimeout(), deadlines), success, failure, needsWorker);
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
            asynchronousSends++;
        }
        return true;
    }

    synchronized void releaseBorrowedWorker() {
        asynchronousSends--;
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
        if (asynchronousSends == 0) {
            closing = true;
            return null;
        }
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
        operation.withinParticipants(() -> {
            if (place == null) {
                config.getExecutorService().execute(turn);
            } else {
                ((MailSendExecutor) config.getExecutorService()).executeReserved(turn, place);
            }
        });
    }

    MailSendRetryCoordinator.Ticket reserveRetry(final MailSendOperation<?> operation, final Duration delay) {
        return retryCoordinator().reserve(operation, delay);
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
        completions.execute(completion);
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

    /** A nested handoff can finish before its caller returns. Consult the live owners on each close check. */
    interface Participants {
        boolean retains(MailSendOperations participant);
    }

    <T> T withinOperation(@Nullable final Participants participants, final Supplier<T> action) {
        final ExecutingScope previous = CURRENT_OPERATION.get();
        CURRENT_OPERATION.set(new ExecutingScope(this, participants, previous));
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

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                finished(false);
            }
        }
    }

    boolean isCurrentOperation() {
        for (ExecutingScope scope = CURRENT_OPERATION.get(); scope != null; scope = scope.previous) {
            if (scope.participants == null ? scope.owner == this : scope.participants.retains(this)) {
                return true;
            }
        }
        return false;
    }

    /** Capture only the active callers on this worker. Never inspect a different worker's live scope. */
    static List<MailSendOperations> currentOwners() {
        final List<MailSendOperations> owners = new ArrayList<>();
        for (ExecutingScope scope = CURRENT_OPERATION.get(); scope != null; scope = scope.previous) {
            if (scope.participants == null || scope.participants.retains(scope.owner)) {
                owners.add(scope.owner);
            }
        }
        return owners;
    }

    /** Delegated sends belong to every participating owner until they return, not just to the innermost selected Mailer. */
    private static final class ExecutingScope {
        private final MailSendOperations owner;
        @Nullable private final Participants participants;
        private final ExecutingScope previous;

        private ExecutingScope(final MailSendOperations owner, @Nullable final Participants participants,
                final ExecutingScope previous) {
            this.owner = owner;
            this.participants = participants;
            this.previous = previous;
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
                asynchronousSends--;
            }
            active--;
            if (!claimCleanup()) {
                return;
            }
        }
        finishShutdown();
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
