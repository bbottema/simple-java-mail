package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

/** The initial executor call may stop, run inline, or throw after a later turn has already finished. */
@Timeout(25)
class MailSendInitialHandoffTest {
    @Test
    void cancellationDuringInitialHandoffWaitsForExecutorAcknowledgement() throws Exception {
        stopDuringInitialHandoff(false);
    }

    @Test
    void deadlineDuringInitialHandoffWaitsForExecutorAcknowledgement() throws Exception {
        stopDuringInitialHandoff(true);
    }

    private void stopDuringInitialHandoff(final boolean deadline) throws Exception {
        final var executor = executor(0);
        final var config = configuration(executor);
        when(config.getMailSendTimeout()).thenReturn(deadline ? Duration.ofSeconds(1) : null);
        final var operations = new MailSendOperations(config);
        final var caller = Executors.newSingleThreadExecutor();
        final var factoryEntered = new CountDownLatch(1);
        final var returnFactory = new CountDownLatch(1);
        final var stopped = new CountDownLatch(1);
        final var bodies = new AtomicInteger();
        final var reports = new AtomicInteger();
        final var reported = new AtomicReference<Throwable>();
        final var factory = executor.getThreadFactory();
        executor.setThreadFactory(task -> {
            factoryEntered.countDown();
            await(returnFactory, "allow initial worker creation");
            return factory.newThread(task);
        });
        final var operation = operations.<Object>begin(value -> reports.incrementAndGet(), failure -> {
            reported.set(failure);
            reports.incrementAndGet();
        });
        final var budget = operation.control().pauseDeadline();
        operation.control().onStop(stopped::countDown);
        try {
            final var submitting = caller.submit(() -> operation.schedule(bodies::incrementAndGet));
            await(factoryEntered, "initial submission entered the worker factory");
            budget.close();
            if (!deadline) {
                operation.handle().requestCancellation();
            }
            await(stopped, "stop published while the executor call remains blocked");
            drainReports(operations);
            assertThat(operation.control().isStopRequested()).isTrue();
            assertThat(submitting).isNotDone();
            assertThat(operation.handle().getCompletion()).isNotDone();
            assertThat(reports).hasValue(0);
            assertThat(bodies).hasValue(0);
            assertThat(executor.admission.availablePlaces()).isZero();
            assertThat(executor.admission.pendingCompletionCount()).isZero();

            returnFactory.countDown();
            await(submitting, "initial executor call returned");
            final Throwable failure = failure(operation);
            assertThat(failure).isInstanceOf(deadline ? MailSendTimeoutException.class : MailSendCancelledException.class);
            assertThat(reported.get()).isSameAs(failure);
            assertThat(reports).hasValue(1);
            assertThat(bodies).hasValue(0);
            awaitState(() -> executor.admission.availablePlaces() == 1, "initial place returned");
            assertThat(executor.admission.pendingCompletionCount()).isZero();
        } finally {
            returnFactory.countDown();
            caller.shutdown();
            executor.shutdown();
            await(operations.shutdown(), "initial operation drained");
            awaitTermination(caller);
            awaitTermination(executor);
        }
    }

    @Test
    void queuedCancellationReportsBeforeTheBusyWorkerReturns() throws Exception {
        final var executor = executor(1);
        final var operations = new MailSendOperations(configuration(executor));
        final var workerEntered = new CountDownLatch(1);
        final var returnWorker = new CountDownLatch(1);
        final var bodies = new AtomicInteger();
        final var reports = new AtomicInteger();
        try {
            executor.execute(() -> {
                workerEntered.countDown();
                await(returnWorker, "keep the worker occupied after queued cancellation");
            });
            await(workerEntered, "worker is occupied");
            final var operation = operations.<Object>begin(value -> reports.incrementAndGet(), failure -> reports.incrementAndGet());
            operation.schedule(bodies::incrementAndGet);
            assertThat(executor.getQueue()).hasSize(1);
            assertThat(executor.admission.availablePlaces()).isZero();
            operation.handle().requestCancellation();
            assertThat(failure(operation)).isInstanceOf(MailSendCancelledException.class);
            assertThat(returnWorker.getCount()).isEqualTo(1);
            assertThat(executor.getQueue()).isEmpty();
            assertThat(executor.admission.availablePlaces()).isEqualTo(1);
            assertThat(executor.admission.pendingCompletionCount()).isZero();
            assertThat(reports).hasValue(1);
            assertThat(bodies).hasValue(0);
        } finally {
            returnWorker.countDown();
            executor.shutdown();
            await(operations.shutdown(), "queued operation drained");
            awaitTermination(executor);
        }
    }

    @Test
    void inlineSuccessSurvivesInitialExecutorReturn() throws Exception {
        inlineInitialOutcome(false, false);
    }

    @Test
    void inlineSuccessSurvivesInitialExecutorThrow() throws Exception {
        inlineInitialOutcome(false, true);
    }

    @Test
    void inlineStoppedPickupSurvivesInitialExecutorReturn() throws Exception {
        inlineInitialOutcome(true, false);
    }

    @Test
    void inlineStoppedPickupSurvivesInitialExecutorThrow() throws Exception {
        inlineInitialOutcome(true, true);
    }

