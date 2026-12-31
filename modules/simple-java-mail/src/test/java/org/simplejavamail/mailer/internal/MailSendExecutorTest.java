package org.simplejavamail.mailer.internal;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(15)
class MailSendExecutorTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedReplacementAfterAbruptWorkerExitRetiresAlreadyQueuedWork(final boolean decline) throws Exception {
        final var executor = new MailSendExecutor(1, 0,
                new AsyncQueueConfig(1, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var exited = new CountDownLatch(1);
        try {
            executor.setThreadFactory(task -> {
                final var worker = new Thread(task);
                worker.setUncaughtExceptionHandler((thread, failure) -> exited.countDown());
                return worker;
            });
            executor.execute(() -> {
                entered.countDown();
                await(release);
                throw new AssertionError("worker died");
            });
            await(entered);
            final var check = MailSendExecutor.submitConnectionCheck(executor, () -> "ran");
            executor.setThreadFactory(task -> {
                if (decline) {
                    return null;
                }
                throw new IllegalStateException("no replacement");
            });
            release.countDown();
            await(exited);
            assertThat(check).isCompletedExceptionally();
            assertThat(executor.snapshot().getQueuedCount()).isZero();
            assertThat(executor.admission.availablePlaces()).isEqualTo(2);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aLateHandoffFailureCannotReturnTheRunningWorkersPlace() throws Exception {
        final var executor = new MailSendExecutor(1, 0,
                new AsyncQueueConfig(0, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
        final var entered = new CountDownLatch(1);
        final var finish = new CountDownLatch(1);
        final var threads = executor.getThreadFactory();
        final var handoff = executor.getRejectedExecutionHandler();
        try {
            // A declined worker forces the physical handoff path. Fail the handoff after pickup.
            executor.setThreadFactory(task -> null);
            executor.setRejectedExecutionHandler((task, pool) -> {
                executor.setThreadFactory(threads);
                handoff.rejectedExecution(task, pool);
                await(entered);
                throw new IllegalStateException("late handoff failure");
            });
            assertThatThrownBy(() -> executor.execute(() -> {
                entered.countDown();
                await(finish);
            })).hasMessage("late handoff failure");
            assertThat(executor.admission.availablePlaces()).isZero();
        } finally {
            finish.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void interruptionDuringWorkerTurnoverKeepsOneHandoffAndRestoresTheFlag() throws Exception {
        final var executor = new MailSendExecutor(1, 0,
                new AsyncQueueConfig(0, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
        final var handoff = executor.getRejectedExecutionHandler();
        final var ready = new CountDownLatch(1);
        final var start = new CountDownLatch(1);
        final var calls = new AtomicInteger();
        final var worker = new CompletableFuture<Thread>();
        executor.setThreadFactory(task -> null);
        executor.setRejectedExecutionHandler((task, pool) -> {
            // Admission has succeeded. Interrupt the physical transfer before the worker can take it.
            executor.setThreadFactory(loop -> new Thread(() -> {
                await(start);
                loop.run();
            }));
            Thread.currentThread().interrupt();
            ready.countDown();
            handoff.rejectedExecution(task, pool);
        });
        final var submission = new FutureTask<>(() -> {
            executor.execute(() -> {
                calls.incrementAndGet();
                worker.complete(Thread.currentThread());
            });
            return Thread.currentThread().isInterrupted();
        });
        final var caller = new Thread(submission);
        try {
            caller.start();
            await(ready);
            ReplayBarrier.awaitState(() -> !caller.isInterrupted(), "the interrupted offer returned");
            assertThat(executor.admission.hasCapacity()).isFalse();
            start.countDown();
            assertThat(ReplayBarrier.await(submission, "handoff accepted")).isTrue();
            assertThat(ReplayBarrier.await(worker, "task entry")).isNotSameAs(caller);
        } finally {
            start.countDown();
            executor.shutdown();
            ReplayBarrier.awaitTermination(executor);
        }
        assertThat(calls).hasValue(1);
    }

    @Test
    void concurrentProducersCannotOversubscribeTheWaitingQueue() throws Exception {
        final MailSendExecutor executor = new MailSendExecutor(2, 1, new AsyncQueueConfig(5, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
        final CountDownLatch started = new CountDownLatch(2);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger completedQueuedTasks = new AtomicInteger();
        try {
            for (int worker = 0; worker < 2; worker++) {
                executor.execute(() -> {
                    started.countDown();
                    await(release);
                });
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            final List<CompletableFuture<Boolean>> admissions = new ArrayList<>();
            for (int caller = 0; caller < 24; caller++) {
                admissions.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        executor.execute(completedQueuedTasks::incrementAndGet);
                        return true;
                    } catch (MailSendRejectedException rejected) {
                        assertThat(rejected.getReason()).isEqualTo(AsyncQueueRejectionReason.QUEUE_FULL);
                        return false;
                    }
                }));
            }
            int accepted = 0;
            for (CompletableFuture<Boolean> admission : admissions) {
                if (admission.get(5, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            assertThat(accepted).isEqualTo(5);
            assertThat(executor.snapshot().getQueuedCount()).isEqualTo(5);
            assertThat(executor.snapshot().getRejectionCounts()).containsEntry(AsyncQueueRejectionReason.QUEUE_FULL, 19L);
        } finally {
            release.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(completedQueuedTasks).hasValue(5);
    }

    @Test
    void workersAreNonDaemonEvenWhenSubmittedFromADaemonThread() throws Exception {
        final MailSendExecutor executor = new MailSendExecutor(1, 1, new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
        try {
            final CompletableFuture<Boolean> daemonWorker = new CompletableFuture<>();
            final Thread daemonCaller = new Thread(() -> executor.execute(() -> daemonWorker.complete(Thread.currentThread().isDaemon())));
            daemonCaller.setDaemon(true);
            daemonCaller.start();
            assertThat(daemonWorker.get(5, TimeUnit.SECONDS)).isFalse();
            daemonCaller.join(5000);
            assertThat(daemonCaller.isAlive()).isFalse();
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 4})
    void capacityExcludesActiveWorkers(final int capacity) throws Exception {
        final MailSendExecutor executor = new MailSendExecutor(3, 1,
                new AsyncQueueConfig(capacity, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
        final CountDownLatch started = new CountDownLatch(3);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            for (int worker = 0; worker < 3; worker++) {
                executor.execute(() -> {
                    started.countDown();
                    await(release);
                });
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int queued = 0; queued < capacity; queued++) {
                executor.execute(() -> await(release));
            }
            assertThatThrownBy(() -> executor.execute(() -> { throw new AssertionError("Rejected work ran"); }))
                    .isInstanceOf(MailSendRejectedException.class);
            assertThat(executor.snapshot().getActiveCount()).isEqualTo(3);
            assertThat(executor.snapshot().getQueuedCount()).isEqualTo(capacity);
        } finally {
            release.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void shutdownReleasesAnAdmissionWaiterAndDoesNotDiscardAcceptedWork(final int capacity) throws Exception {
        final MailSendExecutor executor = new MailSendExecutor(1, 1,
                new AsyncQueueConfig(capacity, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofMillis(10000)));
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch submitting = new CountDownLatch(1);
        final AtomicReference<Thread> callerThread = new AtomicReference<>();
        try {
            executor.execute(() -> {
                started.countDown();
                await(release);
            });
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            final CompletableFuture<Void> queued = capacity == 0 ? CompletableFuture.completedFuture(null)
                    : CompletableFuture.runAsync(() -> { }, executor);
            final CompletableFuture<Throwable> rejected = CompletableFuture.supplyAsync(() -> {
                callerThread.set(Thread.currentThread());
                submitting.countDown();
                try {
                    executor.execute(() -> { throw new AssertionError("Rejected work ran"); });
                    return null;
                } catch (MailSendRejectedException failure) {
                    return failure;
                }
            });
            assertThat(submitting.await(5, TimeUnit.SECONDS)).isTrue();
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (callerThread.get().getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(callerThread.get().getState()).isEqualTo(Thread.State.TIMED_WAITING);
            executor.shutdown();
            assertThat(((MailSendRejectedException) rejected.get(2, TimeUnit.SECONDS)).getReason())
                    .isEqualTo(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            release.countDown();
            queued.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aWaitingSenderRestartsWorkersThatExpiredWhileThePlacesWereReserved(final int capacity) throws Exception {
        final var executor = new MailSendExecutor(1, 1,
                new AsyncQueueConfig(capacity, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofSeconds(5)));
        final var timers = new ScheduledThreadPoolExecutor(1);
        try {
            executor.prestartCoreThread();
            try (var first = executor.admission.reserve(0, 0, timers, () -> true);
                 var second = capacity == 0 ? null : executor.admission.reserve(0, 0, timers, () -> true)) {
                final var ran = new CompletableFuture<Thread>();
                final var sender = new Thread(() -> executor.execute(() -> ran.complete(Thread.currentThread())));
                sender.start();
                final long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (sender.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until) {
                    Thread.yield();
                }
                assertThat(sender.getState()).isEqualTo(Thread.State.TIMED_WAITING);
                awaitWorkerExpiry(executor);
                first.close();
                assertThat(ran.get(3, TimeUnit.SECONDS)).isNotSameAs(sender);
                sender.join(2000);
                assertThat(sender.isAlive()).isFalse();
                assertThat(executor.snapshot().getRejectionCounts().values()).containsOnly(0L);
            }
        } finally {
            timers.shutdownNow();
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void anIdleExecutorRestartsAfterItsLastWorkerExpires() throws Exception {
        final MailSendExecutor executor = new MailSendExecutor(1, 1,
                new AsyncQueueConfig(1, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofMillis(1000)));
        try {
            for (int attempt = 0; attempt < 20; attempt++) {
                CompletableFuture.runAsync(() -> { }, executor).get(2, TimeUnit.SECONDS);
                awaitWorkerExpiry(executor);
            }
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void awaitWorkerExpiry(final MailSendExecutor executor) {
        try {
            final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (executor.getPoolSize() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertThat(executor.getPoolSize()).isZero();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
