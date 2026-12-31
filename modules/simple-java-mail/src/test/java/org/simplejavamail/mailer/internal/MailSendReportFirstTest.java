package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

/** A failed retry holds its place until both reporter pickup and physical executor retirement. */
@Timeout(25)
class MailSendReportFirstTest {
    private enum Order { EXECUTOR_FIRST, REPORTER_FIRST, COMPLETION_FIRST }

    private final CountDownLatch allowPickup = new CountDownLatch(1);
    private final CountDownLatch observerEntered = new CountDownLatch(1);
    private final CountDownLatch returnObserver = new CountDownLatch(1);
    private final CountDownLatch allowRetirement = new CountDownLatch(1);
    private final CountDownLatch retired = new CountDownLatch(1);
    private final AtomicInteger reports = new AtomicInteger();
    private final AtomicReference<Throwable> reported = new AtomicReference<>();
    private final MailSendExecutor executor = new MailSendExecutor(1, 0,
            new AsyncQueueConfig(0, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    private final IllegalStateException startup = new IllegalStateException("retry worker could not start");

    @Test
    void executorRetiresBeforeReportPickup() throws Exception {
        failRetry(Order.EXECUTOR_FIRST);
    }

    @Test
    void reportPickupPrecedesExecutorRetirement() throws Exception {
        failRetry(Order.REPORTER_FIRST);
    }

    @Test
    void completionPrecedesExecutorRetirement() throws Exception {
        failRetry(Order.COMPLETION_FIRST);
    }

    @SuppressWarnings("unchecked")
    private void failRetry(final Order order) throws Exception {
        final var owner = controlHandoff(order);
        final var receipt = mock(MailSubmissionReceipt.class);
        when(receipt.getStatus()).thenReturn(MailSubmissionStatus.REJECTED);
        when(receipt.getSmtpResponse()).thenReturn(Optional.of(new SmtpServerResponse(451, "temporary")));
        final var refusal = new MailSubmissionException("refused", new MessagingException(), receipt);
        final MailSendOperation.RetryingWork<MailSubmissionReceipt> work = mock(MailSendOperation.RetryingWork.class);
        when(work.execute()).thenReturn(MailSendOperation.RetryResult.retry(Duration.ZERO));
        when(work.lastFailure()).thenReturn(refusal);
        final var operation = owner.<MailSubmissionReceipt>begin(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
            observerEntered.countDown();
            await(returnObserver, "allow the failure observer to return");
        });
        final var completion = operation.handle().getCompletion();
        final var outcome = completion.handle((value, failure) -> failure);
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            if (order == Order.EXECUTOR_FIRST) {
                await(retired, "failed retry left the executor");
                assertThat(reports).hasValue(0);
                assertPlaceHeld(owner, 1);
                allowPickup.countDown();
            }
            await(observerEntered, "reporter picked up the original refusal");
            assertThat(reported.get()).isSameAs(refusal);
            assertThat(completion).isNotDone();
            if (order != Order.EXECUTOR_FIRST) {
                assertPlaceHeld(owner, 0);
                if (order == Order.COMPLETION_FIRST) {
                    returnObserver.countDown();
                    assertThat(await(outcome, "observer finished before executor retirement")).isSameAs(refusal);
                    assertPlaceHeld(owner, 0);
                }
                allowRetirement.countDown();
                await(retired, "executor acknowledged the failed retry");
            }

            try (var place = executor.admission.reserve(0, 0, owner.timers(), () -> true)) {
                assertThat(place).isNotNull();
                assertThat(place.isHeld()).isTrue();
                assertPlaceHeld(owner, 0);
                if (order != Order.COMPLETION_FIRST) {
                    assertThat(completion).isNotDone();
                }
                returnObserver.countDown();
                assertThat(await(outcome, "failed retry completed")).isSameAs(refusal);
                assertPlaceHeld(owner, 0);
            }
            assertThat(executor.admission.availablePlaces()).isEqualTo(1);
            assertThat(refusal.getSubmissionReceipt()).containsSame(receipt);
            assertThat(refusal.getSuppressed()).singleElement().satisfies(cause ->
                    assertThat(cause.getSuppressed()).containsExactly(startup));
            assertThat(reports).hasValue(1);
            verify(work).execute();
            verify(work).close();
        } finally {
            allowPickup.countDown();
            allowRetirement.countDown();
            returnObserver.countDown();
            executor.shutdown();
            await(owner.shutdown(), "failed retry drained");
            awaitTermination(executor);
        }
    }

    private MailSendOperations controlHandoff(final Order order) {
        final var config = mock(OperationalConfig.class);
        final var facade = mock(ExecutorService.class);
        when(config.getExecutorService()).thenReturn(facade);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        // Run the first submission inline. Only the retry needs a physical worker.
        executor.setThreadFactory(task -> { throw startup; });
        doAnswer(call -> {
            final MailSendOperation.Turn turn = call.getArgument(0);
            if (turn.isResuming()) {
                try {
                    executor.execute(turn);
                } finally {
                    retired.countDown();
                }
            } else {
                turn.run();
            }
            return null;
        }).when(facade).execute(any(Runnable.class));
        final var owner = spy(new MailSendOperations(config));
        if (order == Order.EXECUTOR_FIRST) {
            owner.completeUnstarted(null, () -> await(allowPickup, "release the completion worker"));
        } else {
            doAnswer(call -> {
                call.callRealMethod();
                // The actual report is queued. Hold finishTurn just before it returns the place.
                await(allowRetirement, "allow failed executor turn to retire");
                return null;
            }).when(owner).completeUnstarted(any(MailSendOperation.Turn.class), any(Runnable.class));
        }
        return owner;
    }

    private void assertPlaceHeld(final MailSendOperations owner, final int pendingReports) throws InterruptedException {
        assertThat(executor.admission.pendingCompletionCount()).isEqualTo(pendingReports);
        assertThat(executor.admission.availablePlaces()).isZero();
        assertThat(executor.admission.reserve(0, 0, owner.timers(), () -> true)).isNull();
    }
}
