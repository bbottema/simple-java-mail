package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.AsyncQueueSnapshot;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** The submitting thread can wait for admission. Only a worker executes the admitted task. */
final class MailSendExecutor extends ThreadPoolExecutor {
    private static final long WORKER_HANDOFF_RECHECK_MILLIS = 10;
    private static final AtomicInteger EXECUTOR_SEQUENCE = new AtomicInteger();
    private static final ThreadLocal<MailSendExecutor> CURRENT_WORKER = new ThreadLocal<>();
    private final WorkerCloseWaits closeWaits;
    private final AtomicLong declinedWorkers = new AtomicLong();
    final MailSendAdmission admission;
    private final AsyncQueueConfig configuration;
    private final long admissionWaitNanos;
    private final AtomicLongArray rejections = new AtomicLongArray(AsyncQueueRejectionReason.values().length);

    MailSendExecutor(final int workerLimit, final int keepAliveMillis, final AsyncQueueConfig configuration) {
        super(workerLimit, workerLimit, keepAliveMillis, TimeUnit.MILLISECONDS,
                createQueue(configuration.getCapacity()));
        this.configuration = configuration;
        closeWaits = new WorkerCloseWaits(workerLimit);
        admissionWaitNanos = configuration.getOverflowPolicy() == AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY
                ? configuration.getWaitTimeout().toNanos() : 0;
        admission = new MailSendAdmission(workerLimit, configuration.getCapacity(), this::reject);
        setThreadFactory(namedThreads());
        setRejectedExecutionHandler((turn, executor) -> handOffDuringWorkerTurnover((Admitted) turn));
        if (keepAliveMillis > 0) {
            allowCoreThreadTimeOut(true);
        }
    }

    AsyncQueueSnapshot snapshot() {
        final EnumMap<AsyncQueueRejectionReason, Long> counts = new EnumMap<>(AsyncQueueRejectionReason.class);
        for (AsyncQueueRejectionReason reason : AsyncQueueRejectionReason.values()) {
            counts.put(reason, rejections.get(reason.ordinal()));
        }
        return AsyncQueueSnapshotImpl.builder()
            .configuration(configuration)
            .workerLimit(getMaximumPoolSize())
            .queuedCount(getQueue().size())
            .activeCount(getActiveCount())
            .reservedCount(admission.reservedCount())
            .pendingCompletionCount(admission.pendingCompletionCount())
            .shutdown(admission.isClosed())
            .rejectionCounts(counts)
            .build();
    }

    static boolean isCurrentWorker(final ExecutorService executor) {
        return CURRENT_WORKER.get() == executor;
    }

    WorkerCloseWaits.Wait beginCloseWait(final MailSendOperations target) {
        return closeWaits.reserve(target, MailSendOperations.currentOwners());
    }

    @Override
    public void setThreadFactory(final ThreadFactory factory) {
        Objects.requireNonNull(factory, "factory");
        super.setThreadFactory(task -> {
            // A caller may delegate back to the original factory. Wrap each physical worker only once.
            final Thread created = factory.newThread(task instanceof WorkerLoop ? task : new WorkerLoop(task));
            if (created == null) {
                declinedWorkers.incrementAndGet();
            }
            return created;
        });
    }

    /** The JDK tries to replace an abruptly terminated worker after the last task exits. Check the queue after that attempt. */
    private final class WorkerLoop implements Runnable {
        private final Runnable worker;

        private WorkerLoop(final Runnable worker) {
            this.worker = worker;
        }

        @Override
        public void run() {
            CURRENT_WORKER.set(MailSendExecutor.this);
            try {
                worker.run();
            } catch (RuntimeException | Error failure) {
                restartQueuedWork(failure);
                throw failure;
            } finally {
                CURRENT_WORKER.remove();
            }
        }
    }

    @Override
    protected void afterExecute(final Runnable operation, final Throwable failure) {
        finishTurn((Admitted) operation, Exit.WORKER, null);
    }

    private enum Exit { WORKER, WITHDRAWN, STARTUP_FAILED, STRANDED }

