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
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitMonitor;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

/** A stranded turn reports independently. A direct startup failure reports on the submitting thread. */
@Timeout(25)
class MailSendStartupHandoffTest {
    private enum Startup { STRANDED, DECLINED, THREW }
    private enum Stop { NONE, CANCEL, DEADLINE }

    private final CountDownLatch factoryEntered = new CountDownLatch(1);
    private final CountDownLatch returnFactory = new CountDownLatch(1);
    private final CountDownLatch observerEntered = new CountDownLatch(1);
    private final CountDownLatch returnObserver = new CountDownLatch(1);
    private final RejectedExecutionException factoryFailure = new RejectedExecutionException("application thread factory failed");
    private final AtomicInteger reports = new AtomicInteger();
    private Thread submitter;
    private Thread reporter;
    private Throwable reported;
    private boolean observerInScope;
    private boolean observerOnWorker;

    @Test
    void strandedReportFinishesBeforeExecutorRetirement() throws Exception {
        failStartup(Startup.STRANDED, Stop.NONE);
    }

    @Test
    void cancelledStrandedReportFinishesBeforeExecutorRetirement() throws Exception {
        failStartup(Startup.STRANDED, Stop.CANCEL);
    }

    @Test
    void timedOutStrandedReportFinishesBeforeExecutorRetirement() throws Exception {
        failStartup(Startup.STRANDED, Stop.DEADLINE);
    }

    @Test
    void directDeclineReturnsPlaceBeforeReporting() throws Exception {
        failStartup(Startup.DECLINED, Stop.NONE);
    }

    @Test
    void cancelledDirectDeclineReturnsPlaceBeforeReporting() throws Exception {
        failStartup(Startup.DECLINED, Stop.CANCEL);
    }

    @Test
    void timedOutDirectDeclineReturnsPlaceBeforeReporting() throws Exception {
        failStartup(Startup.DECLINED, Stop.DEADLINE);
    }

    @Test
    void factoryExceptionSurvivesStartupFailure() throws Exception {
        failStartup(Startup.THREW, Stop.NONE);
    }

    @Test
    void factoryExceptionSurvivesCancellation() throws Exception {
        failStartup(Startup.THREW, Stop.CANCEL);
    }

    @Test
    void factoryExceptionSurvivesDeadline() throws Exception {
        failStartup(Startup.THREW, Stop.DEADLINE);
    }

    private void failStartup(final Startup startup, final Stop stop) throws Exception {
        final int queue = startup == Startup.STRANDED ? 1 : 0;
        final var executor = executor(queue);
        final var owner = borrower(executor, stop);
        final var caller = Executors.newSingleThreadExecutor();
        final var bodies = new AtomicInteger();
        final var operation = observeFailure(owner, executor);
        final var send = operation.handle();
        final var stopped = new CountDownLatch(1);
        final var budget = operation.control().pauseDeadline();
        operation.control().onStop(stopped::countDown);
        executor.setThreadFactory(task -> {
            factoryEntered.countDown();
            await(returnFactory, "let the factory decline worker creation");
            if (startup == Startup.THREW) {
                throw factoryFailure;
            }
            return null;
        });
        try {
            final var scheduling = caller.submit(() -> {
                submitter = Thread.currentThread();
                operation.schedule(bodies::incrementAndGet);
            });
            await(factoryEntered, "worker requested after admission");
            budget.close();
            if (stop == Stop.CANCEL) {
                send.requestCancellation();
            }
            if (stop != Stop.NONE) {
                await(stopped, "stop published before factory response");
            }
            final var drained = owner.shutdown();
            assertThat(drained).isNotDone();
            assertThat(scheduling).isNotDone();
            assertThat(send.getCompletion()).isNotDone();
            assertThat(reports).hasValue(0);
            assertPlaces(executor, queue);

            if (startup == Startup.STRANDED) {
                finishWhileCharged(executor, send, scheduling, drained);
            } else {
                reclaimDuringObserver(executor, owner, send, scheduling, drained);
            }
            await(scheduling, "initial submission returned");
            await(drained, "borrower shutdown");
            assertThat(awaitFailure(send)).isSameAs(reported);
            assertStartupFailure(startup, stop);
            assertThat(bodies).hasValue(0);
            assertThat(reports).hasValue(1);
            assertThat(executor.isShutdown()).isFalse();
            assertThat(executor.getQueue()).isEmpty();
            assertPlaces(executor, 1 + queue);
        } finally {
            returnFactory.countDown();
            returnObserver.countDown();
            caller.shutdown();
            executor.shutdown();
            await(owner.shutdown(), "startup operation drained");
            awaitTermination(caller);
            awaitTermination(executor);
        }
    }

    private void finishWhileCharged(final MailSendExecutor executor, final MailSend<?> send,
            final Future<?> scheduling, final CompletableFuture<Void> drained) throws Exception {
        // Hold only the physical return. The independent reporter and borrower can both finish.
        synchronized (executor.admission) {
            returnFactory.countDown();
            awaitObserver(send, drained);
            assertThat(reporter).isNotSameAs(submitter);
            awaitMonitor(submitter, executor.admission, MailSendAdmission.class, "leftExecutor");
            assertPlaces(executor, 1);
            returnObserver.countDown();
            assertThat(awaitFailure(send)).isSameAs(reported);
            await(drained, "borrower finished before the executor returned");
            assertThat(scheduling).isNotDone();
            assertPlaces(executor, 1);
        }
    }

