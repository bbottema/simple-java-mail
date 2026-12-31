package org.simplejavamail.mailer.retry;

import com.sanctionco.jmail.JMail;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Session;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import org.simplejavamail.MailException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailRecipientDisposition;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerFromSessionBuilder;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.mailer.internal.MailerException;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.recipient.internal.RecipientBuilderImpl;
import testutil.retry.RetryProviderTransport;
import testutil.socks.AuthenticatedSocksTestPeer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;

import java.time.Duration;
import java.util.List;
import java.util.Arrays;
import java.util.UUID;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.regex.Pattern;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.stream.Collectors.joining;

@Timeout(30)
class RetryProviderBoundaryContractTest {
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aClosingRecipientReplyEndsTheRetainedSend(final boolean routed, final boolean batch) throws Exception {
        for (int reply : List.of(421, 450)) {
            final var state = new RetryProviderTransport.State();
            state.recipientOnlyReply = reply;
            final var alternative = new RetryProviderTransport.State();
            final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
            final var message = mail.emailBuilder().startingBlank().from("sender@example.test")
                    .to("reader@example.test").withPlainText("invoice").buildEmail();
            try (Mailer other = mailerBuilder(alternative).buildMailer()) {
                final var builder = mailerBuilder(state).withSendHandlers(MailSendHandlers.builder()
                        .withResultObserver(outcomes::add).build());
                if (routed) {
                    builder.withFailoverMailer(other, FailoverPolicy.builder().build());
                }
                try (Mailer sender = builder.buildMailer()) {
                    final var failure = catchThrowable(() -> {
                        if (batch) {
                            sender.sync().sendMailsInSimpleBatch(List.of(message));
                        } else {
                            sender.withOpenConnection(connection -> connection.sendMail(message));
                        }
                    });
                    assertThat(outcomes).hasSize(1);
                    assertThat(alternative.invocations).hasValue(0);
                    assertThat(state.connections).hasValue(1);
                    if (reply == 421) {
                        assertThat(failure).isInstanceOf(MailSubmissionException.class);
                        assertThat(state.invocations).hasValue(1);
                        final var outcome = outcomes.get(0);
                        assertThat(outcome.getFailure()).containsSame(failure);
                        final var receipt = outcome.getSubmissionReceipt().orElseThrow();
                        assertThat(((MailSubmissionException) failure).getSubmissionReceipt()).containsSame(receipt);
                        assertThat(receipt.getSmtpResponse()).isEmpty();
                        assertThat(receipt.getRecipientResults().get(0).getRcptResponse().orElseThrow().getReturnCode()).isEqualTo(421);
                        assertThat(outcome.getDiagnostics().orElseThrow().getRetryWait().getElapsed()).isNull();
                    } else {
                        assertThat(failure).isNull();
                        assertThat(state.invocations).hasValue(2);
                    }
                    assertThat(state.endpointReads).hasValue(1);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryRetriesReadTheEndpointOncePerAcquisitionWhenObserved(final boolean observed) throws Exception {
        final var state = new RetryProviderTransport.State();
        state.recipientOnlyReply = 421;
        state.distinctEndpoints = true;
        final var builder = mailerBuilder(state);
        final var outcome = new AtomicReference<MailSendOutcome>();
        if (observed) {
            builder.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome::set).build());
        }
        try (Mailer sender = builder.buildMailer()) {
            final var message = mail.emailBuilder().startingBlank().from("sender@example.test")
                    .to("reader@example.test").withPlainText("invoice").buildEmail();
            assertThat(sender.sync().sendMail(message).isFullyAcceptedForSubmission()).isTrue();
            assertThat(state.connections).hasValue(2);
            assertThat(state.endpointReads).hasValue(observed ? 2 : 0);
            if (observed) {
                final var report = outcome.get().getDiagnostics().orElseThrow();
                assertThat(report.getConnectionHistory()).hasSize(2);
                assertThat(report.getConnectionHistory().get(0).getSmtpHost()).isEqualTo("relay-1.test");
                assertThat(report.getConnectionHistory().get(1).getSmtpHost()).isEqualTo("relay-2.test");
                assertThat(report.getSmtpHost()).isEqualTo("relay-2.test");
                assertThat(report.getSmtpPort()).isEqualTo(2502);
            }
        }
    }

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

    private Mailer mailer(final RetryProviderTransport.State state, final List<MailSendOutcome> outcomes) throws Exception {
        return mailerBuilder(state).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer();
    }

    private MailerFromSessionBuilder<?> mailerBuilder(final RetryProviderTransport.State state) throws MessagingException {
        final Session session = RetryProviderTransport.session(state);
        return mail.mailerBuilder(session)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).withExpireAfter(Duration.ofMillis(60000)).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofMillis(1)).build());
    }

    private Email email() {
        return mail.emailBuilder().startingBlank().from("sender@example.test")
                .withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("first@example.test").withType(RecipientType.TO).build(), SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("second@example.test").withType(RecipientType.TO).build())
                .withPlainText("provider-neutral body").buildEmail();
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void cancellationDuringAdapterSelectionStopsBeforeTheProviderAndKeepsAnyRefusal(
            final boolean retry, final boolean limited) throws Exception {
        final var state = new RetryProviderTransport.State();
        state.temporaryRefusals = retry ? 1 : 0;
        final boolean failDirectClose = retry && !ModuleLoader.batchModuleAvailable();
        final var lookup = new CancellationWindow();
        state.duringAdapterSelection = () -> {
            if (state.invocations.get() == state.temporaryRefusals) {
                state.failCleanup = failDirectClose;
                lookup.awaitCancellation();
            }
        };
        final var observed = new AtomicReference<MailSendOutcome>();
        final var builder = mailerBuilder(state).withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::set).build());
        if (!retry) {
            builder.clearMailSendRetryPolicy();
        }
        if (limited) {
            builder.withSendingLimitsConfig(SendingLimitsConfig.builder().withMessageRateLimit(100, Duration.ofMinutes(1)).build());
        }
        try (Mailer mailer = builder.buildMailer()) {
            final var send = mailer.async().sendMail(email());
            lookup.cancelWhileBlocked(send);
            final MailSendOutcome outcome = send.getOutcome().get(6, SECONDS);
            assertThat(state.invocations).hasValue(state.temporaryRefusals);
            assertThat(observed.get()).isSameAs(outcome);
            final Throwable failure = send.getCompletion().handle((value, error) -> error).get(6, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class);
            assertThat(outcome.getFailure()).containsSame(failure);
            if (retry) {
                final var receipt = outcome.getSubmissionReceipt().orElseThrow();
                assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
                assertThat(((MailException) failure).getSubmissionReceipt()).containsSame(receipt);
                assertThat(failure.getCause()).isInstanceOf(MailSubmissionException.class);
                assertThat(((MailException) failure.getCause()).getSubmissionReceipt()).containsSame(receipt);
                if (failDirectClose) {
                    assertThat(failure.getSuppressed()).anyMatch(problem -> "fixture cleanup failed".equals(problem.getMessage()));
                }
                assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
            } else {
                assertThat(outcome.getSubmissionReceipt()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void aDeclinedRecipientPolicyReportsTheSameUnsentMailboxBeforeAnyInvocation(final boolean retry, final boolean padded) throws Exception {
        final var state = new RetryProviderTransport.State();
        final var builder = mailerBuilder(state).withValidationConfig(ValidationConfig.builder().withClientValidationWarningsOnly(true).build());
        if (!retry) {
            builder.clearMailSendRetryPolicy();
        }
        final String address = "reader@example.test";
        final Email message = mail.emailBuilder().startingBlank().from("billing@example.org")
                .withRecipients(new Recipient(null, padded ? "  " + address + "  " : address, RecipientType.TO, null))
                .fixingMessageId("<visible@example.org>").withPlainText("Invoice")
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build()).buildEmail();
        try (Mailer sender = builder.buildMailer()) {
            final var outcome = sender.async().sendMail(message).getOutcome().get(6, SECONDS);
            assertThat(state.invocations).hasValue(0);
            final var failure = outcome.getFailure().orElseThrow();
            assertThat(failure).isInstanceOf(MailSubmissionException.class).hasCauseInstanceOf(MailTransportCompatibilityException.class);
            final var receipt = outcome.getSubmissionReceipt().orElseThrow();
            assertThat(((MailSubmissionException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(receipt.getRecipientResults()).singleElement().satisfies(recipient -> {
                assertThat(recipient.getEnvelopeAddress()).isEqualTo(address);
                assertThat(recipient.getDisposition()).isEqualTo(MailRecipientDisposition.VALID_UNSENT);
                assertThat(recipient.getRcptResponse()).isEmpty();
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void adapterDiscoveryCannotAttachAnotherEmailsReceipt(final boolean retry) throws Exception {
        final MailSubmissionException unrelated = refusalFromAnotherEmail();
        final var state = new RetryProviderTransport.State();
        final int expectedCalls = retry ? 1 : 0;
        state.duringAdapterSelection = () -> {
            if (state.invocations.get() == expectedCalls) {
                throw unrelated;
            }
        };
        final var observed = new AtomicReference<MailSendOutcome>();
        final var builder = mailerBuilder(state).withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::set).build());
        if (!retry) {
            builder.clearMailSendRetryPolicy();
        }
        try (Mailer sender = builder.buildMailer()) {
            final var message = mail.emailBuilder().copying(email()).fixingMessageId("<current@example.test>").buildEmail();
            final var send = sender.async().sendMail(message);
            final var outcome = send.getOutcome().get(6, SECONDS);
            assertThat(send.getCompletion().handle((v, failure) -> failure).get(6, SECONDS)).isSameAs(unrelated);
            assertThat(outcome.getFailure()).containsSame(unrelated);
            assertThat(observed.get()).isSameAs(outcome);
            assertThat(state.invocations).hasValue(expectedCalls);
            assertThat(outcome.getEffectiveMessageId()).isEqualTo("<current@example.test>");
            assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(expectedCalls);
            if (retry) {
                final var receipt = outcome.getSubmissionReceipt().orElseThrow();
                assertThat(receipt.getEmailId()).isEqualTo("<current@example.test>");
                assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
                assertThat(receipt.getRecipientResults()).extracting(recipient -> recipient.getEnvelopeAddress())
                        .containsExactly("first@example.test");
            } else {
                assertThat(outcome.getSubmissionReceipt()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,refused", "true,false,refused", "false,true,refused", "true,true,refused",
            "true,false,cancelled", "true,true,timeout", "false,false,timeout", "false,true,cancelled"})
    void cancellationDuringFailedAdapterLookupUsesOnlyThisEmailsReceipt(final boolean retry, final boolean batch,
            final String nestedResult) throws Exception {
        final var unrelated = failureFromAnotherEmail(nestedResult);
        final var state = new RetryProviderTransport.State();
        final int expectedCalls = retry ? 1 : 0;
        final var lookup = new CancellationWindow();
        state.duringAdapterSelection = () -> {
            if (state.invocations.get() == expectedCalls) {
                lookup.awaitCancellation();
                throw unrelated;
            }
        };
        final var observed = new AtomicReference<MailSendOutcome>();
        final var builder = mailerBuilder(state);
        if (batch) {
            builder.withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::set).build());
        }
        if (!retry) {
            builder.clearMailSendRetryPolicy();
        }
        try (Mailer sender = builder.buildMailer()) {
            final var message = mail.emailBuilder().copying(email()).fixingMessageId("<current@example.test>").buildEmail();
            final var send = batch ? sender.async().sendMailsInSimpleBatch(List.of(message, email())) : sender.async().sendMail(message);
            lookup.cancelWhileBlocked(send);
            final Throwable failure = send.getCompletion().handle((value, error) -> error).get(6, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasCause(unrelated);
            assertThat(state.invocations).hasValue(expectedCalls);
            final var outcome = batch ? observed.get() : ((MailSubmission) send).getOutcome().get(6, SECONDS);
            assertThat(outcome.getFailure()).containsSame(failure);
            assertThat(outcome.getEffectiveMessageId()).isEqualTo("<current@example.test>");
            if (batch) {
                assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(expectedCalls);
            } else {
                assertThat(outcome.getDiagnostics()).isEmpty();
            }
            final var stopped = (MailSendCancelledException) failure;
            if (retry) {
                final var receipt = outcome.getSubmissionReceipt().orElseThrow();
                assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
                assertThat(stopped.getSubmissionReceipt()).containsSame(receipt);
            } else {
                assertThat(outcome.getSubmissionReceipt()).isEmpty();
                assertThat(stopped.getSubmissionReceipt()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledPreparationCannotAcquireANestedSendsReceipt(final boolean batch) throws Exception {
        final var nested = refusalFromAnotherEmail();
        final var validation = new CancellationWindow();
        final var validator = JMail.validator().withRule(address -> {
            validation.awaitCancellation();
            throw nested;
        });
        final var result = new AtomicReference<MailSendOutcome>();
        try (Mailer sender = mail.mailerBuilder().withTransportModeLoggingOnly(true).withProperty("mail.host", "localhost")
                .withValidationConfig(ValidationConfig.builder().withEmailValidator(validator).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(result::set).build()).buildMailer()) {
            final var send = batch ? sender.async().sendMailsInSimpleBatch(List.of(email())) : sender.async().sendMail(email());
            validation.cancelWhileBlocked(send);
            final var failure = send.getCompletion().handle((value, error) -> error).get(6, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasCause(nested);
            assertThat(result.get().getFailure()).containsSame(failure);
            assertThat(result.get().getSubmissionReceipt()).isEmpty();
            assertThat(((MailException) failure).getSubmissionReceipt()).isEmpty();
        }
    }

    @ParameterizedTest
    @CsvSource({"async,refused", "cancelled,refused", "batch,refused", "sync,refused",
            "cancelled,cancelled", "cancelled,timeout", "async,timeout"})
    void aCustomMailerCannotPublishTheReceiptOfANestedSend(final String scope, final String nestedResult) throws Exception {
        final var nested = failureFromAnotherEmail(nestedResult);
        final var callback = new CancellationWindow();
        final var custom = mock(CustomMailer.class);
        doAnswer(call -> {
            if ("cancelled".equals(scope)) {
                callback.awaitCancellation();
            }
            throw nested;
        }).when(custom).sendMessage(any(), any(), any(), any());
        final var observed = new AtomicReference<MailSendOutcome>();
        try (Mailer sender = mail.mailerBuilder().withCustomMailer(custom).withProperty("mail.host", "localhost")
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::set).build()).buildMailer()) {
            final var message = mail.emailBuilder().copying(email()).fixingMessageId("<outer@example.test>").buildEmail();
            final Throwable failure;
            if ("sync".equals(scope)) {
                failure = catchThrowable(() -> sender.sync().sendMail(message));
            } else if ("batch".equals(scope)) {
                failure = catchThrowable(() -> sender.sync().sendMailsInSimpleBatch(List.of(message, email())));
            } else {
                final var send = sender.async().sendMail(message);
                if ("cancelled".equals(scope)) {
                    callback.cancelWhileBlocked(send);
                }
                failure = send.getCompletion().handle((value, error) -> error).get(6, SECONDS);
                assertThat(send.getOutcome().get(6, SECONDS)).isSameAs(observed.get());
            }
            if ("cancelled".equals(scope)) {
                assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasCause(nested);
                assertThat(((MailException) failure).getSubmissionReceipt()).isEmpty();
            } else {
                assertThat(failure).isSameAs(nested);
            }
            assertThat(observed.get().getFailure()).containsSame(failure);
            assertThat(observed.get().getSubmissionReceipt()).isEmpty();
            assertThat(observed.get().getEffectiveMessageId()).isEqualTo("<outer@example.test>");
        }
    }

    private static final class CancellationWindow {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch proceed = new CountDownLatch(1);

        private void awaitCancellation() {
            entered.countDown();
            try {
                assertThat(proceed.await(10, SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }

        private void cancelWhileBlocked(final MailSend<?> send) throws InterruptedException {
            try {
                assertThat(entered.await(8, SECONDS)).isTrue();
                send.requestCancellation();
            } finally {
                proceed.countDown();
            }
        }
    }

    private MailException failureFromAnotherEmail(final String result) throws Exception {
        final var refusal = refusalFromAnotherEmail();
        final var receipt = refusal.getSubmissionReceipt().orElseThrow();
        switch (result) {
            case "cancelled": return new MailSendCancelledException(refusal, receipt);
            case "timeout": return new MailSendTimeoutException(refusal, receipt);
            case "refused": return refusal;
            default: throw new AssertionError(result);
        }
    }

    private MailSubmissionException refusalFromAnotherEmail() throws Exception {
        final var other = new RetryProviderTransport.State();
        other.permanent = true;
        try (Mailer sender = mailerBuilder(other).buildMailer()) {
            final Email otherEmail = mail.emailBuilder().startingBlank().from("sender@example.test")
                    .to("other@example.test").fixingMessageId("<other@example.test>").withPlainText("Other email").buildEmail();
            final var unrelated = (MailSubmissionException) catchThrowable(() -> sender.sync().sendMail(otherEmail));
            assertThat(unrelated.getSubmissionReceipt().orElseThrow()
                    .getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(550);
            return unrelated;
        }
    }

    @Test
    void aCompatibilityFailureBeforeReentryCannotReplaceTheActualSmtpRefusal() throws Exception {
        final var state = new RetryProviderTransport.State();
        state.incompatibleAfterFirstInvocation = true;
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer mailer = mailer(state, outcomes)) {
            final Throwable failure = catchThrowable(() -> mailer.sync().sendMail(email()));
            assertThat(failure).isInstanceOf(MailSubmissionException.class)
                    .hasCauseInstanceOf(MailTransportCompatibilityException.class);
            assertThat(state.invocations).hasValue(1);
            final var receipt = ((MailSubmissionException) failure).getSubmissionReceipt().orElseThrow();
            assertThat(receipt.getSmtpResponse()).isPresent();
            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipt);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
        }
    }

    @Test
    void independentProviderFreezesOnceAndRetriesUsingStructuredEvidence() throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final List<MailSendOutcome> generatedOutcomes = new CopyOnWriteArrayList<>();
        final UUID id = UUID.randomUUID();
        final AtomicInteger identities = new AtomicInteger();
        final AtomicInteger factories = new AtomicInteger();
        try (Mailer mailer = mailerBuilder(state)
                .withSendIdGenerator(() -> { identities.incrementAndGet(); return id; })
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                .withSendHandlersFactory(observation -> {
                    assertThat(observation).isEqualTo(id);
                    factories.incrementAndGet();
                    return MailSendHandlers.builder().withResultObserver(generatedOutcomes::add).build();
                }).buildMailer()) {
            final var receipt = mailer.async().sendMail(email()).getCompletion().get(10, SECONDS);
            assertThat(state.invocations).hasValue(2);
            assertThat(state.captures).hasValue(1);
            assertThat(state.content.get(1)).isEqualTo(state.content.get(0));
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipt);
            assertThat(identities).hasValue(1);
            assertThat(factories).hasValue(1);
            assertThat(generatedOutcomes).singleElement().isSameAs(outcomes.get(0));
            assertThat(outcomes.get(0).getObservationId()).isEqualTo(id);
        }
    }

    @ParameterizedTest
    @CsvSource({"sync,false", "async,true", "batch,true", "pinned,false", "pinned,true"})
    void anUndeclaredFailureOnRetryRetiresTheEarlierRefusalAndTheConnection(final String scope, final boolean routed) throws Exception {
        final IOException lost = new IOException("no final reply");
        final var state = new RetryProviderTransport.State();
        state.laterInvocationAction = () -> escape(lost);
        final var standby = new RetryProviderTransport.State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer other = mailerBuilder(standby).buildMailer()) {
            final var builder = mailerBuilder(state).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
            if (routed) {
                builder.withFailoverMailer(other, FailoverPolicy.builder().build());
            }
            final var sender = builder.buildMailer();
            try {
                final Throwable failure;
                if ("pinned".equals(scope)) {
                    final AtomicReference<Throwable> caught = new AtomicReference<>();
                    sender.withOpenConnection(open -> {
                        caught.set(catchThrowable(() -> open.sendMail(email())));
                        final Throwable next = catchThrowable(() -> open.sendMail(email()));
                        assertThat(next).isInstanceOf(MailException.class);
                        assertThat(((MailException) next).getKind()).isEqualTo(MailFailureKind.CONNECTION);
                    });
                    failure = caught.get();
                } else if ("async".equals(scope)) {
                    failure = sender.async().sendMail(email()).getCompletion().handle((value, error) -> error).get(5, SECONDS);
                } else if ("batch".equals(scope)) {
                    failure = catchThrowable(() -> sender.sync().sendMailsInSimpleBatch(List.of(email(), email())));
                } else {
                    failure = catchThrowable(() -> sender.sync().sendMail(email()));
                }
                assertThat(failure).isInstanceOf(MailException.class).hasCause(lost);
                assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.SUBMISSION);
                assertThat(((MailException) failure).getSubmissionReceipt()).isEmpty();
                assertThat(state.invocations).hasValue(2);
                assertThat(standby.invocations).hasValue(0);
                assertThat(outcomes).hasSize("pinned".equals(scope) ? 2 : 1);
                final var outcome = outcomes.get(0);
                assertThat(outcome.getFailure()).containsSame(failure);
                assertThat(outcome.getSubmissionReceipt()).isEmpty();
                final var history = outcome.getDiagnostics().orElseThrow().getSubmissionHistory();
                assertThat(history).hasSize(2);
                assertThat(history.get(0).getSmtpReplyCode()).isEqualTo(451);
                assertThat(history.get(1).getSubmissionStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
                assertThat(history.get(1).getRetryDelay()).isNull();
            } finally {
                sender.closeAsync().get(5, SECONDS);
            }
        }
    }

    @lombok.SneakyThrows
    private static void escape(final IOException failure) {
        throw failure;
    }

    @ParameterizedTest(name = "{0}, {1}")
    @MethodSource("uncheckedRetryFailures")
    void laterUncheckedInvocationFailureDoesNotReuseTheEarlierRefusal(final String scope, final Throwable providerFailure) throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        state.laterInvocationFailure = providerFailure;
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer mailer = mailer(state, outcomes)) {
            final Throwable failure;
            switch (scope) {
                case "async":
                    failure = mailer.async().sendMail(email()).getCompletion().handle((value, cause) -> cause).get(10, SECONDS);
                    break;
                case "batch":
                    failure = catchThrowable(() -> mailer.sync().sendMailsInSimpleBatch(List.of(email(), email())));
                    break;
                case "open connection":
                    failure = catchThrowable(() -> mailer.withOpenConnection(sender -> sender.sendMail(email())));
                    break;
                default:
                    failure = catchThrowable(() -> mailer.sync().sendMail(email()));
            }
            assertThat(failure).isSameAs(providerFailure);
            assertThat(state.invocations).hasValue(2);
            assertThat(outcomes).hasSize(1);
            final MailSendOutcome outcome = outcomes.get(0);
            assertThat(outcome.getFailure()).containsSame(providerFailure);
            assertThat(outcome.getSubmissionReceipt()).isEmpty();
            final var history = outcome.getDiagnostics().orElseThrow().getSubmissionHistory();
            assertThat(history).hasSize(2);
            assertThat(history.get(0).getSubmissionStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(history.get(0).getSmtpReplyCode()).isEqualTo(451);
            assertThat(history.get(0).getRetryDelay()).isNotNull();
            assertThat(history.get(1).getSubmissionStatus()).isEqualTo(MailSubmissionStatus.UNKNOWN);
            assertThat(history.get(1).getRetryDelay()).isNull();
        }
    }

    private static Stream<Arguments> uncheckedRetryFailures() {
        return Stream.of("sync", "async", "batch", "open connection").flatMap(scope -> {
            final String message = "provider failed during its second invocation";
            final boolean callback = "open connection".equals(scope);
            final Stream<Arguments> failures = Stream.of(
                    Arguments.of(scope, new MailerException(MailFailureKind.SUBMISSION, "provider failed without a second receipt", null)),
                    Arguments.of(scope, "sync".equals(scope) || callback
                            ? new IllegalStateException(message) : new AssertionError(message)));
            // The open-connection callback has distinct propagation paths for RuntimeException and Error.
            return callback ? Stream.concat(failures, Stream.of(Arguments.of(scope, new AssertionError(message)))) : failures;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = { "sync", "async" })
    void failedReacquisitionKeepsTheLastRefusalWithoutInventingAnotherSubmission(final String scope) throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        state.laterConnectionFailure = new MessagingException("fixture reconnect failed");
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer mailer = mailer(state, outcomes)) {
            final Throwable failure = scope.equals("async")
                    ? mailer.async().sendMail(email()).getCompletion().handle((value, cause) -> cause).get(10, SECONDS)
                    : catchThrowable(() -> mailer.sync().sendMail(email()));
            assertThat(failure).isInstanceOf(ConnectionSetupFailure.class).hasRootCause(state.laterConnectionFailure);
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CONNECTION);
            assertThat(state.invocations).hasValue(1);
            assertThat(outcomes).hasSize(1);
            final var receipt = outcomes.get(0).getSubmissionReceipt().orElseThrow();
            assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(receipt.getRetryDisposition()).isEqualTo(MailRetryDisposition.SAFE_TO_RETRY_ALL);
            assertThat(((MailException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
        }
    }

    @Test
    void cancellingARetainedBatchDuringBackoffMarksTheRetryWaitAsFailed() throws Exception {
        final var state = new RetryProviderTransport.State();
        final var outcomes = new CopyOnWriteArrayList<MailSendOutcome>();
        final var executor = Executors.newSingleThreadExecutor();
        try (Mailer sender = mailerBuilder(state)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofHours(1)).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            final Thread worker = executor.submit(Thread::currentThread).get(5, SECONDS);
            final var send = sender.async().sendMailsInSimpleBatch(List.of(email(), email()));
            try {
                awaitRetainedRetryWait(worker);
            } finally {
                send.requestCancellation();
            }
            final Throwable failure = send.getCompletion().handle((v, error) -> error).get(5, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class);
            assertThat(state.invocations).hasValue(1);
            assertThat(outcomes).hasSize(1);
            final var outcome = outcomes.get(0);
            final var receipt = outcome.getSubmissionReceipt().orElseThrow();
            assertThat(outcome.getFailure()).containsSame(failure);
            assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(((MailSendCancelledException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(outcome.getDiagnostics().orElseThrow().getRetryWait().isFailureObservedHere()).isTrue();
        } finally {
            executor.shutdownNow();
        }
    }

    // WAITING_TO_RETRY can be published before the worker enters the wait.
    private static void awaitRetainedRetryWait(final Thread worker) throws InterruptedException {
        final long limit = System.nanoTime() + SECONDS.toNanos(8);
        while (System.nanoTime() - limit < 0) {
            if (worker.getState() == Thread.State.TIMED_WAITING && Arrays.stream(worker.getStackTrace())
                    .anyMatch(frame -> frame.getClassName().endsWith(".MailSendRetryWait"))) {
                return;
            }
            Thread.sleep(1);
        }
        throw new AssertionError("The batch never reached its retry wait");
    }

    @ParameterizedTest
    @ValueSource(strings = { "sync", "batch", "open connection" })
    void interruptedRetryWaitKeepsTheLastRefusalAndTheInterruption(final String scope) throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final CountDownLatch retryWaiting = new CountDownLatch(1);
        final AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        final AtomicBoolean callerInterrupted = new AtomicBoolean();
        try (Mailer mailer = mail.mailerBuilder(RetryProviderTransport.session(state))
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2)
                        .withRetryDelay(Duration.ofHours(1)).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add)
                        .withProgressObserver(progress -> {
                            if (progress.getStage() == MailSendProgressStage.WAITING_TO_RETRY) { retryWaiting.countDown(); }
                        }).build()).buildMailer()) {
            final Thread sender = new Thread(() -> {
                try {
                    callerFailure.set(catchThrowable(() -> {
                        switch (scope) {
                            case "batch": mailer.sync().sendMailsInSimpleBatch(List.of(email(), email())); break;
                            case "open connection": mailer.withOpenConnection(connection -> connection.sendMail(email())); break;
                            default: mailer.sync().sendMail(email());
                        }
                    }));
                    callerInterrupted.set(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
            }, "interrupted-retry-" + scope);
            sender.start();
            try {
                assertThat(retryWaiting.await(10, SECONDS)).as("the first refusal entered retry waiting").isTrue();
                sender.interrupt();
                sender.join(10000);
                assertThat(sender.isAlive()).isFalse();
            } finally {
                if (sender.isAlive()) { sender.interrupt(); sender.join(10000); }
            }
            final Throwable failure = callerFailure.get();
            assertThat(failure).isInstanceOf(MailException.class).hasCauseInstanceOf(InterruptedException.class);
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CAPACITY);
            assertThat(callerInterrupted).isTrue();
            assertThat(state.invocations).hasValue(1);
            assertThat(outcomes).hasSize(1);
            final var receipt = outcomes.get(0).getSubmissionReceipt().orElseThrow();
            assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(((MailException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
        }
    }

    @Test
    @Timeout(45)
    void failedPooledReacquisitionKeepsTheRefusalOnThePoolFailure() throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final CountDownLatch retryWaiting = new CountDownLatch(1);
        final CountDownLatch connectionHeld = new CountDownLatch(1);
        final CountDownLatch releaseConnection = new CountDownLatch(1);
        state.laterInvocationAction = () -> {
            connectionHeld.countDown();
            try {
                if (!releaseConnection.await(20, SECONDS)) { throw new AssertionError("The competing connection was not released"); }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        };
        try (Mailer mailer = mail.mailerBuilder(RetryProviderTransport.session(state))
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1)
                        .withClaimTimeout(Duration.ofSeconds(5)).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(2).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2)
                        .withRetryDelay(Duration.ofSeconds(8)).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add)
                        .withProgressObserver(progress -> {
                            if (progress.getStage() == MailSendProgressStage.WAITING_TO_RETRY) { retryWaiting.countDown(); }
                        }).build()).buildMailer()) {
            final var send = mailer.async().sendMail(email());
            assertThat(retryWaiting.await(10, SECONDS))
                    .as("first send reached backoff; terminal failure: %s", send.getCompletion().handle((value, failure) -> failure).getNow(null)).isTrue();
            final var competingSend = mailer.async().sendMail(email());
            try {
                assertThat(connectionHeld.await(5, SECONDS)).as("the competing provider invocation owns the only pooled connection").isTrue();
                assertThat(competingSend.getCompletion()).isNotDone();
                final Throwable failure = send.getCompletion().handle((value, cause) -> cause).get(15, SECONDS);
                assertThat(failure).isInstanceOf(BatchTransportException.class).hasMessageContaining("claim");
                assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CAPACITY);
                assertThat(state.invocations).hasValue(2);
                assertThat(outcomes).hasSize(1);
                final var receipt = outcomes.get(0).getSubmissionReceipt().orElseThrow();
                assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
                assertThat(((MailException) failure).getSubmissionReceipt()).containsSame(receipt);
                assertThat(outcomes.get(0).getFailure()).containsSame(failure);
                assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
            } finally {
                releaseConnection.countDown();
                assertThat(competingSend.getCompletion().get(10, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
            }
            assertThat(state.invocations).hasValue(2);
            assertThat(outcomes).hasSize(2);
        }
    }

    @Test
    void failedDirectProxyReconnectKeepsThePreviousRefusal() throws Exception {
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final CountDownLatch retryWaiting = new CountDownLatch(1);
        try (AuthenticatedSocksTestPeer proxy = new AuthenticatedSocksTestPeer(AuthenticatedSocksTestPeer.Protocol.SMTP, "451 retry later");
             Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", 2525).withTransportStrategy(TransportStrategy.SMTP)
                     .withProperty("mail.host", "localhost")
                     .withConnectionConfig(ConnectionConfig.builder().withConnectTimeout(Duration.ofSeconds(5))
                             .withReadTimeout(Duration.ofSeconds(5)).withSmtpClientHostname("localhost").build())
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                     .withProxyConfig(SocksProxyConfig.builder().withHost("127.0.0.1").withPort(proxy.port())
                             .withUsername("proxy-user").withPassword("proxy-secret").build())
                     .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2)
                             .withRetryDelay(Duration.ofSeconds(3)).build())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add)
                             .withProgressObserver(progress -> {
                                 if (progress.getStage() == MailSendProgressStage.WAITING_TO_RETRY) { retryWaiting.countDown(); }
                             }).build()).buildMailer()) {
            final var send = mailer.async().sendMail(email());
            assertThat(retryWaiting.await(10, SECONDS))
                    .as("first send reached backoff; terminal failure: %s", send.getCompletion().handle((value, failure) -> failure).getNow(null)).isTrue();
            assertThat(proxy.accepted()).isEqualTo(1);
            assertThat(proxy.authenticated()).isEqualTo(1);
            assertThat(proxy.messages()).isEqualTo(1);
            proxy.assertHealthy();
            proxy.stopAcceptingNewConnections();
            final Throwable failure = send.getCompletion().handle((value, cause) -> cause).get(10, SECONDS);
            assertThat(failure).isInstanceOf(MailException.class).hasStackTraceContaining("ConnectException");
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CONNECTION);
            assertThat(proxy.accepted()).isEqualTo(1);
            assertThat(proxy.messages()).isEqualTo(1);
            assertThat(outcomes).hasSize(1);
            final var receipt = outcomes.get(0).getSubmissionReceipt().orElseThrow();
            assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(((MailException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(1);
        }
    }
    @Test
    void unsupportedReplayPartialAndUncertainResultsNeverInvokeAgain() throws Exception {
        for (String scenario : new String[] { "unsupported replay", "partial acceptance", "uncertain acceptance", "permanent refusal" }) {
            final RetryProviderTransport.State state = new RetryProviderTransport.State();
            state.repeatable = !scenario.equals("unsupported replay");
            state.partial = scenario.equals("partial acceptance");
            state.uncertain = scenario.equals("uncertain acceptance");
            state.permanent = scenario.equals("permanent refusal");
            try (Mailer mailer = mailer(state, new CopyOnWriteArrayList<>())) {
                assertThatThrownBy(() -> mailer.sync().sendMail(email())).as(scenario).isInstanceOf(MailException.class);
                assertThat(state.invocations).as(scenario).hasValue(state.repeatable ? 1 : 0);
            }
        }
    }

    @Test
    void waitingCapacityFailuresPreserveTruthAndReleaseTheirPermits() throws Exception {
        final RetryProviderTransport.State state = new RetryProviderTransport.State();
        state.temporaryRefusals = Integer.MAX_VALUE;
        final Session session = RetryProviderTransport.session(state);
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer mailer = mail.mailerBuilder(session).withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).withExpireAfter(Duration.ofMillis(60000)).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofHours(1))
                        .withWaitingCapacity(1).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            final var first = mailer.async().sendMail(email());
            // Wait for the first execution to return its worker, not merely for the provider to record a refusal.
            mailer.getOperationalConfig().getExecutorService().submit(() -> { }).get(10, SECONDS);
            final var second = mailer.async().sendMail(email());
            final Throwable failure = second.getCompletion().handle((value, cause) -> cause).get(10, SECONDS);
            assertThat(failure).isInstanceOf(MailSubmissionException.class);
            assertThat(failure.getSuppressed()).anySatisfy(reason -> assertThat(reason).hasMessageContaining("waiting capacity"));
            assertThat(state.invocations).hasValue(2);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory().get(0).getRetryDelay()).isNull();
            first.requestCancellation();
            first.getCompletion().handle((value, cause) -> cause).get(5, SECONDS);
            final var third = mailer.async().sendMail(email());
            mailer.getOperationalConfig().getExecutorService().submit(() -> { }).get(10, SECONDS);
            assertThat(third.getCompletion()).isNotDone();
            third.requestCancellation();
            third.getCompletion().handle((value, cause) -> cause).get(5, SECONDS);
            assertThat(state.invocations).hasValue(3);
        }
    }
    @Test
    void acceptedOrRefusedSubmissionFollowedByCleanupFailureNeverReplays() throws Exception {
        if (ModuleLoader.batchModuleAvailable()) {
            // Healthy pool return is not socket closure. Exercise real close failures in a fresh JVM without the optional batch module.
            verifyDirectCleanupInFreshJvm();
            return;
        }
        for (boolean accepted : new boolean[] { true, false }) {
            final RetryProviderTransport.State state = new RetryProviderTransport.State();
            state.temporaryRefusals = accepted ? 0 : 10;
            state.failCleanup = true;
            final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
            try (Mailer mailer = mailer(state, outcomes)) {
                final Throwable failure = catchThrowable(() -> mailer.sync().sendMail(email()));
                assertThat(failure).isNotNull();
                assertThat(state.invocations).hasValue(1);
                assertThat(outcomes).hasSize(1);
                assertThat(outcomes.get(0).getFailure()).containsSame(failure);
                assertThat(outcomes.get(0).getSubmissionReceipt().orElseThrow().getStatus())
                        .isEqualTo(accepted ? MailSubmissionStatus.ACCEPTED : MailSubmissionStatus.REJECTED);
                assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmissionHistory().get(0).getRetryDelay()).isNull();
                if (!accepted) { assertThat(failure).isInstanceOf(MailSubmissionException.class); }
            }
        }
    }

    private void verifyDirectCleanupInFreshJvm() throws Exception {
        final String classpath = Arrays.stream(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))
                .split(Pattern.quote(File.pathSeparator)))
                .filter(path -> !path.replace('\\', '/').contains("/batch-module/") && !path.contains("batch-module-"))
                .collect(joining(File.pathSeparator));
        final Path output = Path.of("target", "756-direct-retry-provider.log");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, getClass().getName()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        assertThat(child.waitFor(25, SECONDS)).isTrue();
        assertThat(child.exitValue()).as(Files.readString(output)).isZero();
    }

    public static void main(final String[] args) throws Exception {
        final RetryProviderBoundaryContractTest contracts = new RetryProviderBoundaryContractTest();
        contracts.independentProviderFreezesOnceAndRetriesUsingStructuredEvidence();
        contracts.cancellationDuringAdapterSelectionStopsBeforeTheProviderAndKeepsAnyRefusal(true, false);
        contracts.acceptedOrRefusedSubmissionFollowedByCleanupFailureNeverReplays();
    }
}