    /** Only the winning exit can hand the place back. No executor or operation code runs under the wrapper lock. */
    private boolean finishTurn(final Admitted turn, final Exit exit, @Nullable final Throwable failure) {
        if (!turn.claimExit(exit)) {
            return false;
        }
        try {
            if (exit == Exit.STRANDED) {
                notifyStrandedTask((WorkerTask) turn.task, Objects.requireNonNull(failure));
            } else if (exit == Exit.STARTUP_FAILED && turn.task instanceof MailSendOperation.Turn) {
                final MailSendOperation.Turn send = (MailSendOperation.Turn) turn.task;
                // Initial startup failures go back to the caller. A retry already owes an
                // asynchronous result, even if the JDK never managed to enqueue it.
                if (send.isResuming()) {
                    send.retryHandoffFailed(Objects.requireNonNull(failure));
                }
            }
        } finally {
            admission.leftExecutor(turn.task);
        }
        if (turn.parked != null) {
            // A one-worker Mailer with no queue must never compete with its previous turn.
            turn.parked.activate();
        }
        return true;
    }

    private static void notifyStrandedTask(final WorkerTask task, final Throwable startupFailure) {
        final MailerException failure = new MailerException(MailFailureKind.CAPACITY,
                "The Mailer accepted this task but could not start a worker. No further SMTP work was attempted.", null);
        failure.addSuppressed(startupFailure);
        task.workerUnavailable(failure);
    }

    @Override
    public void execute(final Runnable task) {
        Objects.requireNonNull(task, "task");
        final MailSendOperation.Turn send = task instanceof MailSendOperation.Turn ? (MailSendOperation.Turn) task : null;
        final MailSendControl control = send == null ? null : send.control();
        if (control != null) {
            control.checkStopped();
        }
        try {
            admission.admitTask(admissionWaitNanos, send != null && send.isResuming(), control);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw refusedByGate(task, reject(AsyncQueueRejectionReason.CAPACITY_WAIT_INTERRUPTED));
        } catch (MailSendRejectedException refusal) {
            throw refusedByGate(task, refusal);
        }
        submitAdmitted(task);
    }

    void executeReserved(final Runnable task, final MailSendAdmission.Place place) {
        try {
            place.consume();
        } catch (MailSendRejectedException refusal) {
            throw refusedByGate(task, refusal);
        }
        submitAdmitted(task);
    }

    /** A supplied executor can run the probe before throwing. Only a failure that wins pickup can reject it. */
    static <T> CompletableFuture<T> submitConnectionCheck(final ExecutorService executor, final Supplier<T> check) {
        final PendingCheck<T> pending = new PendingCheck<>(check);
        final ConnectionCheck<T> task = new ConnectionCheck<>(pending);
        try {
            executor.execute(task);
        } catch (RuntimeException | Error failure) {
            // Retire unclaimed work even when the caller must see the Error regardless of pickup.
            if (task.claim() != null || failure instanceof Error) {
                throw failure;
            }
        }
        return pending.result;
    }

    /** A stale task on a borrowed executor must retain neither the Mailer closure nor its future. */
    private static final class PendingCheck<T> {
        private final CompletableFuture<T> result = new CompletableFuture<>();
        private final Supplier<T> check;

        private PendingCheck(final Supplier<T> check) {
            this.check = check;
        }
    }

    /** Share one pickup decision between the worker, the submitting thread and failed worker replacement. */
    private static final class ConnectionCheck<T> implements WorkerTask {
        private final AtomicReference<PendingCheck<T>> pending;

        private ConnectionCheck(final PendingCheck<T> pending) {
            this.pending = new AtomicReference<>(pending);
        }

        @Nullable
        private PendingCheck<T> claim() {
            return pending.getAndSet(null);
        }

        @Override
        public void run() {
            final PendingCheck<T> action = claim();
            if (action == null || action.result.isDone()) {
                return;
            }
            try {
                action.result.complete(action.check.get());
            } catch (RuntimeException | Error failure) {
                action.result.completeExceptionally(failure);
            }
        }

