package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import jakarta.mail.MessagingException;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.ArgumentMatchers.any;

@Timeout(15)
class MailSendRetrySchedulingTest {
    private interface StandaloneRetry<T> extends MailSendOperation.RetryingWork<T> {
        @Override default boolean retains(final MailSendOperations participant) { return false; }
    }

    @Test
    void failedDispatcherStartupReturnsItsPermitBeforeTheNextCallerArrives() {
        final var alarms = new ScheduledThreadPoolExecutor(1);
        final var attempts = new AtomicInteger();
        final var failure = new IllegalStateException("no thread");
        final var operation = mock(MailSendOperation.class);
        try (var retries = new MailSendRetryCoordinator(1, alarms, action -> {
            if (attempts.getAndIncrement() == 0) {
                throw failure;
            }
            return new Thread(action);
        })) {
            assertThatThrownBy(() -> retries.reserve(operation, Duration.ZERO)).isSameAs(failure);
            try (var next = retries.reserve(operation, Duration.ZERO)) {
                assertThat(next).isNotNull();
                assertThatThrownBy(() -> retries.reserve(operation, Duration.ZERO)).hasMessageContaining("waiting capacity");
            }
        } finally {
            alarms.shutdownNow();
        }
    }

    @Test
    void aFailingAlarmCancellationCannotStrandAReleasedPermit() {
        final var failure = new IllegalStateException("alarm refused cancellation");
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                final var alarm = mock(ScheduledFuture.class);
                when(alarm.cancel(false)).thenThrow(failure);
                return alarm;
            }
        };
        final var operation = mock(MailSendOperation.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(operation).withinParticipants(any(Runnable.class));
        try (var retries = new MailSendRetryCoordinator(1, timers, Thread::new)) {
            final var ticket = retries.reserve(operation, Duration.ZERO);
            ticket.activate();
            assertThatThrownBy(ticket::close).isSameAs(failure);
            try (var next = retries.reserve(operation, Duration.ZERO)) {
                ticket.close();
                assertThat(next).isNotNull();
                assertThatThrownBy(() -> retries.reserve(operation, Duration.ZERO)).hasMessageContaining("waiting capacity");
            }
        } finally {
            timers.shutdownNow();
        }
    }

    private enum PeerActivation { FIRST, SECOND, AFTER_WITHDRAWAL }

    @ParameterizedTest
    @EnumSource(PeerActivation.class)
    void aLateAlarmCannotDispatchAWithdrawnRetryWhileItsReporterWaits(final PeerActivation activation) throws Exception {
        final var signals = new ArrayList<Runnable>();
        final var alarms = new ArrayList<ScheduledFuture<?>>();
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                final var alarm = super.schedule(action, delay, unit);
                signals.add(action);
                alarms.add(alarm);
                return alarm;
            }
        };
        timers.setRemoveOnCancelPolicy(true);
        final var calls = new LinkedBlockingQueue<MailSendRetryCoordinator.Ticket>();
        final var operation = recordResumptions(calls);
        final Duration delay = Duration.ofHours(1);
        try (var retries = new MailSendRetryCoordinator(2, timers, Thread::new);
             var stopped = retries.reserve(operation, delay);
             var live = retries.reserve(operation, delay)) {
            final int peer = activation == PeerActivation.FIRST ? 0 : 1;
            if (activation == PeerActivation.FIRST) {
                live.activate();
            }
            stopped.activate();
            if (activation == PeerActivation.SECOND) {
                live.activate();
            }
            stopped.withdraw();
            assertThat(alarms.get(1 - peer).isCancelled()).as("cancel before reporting").isTrue();
            signals.get(1 - peer).run();
            if (activation == PeerActivation.AFTER_WITHDRAWAL) {
                live.activate();
            }
            assertThat(alarms.get(peer).isDone()).isFalse();
            assertThat(timers.getQueue()).containsExactly((Runnable) alarms.get(peer));
            signals.get(peer).run();
            assertThat(calls.poll(5, SECONDS)).isSameAs(live);
            assertThatThrownBy(() -> retries.reserve(operation, delay)).hasMessageContaining("waiting capacity");

            stopped.close();
            stopped.close();
            try (var replacement = retries.reserve(operation, delay)) {
                assertThat(replacement).isNotNull();
                assertThatThrownBy(() -> retries.reserve(operation, delay)).hasMessageContaining("waiting capacity");
            }
        } finally {
            timers.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void twoReadyAlarmsResumeOnlyTheirOwnLiveTickets(final boolean withdrawFirst, final boolean secondAlarmFirst) throws Exception {
        final var alarms = new ArrayList<Runnable>();
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                alarms.add(action);
                return mock(ScheduledFuture.class);
            }
        };
        final var start = new CountDownLatch(1);
        final var dispatcher = new AtomicReference<Thread>();
        final var firstCalls = new LinkedBlockingQueue<MailSendRetryCoordinator.Ticket>();
        final var secondCalls = new LinkedBlockingQueue<MailSendRetryCoordinator.Ticket>();
        final var firstOwner = recordResumptions(firstCalls);
        final var secondOwner = recordResumptions(secondCalls);
        final Duration delay = Duration.ofHours(1);
        try (var retries = new MailSendRetryCoordinator(2, timers, task -> {
            final var worker = new Thread(() -> {
                await(start);
                task.run();
            });
            dispatcher.set(worker);
            return worker;
        }); var first = retries.reserve(firstOwner, delay); var second = retries.reserve(secondOwner, delay)) {
            first.activate();
            second.activate();
            assertThat(alarms).hasSize(2);
            if (secondAlarmFirst) {
                Collections.reverse(alarms);
            }
            alarms.forEach(Runnable::run);
            if (withdrawFirst) {
                first.withdraw();
            }
            start.countDown();
            // The dispatcher has drained both signals. Either operation could have gone first.
            ReplayBarrier.awaitState(() -> {
                final var info = ManagementFactory.getThreadMXBean().getThreadInfo(dispatcher.get().getId());
                return info != null && info.getThreadState() == Thread.State.WAITING && info.getLockInfo() != null
                        && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(retries);
            }, "dispatcher waiting for another alarm");
            assertThat(secondCalls).containsExactly(second);
            if (withdrawFirst) {
                assertThat(firstCalls).isEmpty();
            } else {
                assertThat(firstCalls).containsExactly(first);
            }
            assertThatThrownBy(() -> retries.reserve(firstOwner, delay)).hasMessageContaining("waiting capacity");
        } finally {
            start.countDown();
            timers.shutdownNow();
        }
    }

    private static MailSendOperation<?> recordResumptions(final LinkedBlockingQueue<MailSendRetryCoordinator.Ticket> calls) {
        final var operation = mock(MailSendOperation.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(operation).withinParticipants(any(Runnable.class));
        doAnswer(call -> {
            calls.add(call.getArgument(0));
            return null;
        }).when(operation).resume(any());
        return operation;
    }

    @Test
    void aRetryTimerUsesOnlyTheDelayRemainingAfterParking() throws Exception {
        final var armed = new AtomicReference<Duration>();
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                armed.set(Duration.ofNanos(unit.toNanos(delay)));
                return super.schedule(action, delay, unit);
            }
        };
        final var owner = new MailSendOperations(configuration(mock(ExecutorService.class)), timers);
        final var operation = owner.<Void>begin(value -> { }, failure -> { });
        final Duration delay = Duration.ofHours(1);
        try (var ticket = owner.reserveRetry(operation, delay)) {
            final long parked = System.nanoTime();
            // The previous turn can still be returning its place when this ticket starts waiting.
            final var worker = Executors.newSingleThreadExecutor();
            try {
                final var elapsed = worker.submit(() -> Duration.ofNanos(System.nanoTime() - parked)).get(5, SECONDS);
                ticket.activate();
                assertThat(elapsed).isPositive();
                assertThat(armed.get()).isPositive().isLessThanOrEqualTo(delay.minus(elapsed));
            } finally {
                worker.shutdownNow();
            }
        } finally {
            operation.executeSync(() -> null);
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void timerRejectionBeforeCancellationRetainsTheRefusalAndTheSchedulerFailure() throws Exception {
        final var rejection = new RejectedExecutionException("scheduler unavailable");
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                throw rejection;
            }
        };
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any());
        final var owner = new MailSendOperations(configuration(executor), timers);
        final var operation = owner.<String>begin(value -> { }, failure -> { });
        final var release = new CountDownLatch(1);
        owner.completeUnstarted(null, () -> await(release));
        try {
            operation.schedule(() -> operation.executeRetrying(retryOnce()));
            operation.handle().requestCancellation();
            assertThat(operation.handle().getCompletion()).isNotDone();
            assertThatThrownBy(() -> owner.reserveRetry(operation, Duration.ZERO)).hasMessageContaining("waiting capacity");
            release.countDown();
            final Throwable failure = operation.handle().getCompletion().handle((v, error) -> error).get(5, SECONDS);
            assertThat(failure).hasMessage("refused");
            assertThat(failure.getSuppressed()).singleElement().satisfies(reason ->
                    assertThat(reason.getSuppressed()).containsExactly(rejection));
            owner.reserveRetry(operation, Duration.ZERO).close();
        } finally {
            release.countDown();
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void aRetryNeverCompetesWithItsOwnWorkerForTheOnlyPlace() throws Exception {
        final MailSendExecutor executor = rejectWhenFull(0);
        final AtomicBoolean availableAtActivation = new AtomicBoolean();
        final AtomicBoolean protectedAtActivation = new AtomicBoolean();
        final AtomicReference<MailSendOperations> initiating = new AtomicReference<>();
        final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                availableAtActivation.set(executor.admission.hasCapacity());
                protectedAtActivation.set(initiating.get().isCurrentOperation());
                return super.schedule(alarm, delay, unit);
            }
        };
        final MailSendOperations owner = new MailSendOperations(configuration(executor), timers);
        initiating.set(owner);
        final MailSendOperation<String> operation = owner.begin(value -> { }, failure -> { });
        try {
            operation.schedule(() -> operation.executeRetrying(retryOnce()));
            assertThat(operation.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
            assertThat(availableAtActivation).as("previous worker returned its admission place before timer activation").isTrue();
            assertThat(protectedAtActivation).as("timer handoff cannot wait for the pending operation").isTrue();
        } finally {
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void dispatchCanHaveAPlaceWhileStillWaitingForWorkerPickup(final int capacity) throws Exception {
        final var executor = rejectWhenFull(capacity);
        final var first = new CountDownLatch(1);
        final var allowReply = new CountDownLatch(1);
        final var returnWorker = new CountDownLatch(1);
        final var handoff = new CountDownLatch(1);
        final var original = executor.getRejectedExecutionHandler();
        executor.setRejectedExecutionHandler((task, pool) -> {
            handoff.countDown();
            original.rejectedExecution(task, pool);
        });
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                final var future = super.schedule(alarm, delay, unit);
                // The first worker is still in afterExecute. An alarm can already dispatch the retry.
                await(returnWorker);
                return future;
            }
        };
        final var owner = new MailSendOperations(configuration(executor), timers);
        final MailSendOperation<String> send = owner.beginAsync(value -> { }, failure -> { });
        try {
            send.schedule(() -> {
                first.countDown();
                await(allowReply);
                return send.executeRetrying(retryOnce());
            });
            await(first);
            if (capacity > 0) {
                executor.execute(() -> { });
            }
            allowReply.countDown();
            await(handoff);
            assertThat(executor.admission.availablePlaces()).isZero();
            assertThat(executor.getQueue()).hasSize(capacity);
            assertThat(send.handle().getCompletion()).isNotDone();
            returnWorker.countDown();
            assertThat(send.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
        } finally {
            allowReply.countDown();
            returnWorker.countDown();
            send.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void cancellingDuringRetryHandoffCannotLeaveAGhostInTheQueue() throws Exception {
        final MailSendExecutor executor = spy(rejectWhenFull(1));
        final MailSendOperations owner = new MailSendOperations(configuration(executor));
        final AtomicReference<Thread> dispatcher = new AtomicReference<>();
        final CountDownLatch beforeEnqueue = new CountDownLatch(1);
        final CountDownLatch enqueue = new CountDownLatch(1);
        final CountDownLatch handedOff = new CountDownLatch(1);
        final CountDownLatch busy = new CountDownLatch(1);
        final CountDownLatch freeWorker = new CountDownLatch(1);
        final AtomicInteger outcomes = new AtomicInteger();
        final MailSendOperation<String> operation = owner.begin(value -> outcomes.incrementAndGet(), failure -> outcomes.incrementAndGet());
        doAnswer(call -> {
            if (call.getArgument(0, MailSendOperation.Turn.class).isResuming()) {
                dispatcher.set(Thread.currentThread());
                beforeEnqueue.countDown();
                await(enqueue);
                try { return call.callRealMethod(); }
                finally { handedOff.countDown(); }
            }
            return call.callRealMethod();
        }).when(executor).execute(any(MailSendOperation.Turn.class));
        try {
            operation.schedule(() -> operation.executeRetrying(retryOnce()));
            assertThat(beforeEnqueue.await(5, SECONDS)).isTrue();
            executor.execute(() -> {
                busy.countDown();
                await(freeWorker);
            });
            assertThat(busy.await(5, SECONDS)).isTrue();
            // Stop after the pre-admission check, while the task is still invisible to queue removal.
            synchronized (executor.admission) {
                enqueue.countDown();
                awaitAdmissionMonitor(dispatcher.get(), executor.admission);
                operation.handle().requestCancellation();
            }
            assertThat(operation.handle().getCompletion().handle((v, error) -> error).get(5, SECONDS))
                    .isInstanceOf(MailSendCancelledException.class).hasRootCauseMessage("refused");
            assertThat(handedOff.await(5, SECONDS)).isTrue();
            assertThat(executor.getQueue()).isEmpty();
            assertThat(executor.admission.availablePlaces()).isOne();
            assertThat(outcomes).hasValue(1);
        } finally {
            enqueue.countDown();
            freeWorker.countDown();
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
            executor.shutdown();
        }
    }

    private static void awaitAdmissionMonitor(final Thread dispatcher, final MailSendAdmission admission) throws InterruptedException {
        final long until = System.nanoTime() + SECONDS.toNanos(3);
        while (System.nanoTime() < until) {
            final var info = ManagementFactory.getThreadMXBean().getThreadInfo(dispatcher.getId());
            if (info != null && info.getThreadState() == Thread.State.BLOCKED
                    && info.getLockOwnerId() == Thread.currentThread().getId()
                    && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(admission)) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("The retry did not reach admission");
    }

    @Test
    void anOldTimerCannotRejectOrStartItsSuccessor() throws Exception {
        final var first = new AtomicReference<Runnable>();
        final var next = new AtomicReference<Runnable>();
        final var armed = new CountDownLatch(1);
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                if (first.compareAndSet(null, alarm)) {
                    alarm.run();
                    await(armed);
                    throw new RejectedExecutionException("late failure after timer fired");
                }
                next.set(alarm);
                armed.countDown();
                return super.schedule(alarm, delay, unit);
            }
        };
        final var inline = mock(ExecutorService.class);
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(inline).execute(any());
        final var owner = new MailSendOperations(configuration(inline), timers);
        final var operation = owner.<String>begin(value -> { }, failure -> { });
        final var attempts = new AtomicInteger();
        final var cleanups = new AtomicInteger();
        try {
            operation.schedule(() -> operation.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    return attempts.incrementAndGet() < 3 ? MailSendOperation.RetryResult.retry(Duration.ofHours(1))
                            : MailSendOperation.RetryResult.completed("accepted");
                }
                @Override public RuntimeException lastFailure() { return new MailerException("temporary refusal"); }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { cleanups.incrementAndGet(); }
            }));
            first.get().run();
            assertThat(attempts).hasValue(2);
            assertThat(operation.handle().getCompletion()).isNotDone();
            next.get().run();
            assertThat(operation.handle().getCompletion().get(3, SECONDS)).isEqualTo("accepted");
            assertThat(attempts).hasValue(3);
            assertThat(cleanups).hasValue(1);
            assertThat(timers.getQueue()).isEmpty();
        } finally {
            armed.countDown();
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void aLateExecutorTaskCannotRunTheNextRetryTurn() throws Exception {
        final ExecutorService executor = mock(ExecutorService.class);
        final var previous = new AtomicReference<Runnable>();
        final var calls = new AtomicInteger();
        final var owner = new MailSendOperations(configuration(executor));
        doAnswer(call -> {
            final Runnable current = call.getArgument(0);
            if (previous.compareAndSet(null, current)) {
                current.run();
            } else {
                // Replay a stale callback during the new handoff, before declining the actual new turn.
                previous.get().run();
                throw new RejectedExecutionException("declining current turn");
            }
            return null;
        }).when(executor).execute(any());
        final var send = owner.<String>begin(value -> calls.incrementAndGet(), failure -> calls.incrementAndGet());
        try {
            send.schedule(() -> send.executeRetrying(retryOnce()));
            final Throwable failure = send.handle().getCompletion().handle((value, error) -> error).get(5, SECONDS);
            assertThat(failure).hasMessage("refused");
            assertThat(failure.getSuppressed()).singleElement().satisfies(reason ->
                    assertThat(reason).hasMessageContaining("could not resume"));
            assertThat(calls).hasValue(1);
        } finally {
            send.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void aRealCompetitorCanStillTakeTheReturnedPlaceBeforeTheRetry() throws Exception {
        final MailSendExecutor executor = rejectWhenFull(0);
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                return super.schedule(() -> {
                    executor.execute(() -> {
                        occupied.countDown();
                        await(release);
                    });
                    alarm.run();
                }, delay, unit);
            }
        };
        final MailSendOperations owner = new MailSendOperations(configuration(executor), timers);
        final MailSendOperation<String> operation = owner.begin(value -> { }, failure -> { });
        try {
            operation.schedule(() -> operation.executeRetrying(retryOnce()));
            assertThat(occupied.await(5, SECONDS)).isTrue();
            final Throwable failure = operation.handle().getCompletion().handle((value, error) -> error).get(5, SECONDS);
            assertThat(failure).hasMessage("refused");
            assertThat(failure.getSuppressed()).singleElement().satisfies(reason ->
                    assertThat(reason).hasMessageContaining("could not resume"));
        } finally {
            release.countDown();
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
            executor.shutdown();
        }
    }

    private static MailSendExecutor rejectWhenFull(final int queueCapacity) {
        return new MailSendExecutor(1, 0, new AsyncQueueConfig(queueCapacity, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    }

    private static MailSendOperation.RetryingWork<String> retryOnce() {
        return new StandaloneRetry<>() {
            private int turns;
            @Override public MailSendOperation.RetryResult<String> execute() {
                return ++turns == 1 ? MailSendOperation.RetryResult.retry(Duration.ofNanos(1))
                        : MailSendOperation.RetryResult.completed("accepted");
            }
            @Override public RuntimeException lastFailure() { return new MailerException("refused"); }
            @Override public void waiting() { }
            @Override public void resumed() { }
            @Override public void close() { }
        };
    }

    @Test
    void lateCancellationCannotRewriteARejectedRetryWaitingForReporting() throws Exception {
        final MailSendExecutor executor = spy(rejectWhenFull(1));
        final var alarm = new AtomicReference<Runnable>();
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                alarm.set(action);
                return super.schedule(action, delay, unit);
            }
        };
        final MailSendOperations owner = new MailSendOperations(configuration(executor), timers);
        final RuntimeException rejection = new RejectedExecutionException("no room");
        doAnswer(call -> {
            if (call.getArgument(0, MailSendOperation.Turn.class).isResuming()) {
                throw rejection;
            }
            return call.callRealMethod();
        }).when(executor).execute(any(MailSendOperation.Turn.class));
        final CountDownLatch reporting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch armed = new CountDownLatch(1);
        final MailSendOperation<String> retry = owner.begin(unused -> { }, failure -> { });
        try {
            final var freeWorker = new CountDownLatch(1);
            final var blocker = owner.begin(unused -> { }, failure -> { reporting.countDown(); await(release); });
            executor.execute(() -> await(freeWorker));
            blocker.schedule(() -> null);
            blocker.handle().requestCancellation();
            freeWorker.countDown();
            assertThat(reporting.await(3, SECONDS)).isTrue();
            final var receipt = mock(MailSubmissionReceipt.class);
            final var refusal = new MailSubmissionException("temporary refusal", new MessagingException("451"), receipt);
            retry.schedule(() -> retry.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    return MailSendOperation.RetryResult.retry(Duration.ofHours(1));
                }
                @Override public RuntimeException lastFailure() { return refusal; }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { }
            }));
            // The same worker can take this task only after the refusal has parked.
            executor.execute(armed::countDown);
            assertThat(armed.await(3, SECONDS)).isTrue();
            assertThat(timers.getQueue()).hasSize(1);
            alarm.get().run();
            final long until = System.nanoTime() + SECONDS.toNanos(3);
            while (!timers.getQueue().isEmpty() && System.nanoTime() < until) {
                Thread.sleep(1);
            }
            assertThat(owner.timers().getQueue()).isEmpty();
            assertThat(executor.snapshot().getPendingCompletionCount()).isZero();
            assertThatThrownBy(() -> owner.reserveRetry(retry, Duration.ofHours(1))).hasMessageContaining("waiting capacity");
            retry.handle().requestCancellation();
            release.countDown();
            assertThat(retry.handle().getCompletion().handle((v, failure) -> failure).get(3, SECONDS)).isSameAs(refusal);
            assertThat(refusal.getSuppressed()).singleElement().satisfies(reason ->
                    assertThat(reason.getSuppressed()).containsExactly(rejection));
            assertThat(refusal.getSubmissionReceipt()).containsSame(receipt);
            owner.reserveRetry(retry, Duration.ofHours(1)).close();
        } finally {
            release.countDown();
            retry.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void initialAndRetryExecutorCallbacksBothRunWithinTheirOwner() throws Exception {
        final ExecutorService executor = mock(ExecutorService.class);
        final var owner = new MailSendOperations(configuration(executor));
        final var guarded = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();
        doAnswer(call -> {
            guarded.add(owner.isCurrentOperation());
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(executor).execute(any());
        final var send = owner.<String>begin(value -> { }, failure -> { });
        try {
            send.schedule(() -> send.executeRetrying(retryOnce()));
            assertThat(send.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
            assertThat(guarded).containsExactly(true, true);
            assertThat(owner.isCurrentOperation()).isFalse();
        } finally {
            send.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void rejectedResumptionRetainsTheRefusalAndRetiresTheSameOperation() throws Exception {
        final ExecutorService executor = mock(ExecutorService.class);
        final AtomicInteger admissions = new AtomicInteger();
        doAnswer(invocation -> {
            if (admissions.incrementAndGet() > 1) { throw new RejectedExecutionException("fixture resumption rejected"); }
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(executor).execute(any());
        final MailSendOperations owner = new MailSendOperations(configuration(executor));
        final RuntimeException refusal = new MailerException("genuine refused attempt");
        final AtomicInteger invocations = new AtomicInteger();
        final AtomicInteger outcomes = new AtomicInteger();
        final AtomicBoolean closed = new AtomicBoolean();
        final MailSendOperation<String> operation = owner.begin(value -> outcomes.incrementAndGet(), failure -> outcomes.incrementAndGet());
        try {
            operation.schedule(() -> operation.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    invocations.incrementAndGet();
                    return MailSendOperation.RetryResult.retry(Duration.ofNanos(1));
                }
                @Override public RuntimeException lastFailure() { return refusal; }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { closed.set(true); }
            }));
            final Throwable terminal = operation.handle().getCompletion().handle((value, failure) -> failure).get(5, SECONDS);
            assertThat(terminal).isSameAs(refusal);
            assertThat(terminal.getSuppressed()).anySatisfy(reason -> assertThat(reason).hasMessageContaining("could not resume"));
            assertThat(invocations).hasValue(1);
            assertThat(outcomes).hasValue(1);
            assertThat(closed).isTrue();
        } finally {
            operation.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void anExecutorThrowingAfterInlineResumptionCannotRetireTheNextTicket() throws Exception {
        final ExecutorService executor = mock(ExecutorService.class);
        final AtomicInteger handoffs = new AtomicInteger();
        doAnswer(call -> {
            final int turn = handoffs.incrementAndGet();
            call.getArgument(0, Runnable.class).run();
            if (turn == 2) {
                throw new IllegalStateException("Executor decorator failed after running the action");
            }
            return null;
        }).when(executor).execute(any());
        final var owner = new MailSendOperations(configuration(executor));
        final MailSendOperation<String> send = owner.begin(value -> { }, failure -> { });
        final AtomicInteger attempts = new AtomicInteger();
        try {
            send.schedule(() -> send.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    return attempts.incrementAndGet() < 3 ? MailSendOperation.RetryResult.retry(Duration.ofNanos(1))
                            : MailSendOperation.RetryResult.completed("accepted");
                }
                @Override public RuntimeException lastFailure() { return new MailerException("temporary refusal"); }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { }
            }));
            assertThat(send.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
            assertThat(attempts).hasValue(3);
        } finally {
            send.handle().requestCancellation();
            owner.shutdown().get(5, SECONDS);
        }
    }

    @Test
    void anInlineResumptionCannotBeCompletedByThePreviousExecutionTurn() throws Exception {
        final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
        final ExecutorService executor = mock(ExecutorService.class);
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(executor).execute(any());
        final MailSendOperations owner = new MailSendOperations(configuration(executor), timers);
        try {
            for (int index = 0; index < 100; index++) {
                final AtomicInteger turns = new AtomicInteger();
                final MailSendOperation<String> operation = owner.begin(value -> assertThat(value).isEqualTo("accepted"),
                        failure -> { throw new AssertionError(failure); });
                operation.schedule(() -> operation.executeRetrying(new StandaloneRetry<>() {
                    @Override public MailSendOperation.RetryResult<String> execute() {
                        return turns.incrementAndGet() == 1
                                ? MailSendOperation.RetryResult.retry(Duration.ofNanos(1))
                                : MailSendOperation.RetryResult.completed("accepted");
                    }
                    @Override public RuntimeException lastFailure() { return new MailerException("temporary refusal"); }
                    @Override public void waiting() { }
                    @Override public void resumed() { }
                    @Override public void close() { }
                }));
                assertThat(operation.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
                assertThat(turns).hasValue(2);
            }
            owner.shutdown().get(5, SECONDS);
        } finally { timers.shutdownNow(); }
    }
    @Test
    void shutdownDuringAnInlineRetryDoesNotInterruptTheExecutingDispatcher() throws Exception {
        final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
        final ExecutorService executor = mock(ExecutorService.class);
        final Thread submittingThread = Thread.currentThread();
        final CountDownLatch retryEntered = new CountDownLatch(1);
        final CountDownLatch releaseRetry = new CountDownLatch(1);
        final CountDownLatch resumedReturned = new CountDownLatch(1);
        final AtomicBoolean interrupted = new AtomicBoolean(true);
        doAnswer(invocation -> {
            final boolean resumed = Thread.currentThread() != submittingThread;
            try { ((Runnable) invocation.getArgument(0)).run(); }
            finally {
                if (resumed) {
                    interrupted.set(Thread.currentThread().isInterrupted());
                    resumedReturned.countDown();
                }
            }
            return null;
        }).when(executor).execute(any());
        final MailSendOperations owner = new MailSendOperations(configuration(executor), timers);
        final AtomicInteger turns = new AtomicInteger();
        final MailSendOperation<String> operation = owner.begin(value -> { }, failure -> { throw new AssertionError(failure); });
        try {
            operation.schedule(() -> operation.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    if (turns.incrementAndGet() == 1) { return MailSendOperation.RetryResult.retry(Duration.ofNanos(1)); }
                    retryEntered.countDown();
                    await(releaseRetry);
                    return MailSendOperation.RetryResult.completed("accepted");
                }
                @Override public RuntimeException lastFailure() { return new MailerException("temporary refusal"); }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { }
            }));
            assertThat(retryEntered.await(5, SECONDS)).isTrue();
            final var drained = owner.shutdown();
            assertThat(drained).isNotDone();
            releaseRetry.countDown();
            assertThat(operation.handle().getCompletion().get(5, SECONDS)).isEqualTo("accepted");
            drained.get(5, SECONDS);
            assertThat(resumedReturned.await(5, SECONDS)).isTrue();
            assertThat(interrupted).isFalse();
        } finally {
            releaseRetry.countDown();
            owner.shutdown().get(5, SECONDS);
            timers.shutdownNow();
        }
    }

    @Test
    void cancelledTimerCannotExecuteAgainAndReleasesWaitingCapacity() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final MailSendOperations owner = new MailSendOperations(configuration(executor));
        final AtomicInteger turns = new AtomicInteger();
        final CountDownLatch parked = new CountDownLatch(1);
        final AtomicBoolean closed = new AtomicBoolean();
        final MailSendOperation<String> operation = owner.begin(value -> { }, failure -> { });
        final RuntimeException refusal = new MailerException("retained refusal");
        final MailSendOperation.RetryingWork<String> work = new StandaloneRetry<>() {
            @Override public MailSendOperation.RetryResult<String> execute() {
                turns.incrementAndGet();
                return MailSendOperation.RetryResult.retry(Duration.ofHours(1));
            }
            @Override public RuntimeException lastFailure() { return refusal; }
            @Override public void waiting() { parked.countDown(); }
            @Override public void resumed() { }
            @Override public void close() { closed.set(true); }
        };
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            assertThat(parked.await(5, SECONDS)).isTrue();
            executor.submit(() -> { }).get(5, SECONDS); // The first execution has returned, not merely entered its waiting callback.
            operation.handle().requestCancellation();
            final Throwable failure = operation.handle().getCompletion().handle((value, cause) -> cause).get(5, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasCause(refusal);
            assertThat(closed).isTrue();
            assertThat(turns).hasValue(1);
            owner.shutdown().get(5, SECONDS);
            assertThat(executor.isShutdown()).isFalse();
        } finally { executor.shutdownNow(); }
    }

    @Test
    void queuedResumptionKeepsItsPermitUntilExecutionAndCancellationRemovesIt() throws Exception {
        final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, MILLISECONDS, new LinkedBlockingQueue<>());
        // Preserve the delegated user-executor boundary while exposing the queue to this fixture.
        final ExecutorService executor = Executors.unconfigurableExecutorService(worker);
        final MailSendOperations owner = new MailSendOperations(configuration(executor));
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final CountDownLatch resumedQueue = new CountDownLatch(1);
        final AtomicInteger turns = new AtomicInteger();
        final MailSendOperation<String> operation = owner.begin(value -> { }, failure -> { });
        try {
            operation.schedule(() -> operation.executeRetrying(new StandaloneRetry<>() {
                @Override public MailSendOperation.RetryResult<String> execute() {
                    turns.incrementAndGet();
                    executor.execute(() -> {
                        resumedQueue.countDown();
                        awaitExplicitRelease(releaseWorker);
                    });
                    return MailSendOperation.RetryResult.retry(Duration.ofNanos(1));
                }
                @Override public RuntimeException lastFailure() { return new MailerException("refused"); }
                @Override public void waiting() { }
                @Override public void resumed() { }
                @Override public void close() { }
            }));
            assertThat(resumedQueue.await(5, SECONDS)).isTrue();
            final long deadline = System.nanoTime() + SECONDS.toNanos(5);
            while (worker.getQueue().isEmpty() && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertThat(worker.getQueue()).singleElement().isInstanceOfSatisfying(
                    MailSendOperation.Turn.class, turn -> assertThat(turn.isResuming()).isTrue());
            operation.handle().requestCancellation();
            assertThat(operation.handle().getCompletion().handle((value, failure) -> failure).get(5, SECONDS)).isInstanceOf(MailSendCancelledException.class);
            releaseWorker.countDown();
            executor.submit(() -> { }).get(5, SECONDS);
            assertThat(turns).hasValue(1);
            owner.shutdown().get(5, SECONDS);
        } finally {
            releaseWorker.countDown();
            executor.shutdownNow();
        }
    }

    private static OperationalConfig configuration(final ExecutorService executor) {
        final OperationalConfig config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(executor);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        return config;
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void awaitExplicitRelease(final CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