    private void reclaimDuringObserver(final MailSendExecutor executor, final MailSendOperations owner,
            final MailSend<?> send, final Future<?> scheduling, final CompletableFuture<Void> drained) throws Exception {
        returnFactory.countDown();
        awaitObserver(send, drained);
        assertThat(reporter).isSameAs(submitter);
        assertThat(scheduling).isNotDone();
        try (var place = executor.admission.reserve(0, 0, owner.timers(), () -> true)) {
            assertThat(place).isNotNull();
            assertThat(place.isHeld()).isTrue();
            assertPlaces(executor, 0);
        }
        assertPlaces(executor, 1);
        returnObserver.countDown();
    }

    private void assertStartupFailure(final Startup startup, final Stop stop) {
        if (startup == Startup.THREW) {
            assertThat(reported).isSameAs(factoryFailure);
            return;
        }
        if (stop != Stop.NONE) {
            assertThat(reported).isInstanceOf(stop == Stop.CANCEL ? MailSendCancelledException.class : MailSendTimeoutException.class);
        }
        assertThat(stop == Stop.NONE ? reported : reported.getCause()).isInstanceOfSatisfying(MailerException.class,
                failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
    }

    @Test
    @SuppressWarnings({"unchecked", "try"})
    void stoppedRetryAfterPickupKeepsTheWorkerPlaceAndPriorReceipt() throws Exception {
        final var executor = executor(0);
        final var owner = borrower(executor, Stop.NONE);
        final var operation = observeFailure(owner, executor);
        final var send = operation.handle();
        final var pickedUp = new CountDownLatch(1);
        final var checkStop = new CountDownLatch(1);
        final var receipt = mock(MailSubmissionReceipt.class);
        final var refusal = new MailSubmissionException("451", new MessagingException(), receipt);
        final MailSendOperation.RetryingWork<Integer> work = mock(MailSendOperation.RetryingWork.class);
        when(work.execute()).thenReturn(MailSendOperation.RetryResult.retry(Duration.ZERO));
        when(work.lastFailure()).thenReturn(refusal);
        final var telemetry = mock(MailSendAttempt.class);
        final var attachments = new AtomicInteger();
        when(telemetry.observesTelemetry()).thenReturn(true);
        when(telemetry.attachTelemetry()).thenAnswer(call -> {
            if (attachments.incrementAndGet() == 2) {
                pickedUp.countDown();
                await(checkStop, "let the retry worker check cancellation");
            }
            return null;
        });
        operation.observeWith(telemetry);
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            await(pickedUp, "second worker turn entered");
            // Pickup has already returned the only waiting permit. The worker still owns its place.
            try (var ignored = owner.reserveRetry(operation, Duration.ofDays(1))) {
                send.requestCancellation();
                assertThat(reports).hasValue(0);
                assertThat(send.getCompletion()).isNotDone();
                assertPlaces(executor, 0);
            }
            final var drained = owner.shutdown();
            checkStop.countDown();
            awaitObserver(send, drained);
            assertThat(observerOnWorker).isTrue();
            assertPlaces(executor, 0);
            assertThat(reported).isInstanceOfSatisfying(MailSendCancelledException.class, stopped -> {
                assertThat(stopped.getCause()).isSameAs(refusal);
                assertThat(stopped.getSubmissionReceipt()).containsSame(receipt);
            });
            returnObserver.countDown();
            assertThat(awaitFailure(send)).isSameAs(reported);
            await(drained, "stopped retry drained");
            awaitState(executor.admission::hasCapacity, "worker returned its place");
            assertPlaces(executor, 1);
            assertThat(reports).hasValue(1);
            verify(work).execute();
            verify(work).close();
        } finally {
            checkStop.countDown();
            returnObserver.countDown();
            executor.shutdown();
            await(owner.shutdown(), "retry operation drained");
            awaitTermination(executor);
        }
    }

    private MailSendOperation<Integer> observeFailure(final MailSendOperations owner, final MailSendExecutor executor) {
        return owner.beginAsync(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported = failure;
            reporter = Thread.currentThread();
            observerInScope = owner.isCurrentOperation();
            observerOnWorker = MailSendExecutor.isCurrentWorker(executor);
            observerEntered.countDown();
            await(returnObserver, "release the failure observer");
        });
    }

    private void awaitObserver(final MailSend<?> send, final CompletableFuture<Void> drained) {
        await(observerEntered, "failure observer entered");
        assertThat(observerInScope).isTrue();
        assertThat(send.getCompletion()).isNotDone();
        assertThat(drained).isNotDone();
    }

    private static Throwable awaitFailure(final MailSend<?> send) throws Exception {
        return await(send.getCompletion().handle((value, failure) -> failure), "startup outcome published");
    }

    private static void assertPlaces(final MailSendExecutor executor, final int available) {
        assertThat(executor.admission.availablePlaces()).isEqualTo(available);
        assertThat(executor.admission.pendingCompletionCount()).isZero();
    }

    private static MailSendExecutor executor(final int queue) {
        return new MailSendExecutor(1, 0, new AsyncQueueConfig(queue, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    }

    private static MailSendOperations borrower(final MailSendExecutor executor, final Stop stop) {
        final var config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(executor);
        when(config.isExecutorServiceIsUserProvided()).thenReturn(true);
        when(config.getMailSendTimeout()).thenReturn(stop == Stop.DEADLINE ? Duration.ofSeconds(1) : null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        return new MailSendOperations(config);
    }
}