        @Override
        public void workerUnavailable(final RuntimeException failure) {
            final PendingCheck<T> action = claim();
            if (action != null) {
                action.result.completeExceptionally(failure);
            }
        }
    }

    private static MailSendRejectedException refusedByGate(final Runnable task, final MailSendRejectedException refusal) {
        if (task instanceof MailSendOperation.Turn) {
            ((MailSendOperation.Turn) task).refusedByGate(refusal);
        }
        return refusal;
    }

    private void submitAdmitted(final Runnable task) {
        if (task instanceof MailSendOperation.Turn) {
            ((MailSendOperation.Turn) task).startingWorkerHandoff();
        }
        final Admitted turn = new Admitted(task);
        final long declinedBeforeHandoff = declinedWorkers.get();
        try {
            super.execute(turn);
        } catch (RuntimeException | Error failure) {
            // A handoff can throw after pickup. Only the owner of this turn can return its place.
            super.remove(turn);
            finishTurn(turn, Exit.STARTUP_FAILED, failure);
            restartQueuedWork(failure);
            throw failure;
        }
        // A factory that returned null may leave a buffered task accepted without a worker.
        // A different thread still creating a worker does not establish that failure.
        if (declinedWorkers.get() != declinedBeforeHandoff) {
            restartQueuedWork(new IllegalStateException("The send executor could not start a worker."));
        }
        // Cancellation may have tried to remove this retry before it reached the queue. Only the
        // winner of removal returns this place. A worker that already took the turn does so on exit.
        if (task instanceof MailSendOperation.Turn && ((MailSendOperation.Turn) task).retiredBeforeExecution()) {
            withdrawQueued(turn);
        }
    }

    private boolean withdrawQueued(final Admitted turn) {
        return super.remove(turn) && finishTurn(turn, Exit.WITHDRAWN, null);
    }

    private void restartQueuedWork(final Throwable startupFailure) {
        if (getQueue().isEmpty() || getPoolSize() != 0) {
            return;
        }
        if (isShutdown()) {
            retireStrandedTasks(startupFailure);
            return;
        }
        final long declinedBeforeRetry = declinedWorkers.get();
        try {
            if (prestartCoreThread()) {
                return;
            }
        } catch (RuntimeException | Error secondFailure) {
            if (secondFailure != startupFailure) {
                startupFailure.addSuppressed(secondFailure);
            }
            retireStrandedTasks(secondFailure);
            return;
        }
        if (declinedWorkers.get() != declinedBeforeRetry) {
            retireStrandedTasks(startupFailure);
        }
    }

    private void retireStrandedTasks(final Throwable startupFailure) {
        // A concurrent worker, cancellation or another failed starter may already own the turn.
        // Only a successful removal lets us retire it. Leave unrelated application tasks alone.
        for (Runnable queued : getQueue().toArray(new Runnable[0])) {
            if (getPoolSize() != 0) {
                return;
            }
            final Admitted turn = (Admitted) queued;
            if (turn.task instanceof WorkerTask && super.remove(turn)) {
                finishTurn(turn, Exit.STRANDED, startupFailure);
            }
        }
    }

