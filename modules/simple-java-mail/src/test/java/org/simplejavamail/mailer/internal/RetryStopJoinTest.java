package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold the completion worker until the withdrawn ticket and a late alarm have both been seen. */
@Timeout(25)
class RetryStopJoinTest {
    private static final Duration DELAY = Duration.ofHours(1);

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetryStopJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid stop mode");
        require(String.join(" ", scenario.inputs).matches("park cancel (fail-alarm|retire) late drain report close"),
                scenario.id + " unsupported alarm schedule");
        scenario.checkConfiguration(Map.of("permits", 1), Map.of("Guard", "All", "StopOverridesAcceptance", false,
                "ReleaseBeforeReporting", false, "Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var timer = new ControlledTimer();
        final var alarmFailure = new IllegalStateException("timer already stopped");
        if (scenario.inputs.contains("fail-alarm")) {
            when(timer.alarm.cancel(false)).thenThrow(alarmFailure);
        }
        final var workers = Executors.newSingleThreadExecutor();
        final var config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(workers);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        final var owner = new MailSendOperations(config, timer);
        final var release = new CountDownLatch(1);
        final var observing = new CountDownLatch(1);
        final var finishObserver = new CountDownLatch(1);
        try {
            final var snapshot = new MailSubmissionImpl.Snapshot();
            final var attempt = new MailSendObserverNotifier(outcome -> {
                observing.countDown();
                await(finishObserver, "return from result observer");
            }, false).beginSubmission(mock(Email.class), snapshot);
            final var operation = owner.beginEmail(attempt);
            final var send = new MailSubmissionImpl(operation.completion(), operation.control()::requestCancellation, snapshot);
            final var receipt = mock(MailSubmissionReceipt.class);
            when(receipt.getStatus()).thenReturn(MailSubmissionStatus.REJECTED);
            when(receipt.getSmtpResponse()).thenReturn(Optional.of(new SmtpServerResponse(451, "temporary")));
            final var refusal = new MailSubmissionException("refused", new MessagingException(), receipt);
            final var work = parkedWork(attempt, refusal);
            operation.schedule(() -> operation.executeRetrying(work));
            await(workers.submit(() -> { }), "retry timer installed");
            owner.completeUnstarted(null, () -> await(release, "release reporter"));
            send.requestCancellation();
            verify(timer.alarm).cancel(false);
            replay.observe("waiting", permit(owner, operation));
            timer.signal.run();
            final var caughtUp = new CountDownLatch(1);
            owner.completeUnstarted(null, caughtUp::countDown);
            final var draining = owner.<Void>begin(unused -> { }, error -> { });
            final var drained = owner.shutdown();
            assertThat(drained).isNotDone();
            release.countDown();
            await(observing, "reporter picked up cancellation");
            assertThat(send.getCompletion()).isNotDone();
            final String duringObserver = permit(owner, draining);
            finishObserver.countDown();
            await(caughtUp, "all queued reports processed");

            final var outcome = send.getOutcome().getNow(null);
            final var failure = send.getCompletion().handle((value, error) -> error).getNow(null);
            final boolean cancelled = outcome != null && failure instanceof MailSendCancelledException
                    && outcome.getSubmissionReceipt().orElse(null) == receipt;
            replay.observe("result", cancelled ? "cancelled-451" : "missing");
            assertThat(failure).hasCause(refusal);
            if (scenario.inputs.contains("fail-alarm")) {
                assertThat(failure.getSuppressed()).containsExactly(alarmFailure);
            }
            assertThat(outcome.getFailure()).containsSame(failure);
            verify(work).execute();
            verify(work).close();
            // A second already-admitted operation can still use the permit while closing.
            replay.observe("restored", permit(owner, draining));
            draining.executeSync(() -> null);
            await(drained, "shutdown after reporting");
            assertThat(duringObserver).as("waiting capacity during the result observer").isEqualTo("free");
            verify(timer.alarm).cancel(false);
            replay.finish();
        } finally {
            release.countDown();
            finishObserver.countDown();
            owner.shutdown();
            timer.shutdownNow();
            workers.shutdownNow();
        }
        scenario.report();
    }

    @SuppressWarnings("unchecked")
    private static MailSendOperation.RetryingWork<MailSubmissionReceipt> parkedWork(
            final MailSendAttempt attempt, final MailSubmissionException refusal) {
        final MailSendOperation.RetryingWork<MailSubmissionReceipt> work = mock(MailSendOperation.RetryingWork.class);
        when(work.execute()).thenAnswer(call -> {
            attempt.submissionInvoked(false);
            attempt.submissionEvidence().refused(refusal);
            return MailSendOperation.RetryResult.retry(DELAY);
        });
        when(work.lastFailure()).thenReturn(refusal);
        return work;
    }

    @SuppressWarnings("try")
    private static String permit(final MailSendOperations owner, final MailSendOperation<?> operation) {
        try (var ignored = owner.reserveRetry(operation, DELAY)) {
            return "free";
        } catch (MailerException full) {
            assertThat(full).hasMessageContaining("waiting capacity");
            return "held";
        }
    }

    private static final class ControlledTimer extends ScheduledThreadPoolExecutor {
        private final ScheduledFuture<?> alarm = mock(ScheduledFuture.class);
        private Runnable signal;

        private ControlledTimer() { super(1); }

        @Override
        public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
            signal = action;
            return alarm;
        }
    }
}