    private void inlineInitialOutcome(final boolean stopped, final boolean lateThrow) throws Exception {
        final var executor = mock(ExecutorService.class);
        final var operations = new MailSendOperations(configuration(executor));
        final var expected = new Object();
        final var reports = new AtomicInteger();
        final var bodies = new AtomicInteger();
        final var reported = new AtomicReference<Object>();
        final var operation = operations.<Object>begin(value -> {
            reported.set(value);
            reports.incrementAndGet();
        }, failure -> {
            reported.set(failure);
            reports.incrementAndGet();
        });
        doAnswer(call -> {
            if (stopped) {
                operation.handle().requestCancellation();
                drainReports(operations);
                assertThat(operation.handle().getCompletion()).isNotDone();
                assertThat(reports).hasValue(0);
            }
            assertThat(bodies).hasValue(0);
            call.<Runnable>getArgument(0).run();
            assertThat(operation.handle().getCompletion()).isDone();
            if (lateThrow) {
                throw new RejectedExecutionException("executor threw after inline pickup");
            }
            return null;
        }).when(executor).execute(any(Runnable.class));
        try {
            operation.schedule(() -> {
                bodies.incrementAndGet();
                return expected;
            });
            if (stopped) {
                final Throwable failure = failure(operation);
                assertThat(failure).isInstanceOf(MailSendCancelledException.class);
                assertThat(reported.get()).isSameAs(failure);
                assertThat(bodies).hasValue(0);
            } else {
                assertThat(await(operation.handle().getCompletion(), "inline result")).isSameAs(expected);
                assertThat(reported.get()).isSameAs(expected);
                assertThat(bodies).hasValue(1);
            }
            assertThat(reports).hasValue(1);
        } finally {
            await(operations.shutdown(), "inline operation drained");
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void completedRetrySurvivesTheInitialExecutorThrow() throws Exception {
        final var executor = mock(ExecutorService.class);
        final var operations = new MailSendOperations(configuration(executor));
        final var expected = new Object();
        final var calls = new AtomicInteger();
        final var reports = new AtomicInteger();
        final var operation = operations.<Object>begin(value -> reports.incrementAndGet(), failure -> reports.incrementAndGet());
        final MailSendOperation.RetryingWork<Object> work = mock(MailSendOperation.RetryingWork.class);
        when(work.execute()).thenReturn(MailSendOperation.RetryResult.retry(Duration.ZERO), MailSendOperation.RetryResult.completed(expected));
        doAnswer(call -> {
            final int turn = calls.incrementAndGet();
            call.<Runnable>getArgument(0).run();
            if (turn == 1) {
                assertThat(await(operation.handle().getCompletion(), "successor completed before initial executor returns")).isSameAs(expected);
                throw new RejectedExecutionException("initial executor threw after its successor finished");
            }
            return null;
        }).when(executor).execute(any(Runnable.class));
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            assertThat(await(operation.handle().getCompletion(), "successor result remains authoritative")).isSameAs(expected);
            assertThat(calls).hasValue(2);
            assertThat(reports).hasValue(1);
            verify(work, times(2)).execute();
            verify(work).close();
        } finally {
            await(operations.shutdown(), "retry operation drained");
        }
    }

    @Test
    void initialRejectionBeforePickupIsReportedOnce() throws Exception {
        final var executor = mock(ExecutorService.class);
        final var operations = new MailSendOperations(configuration(executor));
        final var rejection = new RejectedExecutionException("executor declined the first turn");
        final var bodies = new AtomicInteger();
        final var reports = new AtomicInteger();
        final var reported = new AtomicReference<Throwable>();
        doAnswer(call -> { throw rejection; }).when(executor).execute(any(Runnable.class));
        final var operation = operations.<Object>begin(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
        });
        try {
            operation.schedule(bodies::incrementAndGet);
            final Throwable failure = failure(operation);
            assertThat(failure).isInstanceOf(MailSendRejectedException.class);
            assertThat(failure.getCause()).isSameAs(rejection);
            assertThat(((MailSendRejectedException) failure).getReason()).isEqualTo(AsyncQueueRejectionReason.EXECUTOR_REJECTED);
            assertThat(reported.get()).isSameAs(failure);
            assertThat(bodies).hasValue(0);
            assertThat(reports).hasValue(1);
        } finally {
            await(operations.shutdown(), "rejected operation drained");
        }
    }

    private static MailSendExecutor executor(final int queueCapacity) {
        return new MailSendExecutor(1, 0, new AsyncQueueConfig(queueCapacity, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    }

    private static OperationalConfig configuration(final ExecutorService executor) {
        final var config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(executor);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        return config;
    }

    private static Throwable failure(final MailSendOperation<?> operation) throws Exception {
        return await(operation.handle().getCompletion().handle((value, failure) -> failure), "operation failure");
    }

    // A premature asynchronous report must have run before we check for its absence.
    private static void drainReports(final MailSendOperations operations) {
        final var caughtUp = new CountDownLatch(1);
        operations.completeUnstarted(null, caughtUp::countDown);
        await(caughtUp, "all reports submitted during stop processed");
    }
}
