package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@Timeout(15)
class MailSendOperationTest {
    // Mockito's first agent attachment belongs to fixture setup, not the timed concurrency exercise.
    private final OperationalConfig config = mock(OperationalConfig.class);

    @Test
    void settingADeadlineAndCompletingDrainRunOutsideTheLifecycleDecision() throws Exception {
        final var owner = new AtomicReference<MailSendOperations>();
        final var scheduledInside = new AtomicBoolean();
        final var scheduler = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                scheduledInside.set(Thread.holdsLock(owner.get()));
                return super.schedule(alarm, delay, unit);
            }
        };
        final var executor = Executors.newSingleThreadExecutor();
        when(config.getExecutorService()).thenReturn(executor);
        when(config.getMailSendTimeout()).thenReturn(Duration.ofMinutes(1));
        final var operations = new MailSendOperations(config, scheduler);
        owner.set(operations);
        try {
            final var operation = operations.begin(value -> { }, failure -> { });
            final var drainedInside = operations.shutdown().thenApply(ignored -> Thread.holdsLock(operations));
            operation.executeSync(() -> null);
            assertThat(scheduledInside).isFalse();
            assertThat(drainedInside.get(3, SECONDS)).isFalse();
        } finally {
            scheduler.shutdownNow();
            executor.shutdownNow();
        }
    }

    @Test
    void stoppingDuringRetryPreservesTheNewFailureAndThePreviousReceipt() throws Exception {
        final var timers = Executors.newSingleThreadScheduledExecutor();
        final var refusal = new MailSubmissionException("try later", new MessagingException(), mock(MailSubmissionReceipt.class));
        final var reacquisition = new MailerException(MailFailureKind.CAPACITY, "claim interrupted", null);
        final var cleanup = new IllegalStateException("closing");
        try (var control = new MailSendControl(null, timers)) {
            control.requestCancellation();
            final var stopped = control.translateFailure(reacquisition);
            stopped.addSuppressed(cleanup);
            final var reported = SubmissionEvidence.retainRefusalOnStop(stopped, refusal, control);
            assertThat(reported).isInstanceOf(MailSendCancelledException.class).hasCauseReference(refusal);
            assertThat(reported.getSuppressed()).containsExactly(reacquisition, cleanup);
            assertThat(((MailSendCancelledException) reported).getSubmissionReceipt()).containsSame(refusal.getSubmissionReceipt().orElseThrow());
        } finally {
            timers.shutdownNow();
        }
    }

    @Test
    void handledResultsDetachTheCancellationActionAndTimersDoNotCaptureTheMailer() throws Exception {
        final MailSendExecutor executor = executor(1, AsyncQueueOverflowPolicy.REJECT);
        final MailSendOperations operations = operations(executor, null);
        try {
            final var field = MailSend.class.getDeclaredField("cancellationRequest");
            field.setAccessible(true);
            final var operation = operations.<Void>begin(value -> { }, failure -> { });
            final var batch = operation.handle();
            final var submitted = new MailSubmissionImpl(CompletableFuture.failedFuture(
                    new IllegalStateException("rejected")), operation.control()::requestCancellation, new MailSubmissionImpl.Snapshot());
            operation.schedule(() -> null);
            batch.getCompletion().get(3, SECONDS);
            for (var handle : List.of(batch, operation.handle(), submitted)) {
                assertThat(((AtomicReference<?>) field.get(handle)).get()).isNull();
            }
            assertThat(operations.timers().getThreadFactory().getClass().getDeclaredFields())
                    .noneMatch(member -> member.getType() == MailSendOperations.class);
        } finally {
            operations.shutdown().get(3, SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void aHandleReleasesTheCancellationActionWhileTheOperationIsStillStopping() throws Exception {
        final var pending = new CompletableFuture<Void>();
        final var requests = new AtomicReference<String>();
        final var send = new MailSend<>(pending, () -> requests.set("requested"));
        final var field = MailSend.class.getDeclaredField("cancellationRequest");
        field.setAccessible(true);
        final var action = (AtomicReference<?>) field.get(send);
        send.getCompletion().cancel(false);
        assertThat(action.get()).isNotNull();
        send.requestCancellation();
        assertThat(requests).hasValue("requested");
        assertThat(action.get()).isNull();
        assertThat(send.getCompletion()).isNotDone();
        pending.completeExceptionally(new MailSendCancelledException(null, null));
        assertThat(send.getCompletion()).isCompletedExceptionally();
    }

    @Test
    void queuedCancellationReclaimsCapacityBeforeInvokingItsObserver() throws Exception {
        final MailSendExecutor executor = executor(1, AsyncQueueOverflowPolicy.REJECT);
        final MailSendOperations operations = operations(executor, null);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        try {
            executor.execute(() -> { entered.countDown(); await(release); });
            assertThat(entered.await(2, SECONDS)).isTrue();
            final AtomicReference<Thread> observerThread = new AtomicReference<>();
            final AtomicBoolean ran = new AtomicBoolean();
            final MailSendOperation<Void> queued = operations.begin(unused -> { }, failure -> {
                assertThat(executor.getQueue()).isEmpty();
                observerThread.set(Thread.currentThread());
            });
            queued.schedule(() -> { ran.set(true); return null; });
            queued.handle().requestCancellation();
            assertThat(failure(queued)).isInstanceOf(MailSendCancelledException.class);
            assertThat(observerThread.get().getName()).startsWith("sjm-control-completion-");
            final MailSendOperation<Void> replacement = operations.begin(unused -> { }, cause -> { });
            replacement.schedule(() -> null);
            release.countDown();
            replacement.handle().getCompletion().get(2, SECONDS);
            assertThat(ran).isFalse();
        } finally {
            release.countDown();
            executor.shutdownNow();
            operations.shutdown().get(3, SECONDS);
        }
    }

    @Test
    void aWorkerTakingTheStoppedTaskDuringRemovalReturnsExactlyOnePlace() throws Exception {
        final MailSendExecutor executor = spy(executor(1, AsyncQueueOverflowPolicy.REJECT));
        final MailSendOperations operations = operations(executor, null);
        final CountDownLatch workerBusy = new CountDownLatch(1);
        final CountDownLatch takeQueued = new CountDownLatch(1);
        final CountDownLatch reporting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean entered = new AtomicBoolean();
        try {
            executor.execute(() -> { workerBusy.countDown(); await(takeQueued); });
            await(workerBusy);
            final var blocked = operations.begin(unused -> { }, failure -> { reporting.countDown(); await(release); });
            blocked.schedule(() -> null);
            blocked.handle().requestCancellation();
            await(reporting);
            final var cancelled = operations.begin(unused -> { }, failure -> { });
            cancelled.schedule(() -> entered.getAndSet(true));
            doAnswer(call -> {
                // Make the worker take the wrapper before remove() inspects the queue.
                takeQueued.countDown();
                final long until = System.nanoTime() + SECONDS.toNanos(2);
                while (executor.snapshot().getPendingCompletionCount() == 0 && System.nanoTime() < until) {
                    Thread.sleep(1);
                }
                return call.callRealMethod();
            }).when(executor).remove(org.mockito.ArgumentMatchers.any(MailSendOperation.Turn.class));
            cancelled.handle().requestCancellation();
            assertThat(entered).isFalse();
            assertThat(executor.snapshot().getPendingCompletionCount()).isOne();
            assertThat(executor.admission.availablePlaces()).isOne();
            assertThat(cancelled).extracting("work").isNull();
            release.countDown();
            assertThat(failure(cancelled)).isInstanceOf(MailSendCancelledException.class);
            assertThat(executor.admission.availablePlaces()).isEqualTo(2L);
        } finally {
            takeQueued.countDown();
            release.countDown();
            executor.shutdown();
            operations.shutdown().get(3, SECONDS);
        }
    }

    @Test
    void aWrappedMailerExecutorAlsoGetsItsPlaceBackWhenReportingStarts() throws Exception {
        final MailSendExecutor executor = executor(2, AsyncQueueOverflowPolicy.REJECT);
        final var borrowed = Executors.unconfigurableExecutorService(executor);
        final MailSendOperations operations = operations(borrowed, null);
        final var releaseWorker = new CountDownLatch(1);
        final var releaseObserver = new CountDownLatch(1);
        final var reporting = new CountDownLatch(1);
        try {
            executor.execute(() -> await(releaseWorker));
            final var blocking = operations.begin(unused -> { }, failure -> { reporting.countDown(); await(releaseObserver); });
            blocking.schedule(() -> null);
            blocking.handle().requestCancellation();
            await(reporting);
            final var pending = operations.begin(unused -> { }, failure -> { });
            pending.schedule(() -> { throw new AssertionError("Retired task ran"); });
            pending.handle().requestCancellation();
            releaseWorker.countDown();
            // The borrowed facade cannot remove these inert tasks. Force the worker to pass both.
            final var passed = new CountDownLatch(1);
            final long until = System.nanoTime() + SECONDS.toNanos(3);
            while (!executor.admission.hasCapacity() && System.nanoTime() < until) {
                Thread.sleep(1);
            }
            executor.execute(passed::countDown);
            await(passed);
            assertThat(executor.snapshot().getPendingCompletionCount()).isOne();
            releaseObserver.countDown();
            assertThat(failure(pending)).isInstanceOf(MailSendCancelledException.class);
            assertThat(executor.snapshot().getPendingCompletionCount()).isZero();
        } finally {
            releaseWorker.countDown();
            releaseObserver.countDown();
            operations.shutdown().get(3, SECONDS);
            executor.shutdownNow();
        }
    }

    @Test
    void slowTerminalObserverCannotBlockOtherDeadlineSignals() throws Exception {
        final MailSendExecutor executor = executor(2, AsyncQueueOverflowPolicy.REJECT);
        final MailSendOperations operations = operations(executor, Duration.ofMillis(250));
        final CountDownLatch releaseWorker = new CountDownLatch(1);
        final CountDownLatch releaseObserver = new CountDownLatch(1);
        final CountDownLatch observerEntered = new CountDownLatch(1);
        final CompletableFuture<Void> occupiedWorker = CompletableFuture.runAsync(() -> await(releaseWorker), executor);
        try {
            final MailSendOperation<Void> cancelled = operations.begin(unused -> { }, cause -> {
                observerEntered.countDown();
                await(releaseObserver);
            });
            cancelled.schedule(() -> null);
            cancelled.handle().requestCancellation();
            assertThat(observerEntered.await(2, SECONDS)).isTrue();
            final CountDownLatch deadlineSignalled = new CountDownLatch(1);
            final MailSendOperation<Void> expired = operations.begin(unused -> { }, cause -> { });
            expired.control().onStop(deadlineSignalled::countDown);
            expired.schedule(() -> null);
            assertThat(deadlineSignalled.await(2, SECONDS)).isTrue();
            assertThat(expired.handle().getCompletion()).isNotDone();
            assertThat(executor.snapshot().getPendingCompletionCount()).isOne();
            assertThat(cancelled.handle().getCompletion()).isNotDone();
            releaseObserver.countDown();
            assertThat(failure(expired)).isInstanceOf(MailSendTimeoutException.class);
            assertThat(failure(cancelled)).isInstanceOf(MailSendCancelledException.class);
        } finally {
            releaseObserver.countDown();
            releaseWorker.countDown();
            executor.shutdown();
            operations.shutdown().get(3, SECONDS);
            occupiedWorker.get(3, SECONDS);
        }
    }

    @Test
    void aDelayedDeadlineAlarmDoesNotTurnTheSendDeadlineIntoAQueueRejection() throws Exception {
        final MailSendExecutor executor = executor(0, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY);
        final MailSendOperations operations = operations(executor, Duration.ofMillis(100));
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch blocked = new CountDownLatch(2);
        try {
            operations.timers().execute(() -> { blocked.countDown(); await(release); });
            executor.execute(() -> { blocked.countDown(); await(release); });
            assertThat(blocked.await(2, SECONDS)).isTrue();
            final MailSendOperation<Void> operation = operations.begin(unused -> { }, failure -> { });
            operation.schedule(() -> { throw new AssertionError("Expired work ran"); });
            assertThat(failure(operation)).isInstanceOf(MailSendTimeoutException.class);
            assertThat(executor.snapshot().getRejectionCounts().values()).containsOnly(0L);
        } finally {
            release.countDown();
            executor.shutdown();
            operations.shutdown().get(3, SECONDS);
        }
    }

    @Test
    void admissionUsesTheRemainingDeadlineAndReportsOnTheSubmittingThread() throws Exception {
        final MailSendExecutor executor = executor(0, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY);
        final MailSendOperations operations = operations(executor, Duration.ofMillis(120));
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<Void> occupiedWorker = CompletableFuture.runAsync(() -> {
            entered.countDown();
            await(release);
        }, executor);
        try {
            assertThat(entered.await(2, SECONDS)).isTrue();
            final AtomicReference<Thread> notifiedOn = new AtomicReference<>();
            final MailSendOperation<Void> operation = operations.begin(unused -> { }, cause -> notifiedOn.set(Thread.currentThread()));
            operation.schedule(() -> { throw new AssertionError("Expired work must not execute"); });
            assertThat(failure(operation)).isInstanceOf(MailSendTimeoutException.class);
            assertThat(notifiedOn).hasValue(Thread.currentThread());
            assertThat(executor.getQueue()).isEmpty();
        } finally {
            release.countDown();
            executor.shutdown();
            operations.shutdown().get(3, SECONDS);
            occupiedWorker.get(3, SECONDS);
        }
    }

    @Test
    void callerExecutorWrapperNeverRunsAfterCancellationEvenWhenItCannotBeRemoved() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final MailSendOperations operations = operations(executor, null);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            executor.execute(() -> await(release));
            final AtomicBoolean ran = new AtomicBoolean();
            final MailSendOperation<Void> queued = operations.begin(unused -> { }, cause -> { });
            queued.schedule(() -> { ran.set(true); return null; });
            queued.handle().requestCancellation();
            assertThat(failure(queued)).isInstanceOf(MailSendCancelledException.class);
            operations.shutdown().get(2, SECONDS);
            assertThat(executor.isShutdown()).isFalse();
            release.countDown();
            executor.submit(() -> { }).get(2, SECONDS);
            assertThat(ran).isFalse();
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void inlineObserverTimeIsNotPartOfTheSendDeadlineAndShutdownWaitsForIt() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final MailSendOperations operations = operations(executor, Duration.ofSeconds(2));
        final CountDownLatch observerEntered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try {
            final MailSendOperation<Void> operation = operations.begin(unused -> {
                assertThat(operations.isCurrentOperation()).isTrue();
                observerEntered.countDown();
                await(release);
            }, cause -> { throw new AssertionError(cause); });
            operation.schedule(() -> null);
            assertThat(observerEntered.await(5, SECONDS)).isTrue();
            final CompletableFuture<Void> closing = operations.shutdown();
            // Outlast the full send budget; entering the callback need not win a sub-second scheduling race.
            assertThatThrownBy(() -> closing.get(2500, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            assertThat(operation.control().isStopRequested()).isFalse();
            release.countDown();
            operation.handle().getCompletion().get(2, SECONDS);
            closing.get(2, SECONDS);
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private static Throwable failure(final MailSendOperation<?> operation) throws Exception {
        return operation.handle().getCompletion().handle((value, cause) -> cause).get(3, SECONDS);
    }

    private static MailSendExecutor executor(final int capacity, final AsyncQueueOverflowPolicy policy) {
        return new MailSendExecutor(1, 100, new AsyncQueueConfig(capacity, policy, Duration.ofMillis(5000)));
    }

    private MailSendOperations operations(final ExecutorService executor, final Duration timeout) {
        when(config.getExecutorService()).thenReturn(executor);
        when(config.getMailSendTimeout()).thenReturn(timeout);
        return new MailSendOperations(config);
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
