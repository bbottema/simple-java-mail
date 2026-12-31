package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import lombok.SneakyThrows;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CheckedProviderTelemetryTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theProviderChildKeepsTheSameJakartaMailFactsAsTheOutcome(final boolean partial) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var message = mail.emailBuilder().startingBlank().fixingMessageId("<attempt@example.org>")
                .from("sender@example.org").to("reader@example.org").to("other@example.org").withPlainText("invoice").buildEmail();
        final var state = new RetryProviderTransport.State();
        final var refusal = new SendFailedException("checked failure", null,
                partial ? new Address[]{new InternetAddress("reader@example.org")} : null,
                new Address[]{new InternetAddress("other@example.org")}, null);
        state.laterInvocationAction = () -> escape(refusal);
        final var expected = partial ? MailSubmissionStatus.PARTIALLY_ACCEPTED : MailSubmissionStatus.REJECTED;
        final var captured = mock(MailSendTelemetryBridge.CapturedContext.class);
        final var telemetry = mock(MailSendTelemetryBridge.Attempt.class);
        final var first = mock(MailSendTelemetryBridge.Submission.class);
        final var second = mock(MailSendTelemetryBridge.Submission.class);
        when(captured.beginSend(any(), any())).thenReturn(telemetry);
        when(telemetry.beginSubmission(false)).thenReturn(first, second);
        when(first.makeCurrent()).thenReturn(() -> { });
        when(second.makeCurrent()).thenReturn(() -> { });
        final var results = new ArrayList<MailSendOutcome>();
        final var attempt = MailSendObserverNotifier.builder()
                .handlers(MailSendHandlers.builder().withResultObserver(results::add).build())
                .telemetry(() -> captured).build().beginAttempt(message);
        try (var sender = mail.mailerBuilder(RetryProviderTransport.session(state)).withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                     .withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1)).build()).buildMailer();
             var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
            final var owner = (MailerImpl) sender;
            final Throwable failure = catchThrowable(() -> {
                try (var ready = ReadyMailSend.prepare(owner, owner, null, List.of(owner), message, attempt, control)) {
                    ready.acquireConnection(null, control, owner.connectionObserver());
                    try (var work = ready.retryingSubmission(owner.replayBudget())) {
                        work.completeOnCurrentThread();
                    }
                }
            });
            assertThat(failure).isInstanceOf(MailSubmissionException.class).hasCause(refusal);
            attempt.completeWithFailure(failure);
            assertThat(state.invocations).hasValue(2);
            assertThat(results).hasSize(1);
            final var outcome = results.get(0);
            assertThat(outcome.getFailure()).containsSame(failure);
            assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(expected);
            assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory())
                    .extracting(step -> step.getSubmissionStatus()).containsExactly(MailSubmissionStatus.REJECTED, expected);
            verify(telemetry).complete(argThat(report -> !report.isSuccessful() && report.getSubmissionStatus() == expected));
            verify(first).complete(eq(false), eq(MailSubmissionStatus.REJECTED), any(), any(), any());
            verify(second).complete(eq(false), eq(expected), any(), any(), any());
        }
    }

    @SneakyThrows
    private static void escape(final MessagingException failure) {
        throw failure;
    }
}
