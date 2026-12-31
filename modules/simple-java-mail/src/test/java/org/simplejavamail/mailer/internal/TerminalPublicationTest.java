package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.MessagingException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** The final Message-ID read can fail after provider entry, cleanup and the terminal decision. */
class TerminalPublicationTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(TerminalPublicationTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid publication mode");
        require(List.of("accept release fail-report", "accept fail-close fail-report", "partial release fail-report",
                        "unknown release fail-report", "refuse release foreign fail-report")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported publication");
        scenario.checkConfiguration(Map.of("attempts", 2), Map.of("Attempts", 2, "Variant", "correct"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final List<MailSendOutcome> observed = new ArrayList<>();
        final var snapshot = new MailSubmissionImpl.Snapshot();
        final var notifier = new MailSendObserverNotifier(observed::add, false);
        final var attempt = notifier.beginSubmission(mock(Email.class), snapshot);
        final var receipt = reply(scenario.inputs.get(0));
        final var completion = new CompletableFuture<MailSubmissionReceipt>();
        final var submission = new MailSubmissionImpl(completion, () -> { }, snapshot);

        attempt.readyForAdmission();
        attempt.started();
        attempt.diagnostics().enableSubmissionHistory();
        attempt.diagnostics().startSubmission();
        attempt.submissionInvoked(false);
        attempt.submissionReturned(receipt, receipt.getStatus() == MailSubmissionStatus.ACCEPTED);
        attempt.diagnostics().submissionStep(attempt.submissionEvidence().invocationCount(), receipt, null,
                receipt.getStatus() != MailSubmissionStatus.ACCEPTED);
        final Throwable failure = finishProvider(attempt, scenario.inputs, receipt);
        final var detailFailed = new AtomicBoolean();
        when(receipt.getEmailId()).thenAnswer(call -> {
            detailFailed.set(true);
            throw new IllegalArgumentException("private optional detail");
        });
        if (failure == null) {
            attempt.completeSuccessfully(receipt);
            completion.complete(receipt);
        } else {
            attempt.completeWithFailure(failure);
            completion.completeExceptionally(failure);
        }

        final var outcome = submission.getOutcome().exceptionally(error -> null).join();
        replay.observe("outcome", outcome == null ? "missing" : describe(outcome));
        replay.finish();
        assertThat(detailFailed).as("The optional ID read must actually fail").isTrue();
        assertThat(observed).singleElement().isSameAs(outcome);
        assertThat(outcome.getEffectiveMessageId()).isNull();
        assertThat(outcome.getSubmissionReceipt()).containsSame(receipt);
        assertThat(outcome.getFailure().orElse(null)).isSameAs(failure);
        assertThat(submission.getCompletion().handle((value, error) -> error).join()).isSameAs(failure);
        scenario.report();
    }

    private static MailSubmissionReceipt reply(final String input) {
        final var receipt = mock(MailSubmissionReceipt.class);
        switch (input) {
            case "accept": when(receipt.getStatus()).thenReturn(MailSubmissionStatus.ACCEPTED); break;
            case "partial": when(receipt.getStatus()).thenReturn(MailSubmissionStatus.PARTIALLY_ACCEPTED); break;
            case "unknown": when(receipt.getStatus()).thenReturn(MailSubmissionStatus.UNKNOWN); break;
            case "refuse":
                when(receipt.getStatus()).thenReturn(MailSubmissionStatus.REJECTED);
                when(receipt.getSmtpResponse()).thenReturn(Optional.of(new SmtpServerResponse(451, "temporary")));
                break;
            default: throw new AssertionError(input);
        }
        return receipt;
    }

    private static Throwable finishProvider(final MailSendAttempt attempt, final List<String> inputs,
                                            final MailSubmissionReceipt receipt) {
        if (inputs.contains("fail-close")) {
            return new MailSendCleanupException("close", new MessagingException(), receipt);
        }
        if (receipt.getStatus() == MailSubmissionStatus.ACCEPTED) {
            return null;
        }
        final var refusal = new MailSubmissionException("refused", new MessagingException(), receipt);
        if (!inputs.contains("foreign")) {
            return refusal;
        }
        attempt.submissionEvidence().refused(refusal);
        attempt.submissionEvidence().beginLookup();
        final var other = new MailSubmissionException("nested", new MessagingException(), reply("accept"));
        attempt.submissionFailed(other);
        return other;
    }

    private static String describe(final MailSendOutcome outcome) {
        final var fact = outcome.getSubmissionReceipt().map(receipt -> receipt.getSmtpResponse()
                .map(response -> Integer.toString(response.getReturnCode())).orElse(receipt.getStatus().name()));
        final String result = outcome.isSuccessful() ? "success"
                : outcome.getFailure().orElseThrow() instanceof MailSendCleanupException ? "cleanup" : "failure";
        return outcome.getDiagnostics().orElseThrow().getSubmissionHistory().size() + "/" + fact.orElse("none") + "/" + result;
    }
}