    // afterExecute returns the place just before the worker takes another task. The sender already
    // owns this place, so an interrupt during the handoff must not send it through admission twice.
    private void handOffDuringWorkerTurnover(final Admitted admitted) {
        boolean interrupted = false;
        try {
            while (!isShutdown()) {
                final long before = declinedWorkers.get();
                prestartCoreThread();
                if (getPoolSize() == 0 && declinedWorkers.get() != before) {
                    throw new MailerException(MailFailureKind.CAPACITY,
                            "The send executor's thread factory could not provide a worker. No email was submitted.", null);
                }
                try {
                    if (getQueue().offer(admitted, WORKER_HANDOFF_RECHECK_MILLIS, TimeUnit.MILLISECONDS)) {
                        finishWorkerHandoff(admitted);
                        return;
                    }
                } catch (InterruptedException signal) {
                    interrupted = true;
                }
            }
            throw refusedByGate(admitted.task, reject(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN));
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void finishWorkerHandoff(final Admitted admitted) {
        if (isShutdown() && super.remove(admitted)) {
            throw refusedByGate(admitted.task, reject(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN));
        }
        // A buffered task may still need a worker if the last one expired during the offer.
        if (getPoolSize() == 0 && !getQueue().isEmpty()) {
            prestartCoreThread();
        }
    }

    @Override
    public boolean remove(final Runnable task) {
        if (task instanceof Admitted) {
            // ThreadPoolExecutor rolls back its own failed offer. submitAdmitted returns the place.
            return super.remove(task);
        }
        for (Runnable queued : getQueue()) {
            if (queued instanceof Admitted && ((Admitted) queued).task == task && withdrawQueued((Admitted) queued)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void purge() {
        for (Runnable queued : getQueue()) {
            final Runnable task = ((Admitted) queued).task;
            if (task instanceof Future && ((Future<?>) task).isCancelled()) {
                remove(task);
            }
        }
    }

    @Override
    public void shutdown() {
        admission.stop();
        super.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
        admission.stop();
        final List<Runnable> stopped = new ArrayList<>();
        for (Runnable queued : super.shutdownNow()) {
            final Admitted turn = (Admitted) queued;
            if (finishTurn(turn, Exit.WITHDRAWN, null)) {
                stopped.add(turn.task);
            }
        }
        return stopped;
    }

    interface WorkerTask extends Runnable {
        void workerUnavailable(RuntimeException failure);
    }

    /** Keeps physical worker handoff distinct from a new submission at the overflow boundary. */
    private static final class Admitted implements Runnable {
        private enum State { PENDING, STARTED, FINISHED }

        private final Runnable task;
        private State state = State.PENDING;
        @Nullable private MailSendRetryCoordinator.Ticket parked;

        private Admitted(final Runnable task) {
            this.task = task;
        }

        // The JDK can have taken the wrapper off the queue without having entered run() yet.
        // Decide who returns this single place without holding the turn lock during any work.
        private synchronized boolean claimExit(final Exit exit) {
            final State expected = exit == Exit.WORKER ? State.STARTED : State.PENDING;
            if (state != expected) {
                return false;
            }
            state = State.FINISHED;
            return true;
        }

        private synchronized boolean start() {
            if (state != State.PENDING) {
                return false;
            }
            state = State.STARTED;
            return true;
        }

        @Override
        public void run() {
            if (!start()) {
                return;
            }
            if (task instanceof MailSendOperation.Turn) {
                parked = ((MailSendOperation.Turn) task).runTurn();
            } else {
                task.run();
            }
        }
    }

    private MailSendRejectedException reject(final AsyncQueueRejectionReason reason) {
        rejections.incrementAndGet(reason.ordinal());
        return new MailSendRejectedException(reason);
    }

    MailSendRejectedException rejectAfterShutdown() {
        return reject(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
    }

    private static BlockingQueue<Runnable> createQueue(final int capacity) {
        if (capacity == -1) {
            return new LinkedBlockingQueue<>();
        }
        return capacity == 0 ? new SynchronousQueue<>(true) : new ArrayBlockingQueue<>(capacity, true);
    }

    private static ThreadFactory namedThreads() {
        final int executorNumber = EXECUTOR_SEQUENCE.incrementAndGet();
        final AtomicInteger threadSequence = new AtomicInteger();
        final ThreadGroup group = Thread.currentThread().getThreadGroup();
        final ClassLoader providerLoader = Thread.currentThread().getContextClassLoader();
        return operation -> {
            // A shared worker outlives the submission that starts it. Inheritance can run arbitrary
            // application hooks while the JDK already counts this worker as available to other callers.
            final String name = "Simple Java Mail async mail sender, executor " + executorNumber + " / thread " + threadSequence.incrementAndGet();
            final Thread thread = new Thread(group, operation, name, 0, false);
            thread.setContextClassLoader(providerLoader);
            thread.setDaemon(false);
            thread.setPriority(Thread.NORM_PRIORITY);
            return thread;
        };
    }
}
