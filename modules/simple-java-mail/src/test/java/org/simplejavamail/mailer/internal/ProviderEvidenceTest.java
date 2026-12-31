package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A later receipt can replace a refusal only when this email enters the provider again. */
@Timeout(30)
class ProviderEvidenceTest {
    private static final String ORIGINAL = "<original@example.test>";
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final RetryProviderTransport.State state = new RetryProviderTransport.State();
    private final List<MailSendOutcome> observed = new CopyOnWriteArrayList<>();
    private final CountDownLatch selecting = new CountDownLatch(1);
    private final CountDownLatch proceed = new CountDownLatch(1);
    private final IllegalStateException noReply = new IllegalStateException("no new receipt");
    private MailSubmissionException unrelated;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ProviderEvidenceTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid provider scenario");
        scenario.checkConfiguration(Map.of("attempts", 3), Map.of("Attempts", 3, "Variant", "correct"), constants);
        require(supported(inputsWithoutFinish(scenario)), scenario.id + " unsupported provider schedule");
    }

    private static List<String> inputsWithoutFinish(final ExecutionScenario scenario) {
        final int last = scenario.inputs.size() - 1;
        require(scenario.inputs.get(last).equals("finish"), scenario.id + " requires a terminal checkpoint");
        return scenario.inputs.subList(0, last);
    }

    private static boolean supported(final List<String> steps) {
        final boolean limited = steps.contains("limit");
        if (limited) {
            return steps.equals(List.of("limit", "cancel")) || steps.equals(List.of("limit", "refuse", "release", "cancel"));
        }
        final boolean retry = steps.size() > 2 && steps.subList(0, 2).equals(List.of("refuse", "release"));
        final var attempt = retry ? steps.subList(2, steps.size()) : steps;
        if (attempt.size() == 1) {
            return List.of("cancel", "foreign").contains(attempt.get(0)) || (retry && attempt.get(0).equals("reconnect-failed"));
        }
        if (attempt.size() != 2 || !List.of("release", "fail-close").contains(attempt.get(1))) {
            return false;
        }
        final String reply = attempt.get(0);
        return List.of("accept", "partial", "unknown").contains(reply)
                || (retry && reply.equals("throw"))
                || (!retry && attempt.equals(List.of("refuse", "fail-close")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final List<String> inputs = inputsWithoutFinish(scenario);
        configure(inputs);
        // Disable pooling for this Mailer so an injected close failure
        // belongs to the attempt. The asynchronous cases stop before entry.
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (var sender = sender(inputs)) {
                final var message = message(ORIGINAL);
                final Throwable failure = inputs.contains("cancel")
                        ? cancelAtLookup(sender, message)
                        : catchThrowable(() -> sender.sync().sendMail(message));
                assertThat(observed).hasSize(1);
                final var outcome = observed.get(0);
                replay.observe("outcome", observation(outcome, failure));
                replay.finish();
                checkIdentity(outcome, failure);
                checkCause(failure, inputs);
            }
        }
        scenario.report();
    }

    private String observation(final MailSendOutcome outcome, final Throwable failure) {
        final String evidence = outcome.getSubmissionReceipt().map(receipt -> {
            if (receipt.getStatus() == MailSubmissionStatus.REJECTED) {
                return Integer.toString(receipt.getSmtpResponse().orElseThrow().getReturnCode());
            }
            return receipt.getStatus().name();
        }).orElse("none");
        return state.invocations.get() + "/" + evidence + "/" + result(failure);
    }

    private void checkIdentity(final MailSendOutcome outcome, final Throwable failure) {
        assertThat(outcome.getFailure().orElse(null)).isSameAs(failure);
        assertThat(outcome.getEffectiveMessageId()).isEqualTo(ORIGINAL);
        final var history = outcome.getDiagnostics().orElseThrow().getSubmissionHistory();
        assertThat(history).hasSize(state.invocations.get());
        for (int index = 0; index < history.size(); index++) {
            assertThat(history.get(index).getAttemptNumber()).isEqualTo(index + 1);
        }
        outcome.getSubmissionReceipt().ifPresent(receipt -> assertThat(receipt.getEmailId()).isEqualTo(ORIGINAL));
        // A propagated lookup exception can still carry the other email's receipt.
        if (failure instanceof MailException && failure != unrelated) {
            assertThat(((MailException) failure).getSubmissionReceipt().orElse(null))
                    .isSameAs(outcome.getSubmissionReceipt().orElse(null));
        }
    }

    private Mailer sender(final List<String> inputs) throws MessagingException {
        final var builder = mail.mailerBuilder(RetryProviderTransport.session(state))
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                        .withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1)).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::add).build());
        if (inputs.contains("limit")) {
            builder.withSendingLimitsConfig(SendingLimitsConfig.builder()
                    .withMessageRateLimit(100, Duration.ofMinutes(1)).build());
        }
        return builder.buildMailer();
    }

    private void configure(final List<String> inputs) throws Exception {
        // The script configures only the final attempt. A preceding 451 must
        // finish cleanup normally for a retry to reach the next lookup.
        final boolean retry = inputs.size() > 2 && inputs.contains("refuse");
        state.temporaryRefusals = inputs.contains("refuse") ? 1 : 0;
        if (inputs.contains("throw")) {
            state.laterInvocationFailure = noReply;
        }
        if (inputs.contains("reconnect-failed")) {
            state.laterConnectionFailure = new MessagingException("retry connection failed");
        }
        if (inputs.contains("foreign")) {
            unrelated = unrelatedRefusal();
        }
        state.duringAdapterSelection = () -> {
            if (state.invocations.get() == (retry ? 1 : 0)) {
                state.failCleanup = inputs.contains("fail-close");
                if (unrelated != null) {
                    throw unrelated;
                }
                if (inputs.contains("cancel")) {
                    selecting.countDown();
                    await(proceed, "cancel before entering provider");
                }
                state.partial = inputs.contains("partial");
                state.uncertain = inputs.contains("unknown");
            }
        };
    }

    private Throwable cancelAtLookup(final Mailer sender, final Email message) throws Exception {
        final var send = sender.async().sendMail(message);
        try {
            await(selecting, "adapter lookup");
            send.requestCancellation();
        } finally {
            proceed.countDown();
        }
        final var failure = await(send.getCompletion().handle((v, error) -> error), "cancelled send");
        assertThat(await(send.getOutcome(), "cancelled outcome")).isSameAs(observed.get(0));
        return failure;
    }

    private Email message(final String id) {
        return mail.emailBuilder().startingBlank().fixingMessageId(id).from("sender@example.test")
                .to("first@example.test").to("second@example.test").withPlainText("invoice").buildEmail();
    }

    private MailSubmissionException unrelatedRefusal() throws Exception {
        final var other = new RetryProviderTransport.State();
        other.permanent = true;
        try (var sender = mail.mailerBuilder(RetryProviderTransport.session(other)).buildMailer()) {
            final var failure = catchThrowable(() -> sender.sync().sendMail(message("<other@example.test>")));
            assertThat(failure).isInstanceOf(MailSubmissionException.class);
            return (MailSubmissionException) failure;
        }
    }

    private void checkCause(final Throwable failure, final List<String> inputs) {
        if (state.laterInvocationFailure != null) {
            assertThat(failure).isSameAs(noReply);
        }
        if (unrelated != null) {
            assertThat(failure).isSameAs(unrelated);
        }
        if (state.laterConnectionFailure != null) {
            assertThat(failure).hasRootCause(state.laterConnectionFailure);
        }
        if (inputs.contains("fail-close")) {
            if (failure instanceof MailSubmissionException || failure == noReply) {
                assertThat(failure.getSuppressed()).anySatisfy(cause -> assertThat(cause).hasMessage("fixture cleanup failed"));
            } else {
                assertThat(failure).hasRootCauseMessage("fixture cleanup failed");
            }
        }
    }

    private String result(final Throwable failure) {
        if (failure == null) {
            return "success";
        }
        if (failure instanceof MailSendCancelledException) {
            return "cancelled";
        }
        return failure instanceof MailSendCleanupException ? "cleanup" : "failure";
    }
}
