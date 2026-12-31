package testutil.execution;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;

/** Drives a single disputed executor submission. The application marks entry from inside its operation. */
public final class PickupExecutor extends ThreadPoolExecutor implements AutoCloseable {
    private enum Timing { BEFORE, DURING, AFTER_INLINE, JDK_QUEUED }
    private enum Failure { REJECTION, RUNTIME, ERROR }

    private final Timing timing;
    private final boolean retain;
    private final Throwable problem;
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch proceed = new CountDownLatch(1);
    private final CountDownLatch failing = new CountDownLatch(1);
    private final AtomicInteger effects = new AtomicInteger();
    private final AtomicInteger exits = new AtomicInteger();
    private final AtomicInteger submissions = new AtomicInteger();
    private volatile Runnable retained;
    private volatile FutureTask<Void> worker;
    private int inlinePrefix;

    public static Stream<PickupExecutor> schedules() {
        return Arrays.stream(Failure.values()).flatMap(failure -> Arrays.stream(Timing.values()).flatMap(timing ->
                timing == Timing.JDK_QUEUED ? Stream.of(new PickupExecutor(timing, failure, true))
                        : Stream.of(new PickupExecutor(timing, failure, false), new PickupExecutor(timing, failure, true))));
    }

    private PickupExecutor(final Timing timing, final Failure failure, final boolean retain) {
        super(0, 1, 5, SECONDS, new LinkedBlockingQueue<>());
        this.timing = timing;
        this.retain = retain;
        problem = failure == Failure.ERROR ? new AssertionError("worker startup")
                : failure == Failure.REJECTION ? new RejectedExecutionException("executor refused")
                : new IllegalStateException("executor failed");
        if (timing == Timing.JDK_QUEUED) {
            final var factory = getThreadFactory();
            setThreadFactory(task -> {
                // With zero core workers the JDK queues the command before asking for a thread.
                setThreadFactory(factory);
                throwProblem();
                return null;
            });
        }
    }

    public void runFirstSubmissionInline() {
        inlinePrefix = 1;
    }

    @Override public void execute(final Runnable command) {
        if (submissions.incrementAndGet() <= inlinePrefix) {
            command.run();
            return;
        }
        if (timing == Timing.JDK_QUEUED) {
            super.execute(command);
            return;
        }
        if (retain) {
            retained = command;
        }
        if (inProgress()) {
            worker = new FutureTask<>(command, null);
            super.execute(worker);
            await(entered, "operation entered");
        } else if (timing == Timing.AFTER_INLINE) {
            command.run();
        }
        throwProblem();
    }

    private void throwProblem() {
        failing.countDown();
        if (problem instanceof Error) {
            throw (Error) problem;
        }
        throw (RuntimeException) problem;
    }

    public void effect() {
        final int occurrence = effects.incrementAndGet();
        entered.countDown();
        if (inProgress() && occurrence == 1) {
            await(proceed, "worker release");
        }
        exits.incrementAndGet();
    }

    public void checkAtReturn() {
        await(failing, "executor failure");
        if (submissions.get() != inlinePrefix + 1 || effects.get() != expectedEffects()
                || exits.get() != (inProgress() ? 0 : expectedEffects())) {
            throw new AssertionError("At handoff: " + observations());
        }
    }

    /** Exercise retained copies while the owner is active and again after its exit. */
    public void drainCopies() throws Exception {
        if (timing == Timing.JDK_QUEUED) {
            if (getQueue().size() != 1) {
                throw new AssertionError("Expected one buffered command");
            }
            final var unrelated = new FutureTask<>(() -> "unrelated");
            super.execute(unrelated);
            unrelated.get(8, SECONDS);
        } else {
            if (retained != null) {
                retained.run();
            }
            proceed.countDown();
            if (worker != null) {
                worker.get(8, SECONDS);
            }
            if (retained != null) {
                retained.run();
            }
        }
        if (effects.get() != expectedEffects() || exits.get() != expectedEffects()) {
            throw new AssertionError("After delayed execution: " + observations());
        }
    }

    private String observations() {
        return this + " submissions=" + submissions + " entered=" + effects + " exited=" + exits + " expected=" + expectedEffects();
    }

    public boolean inProgress() { return timing == Timing.DURING; }
    public boolean pickedUp() { return inProgress() || timing == Timing.AFTER_INLINE; }
    public Throwable problem() { return problem; }
    private int expectedEffects() { return pickedUp() ? 1 : 0; }

    @Override public String toString() {
        return timing + " " + problem.getClass().getSimpleName() + (retain ? " retained" : " discarded");
    }

    private static void await(final CountDownLatch barrier, final String label) {
        try {
            if (!barrier.await(8, SECONDS)) {
                throw new AssertionError("Timed out waiting for " + label);
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(label, stopped);
        }
    }

    @Override public void close() {
        proceed.countDown();
        shutdownNow();
        try {
            if (!awaitTermination(8, SECONDS)) {
                throw new AssertionError("Pickup worker did not stop");
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
    }
}
