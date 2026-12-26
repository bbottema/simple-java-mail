package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** A real retry-capable provider supplies the reply. The driver stops at the decision to replay it. */
class HistoryDecisionTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(HistoryDecisionTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid history mode");
        require(String.join(" ", scenario.inputs).matches("(accept|refuse) fail-history (release|fail-close) settle"),
                scenario.id + " unsupported history schedule");
        scenario.checkConfiguration(Map.of("attempts", 2), Map.of("Attempts", 2, "Variant", "correct"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var state = new RetryProviderTransport.State();
        state.temporaryRefusals = scenario.inputs.contains("refuse") ? 1 : 0;
        state.failCleanup = scenario.inputs.contains("fail-close");
        final var message = mail.emailBuilder().startingBlank().from("sender@example.org")
                .to("reader@example.org").withPlainText("invoice").buildEmail();
        final var diagnostics = spy(new MailSendDiagnosticsRecorder(System::nanoTime));
        doThrow(new IllegalStateException("history")).when(diagnostics).submissionStep(anyInt(), any(), isNull(), anyBoolean());
        final var attempt = spy(MailSendAttempt.unobserved());
        doReturn(diagnostics).when(attempt).diagnostics();
        try (var sender = mail.mailerBuilder(RetryProviderTransport.session(state))
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2)
                        .withRetryDelay(Duration.ofSeconds(1)).build()).buildMailer();
             var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
            final var owner = (MailerImpl) sender;
            try (var ready = ReadyMailSend.prepare(owner, owner, null, List.of(owner), message, attempt, control)) {
                ready.acquireConnection(null, control, owner.connectionObserver());
                try (var work = ready.retryingSubmission(owner.replayBudget())) {
                    replay.observe("decision", decision(work));
                }
            }
        }
        replay.finish();
        assertThat(state.invocations).hasValue(1);
        verify(diagnostics).submissionStep(anyInt(), any(), isNull(), anyBoolean());
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private static String decision(final MailSendRetryingSubmission work) {
        try {
            return work.execute().nextDelay == null ? "success" : "retry";
        } catch (MailSendCleanupException failure) {
            return "cleanup";
        } catch (MailSubmissionException failure) {
            return "failure";
        } catch (IllegalStateException failure) {
            return "recording";
        }
    }
}
