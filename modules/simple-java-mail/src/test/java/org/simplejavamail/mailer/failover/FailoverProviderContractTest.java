package org.simplejavamail.mailer.failover;

import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.net.ConnectException;
import java.security.cert.CertificateException;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.*;

/** Supplemental SPI fault tests: these do not claim to be real SMTP/TLS server tests. */
@Timeout(30)
class FailoverProviderContractTest {

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover(final boolean observed, final boolean cleanupFails) throws Exception {
        final FailoverTestProvider.State state = new FailoverTestProvider.State();
        state.connectionFailure = new MessagingException("fixture connection refused", new ConnectException("fixture refusal"));
        state.cleanupFailure = cleanupFails ? new MessagingException("fixture disposal failed") : null;
        final CountDownLatch cleanupStarted = new CountDownLatch(1);
        final CountDownLatch finishCleanup = new CountDownLatch(1);
        state.beforeClose = () -> {
            cleanupStarted.countDown();
            try {
                await(finishCleanup);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        };
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer alternative = builder(secondary.port()).buildMailer()) {
            final var configured = FailoverTestProvider.builder(state).withFailoverMailer(alternative, policy());
            if (observed) {
                configured.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
            }
            try (Mailer initiating = configured.buildMailer()) {
                try {
                    final var sending = initiating.async().sendMail(email());
                    await(cleanupStarted);
                    sending.requestCancellation();
                    finishCleanup.countDown();
                    final Throwable completionFailure = catchThrowable(() -> sending.getCompletion().get(10, SECONDS));
                    assertThat(completionFailure).isNotNull();
                    final Throwable failure = completionFailure.getCause();
                    assertThat(failure).isInstanceOf(MailSendCancelledException.class);
                    final List<Throwable> retainedCauses = Stream.iterate(failure, Objects::nonNull, Throwable::getCause).collect(Collectors.toList());
                    assertThat(retainedCauses).contains(state.connectionFailure);
                    final List<Throwable> suppressed = retainedCauses.stream().flatMap(cause -> Arrays.stream(cause.getSuppressed()))
                            .collect(Collectors.toList());
                    if (cleanupFails) {
                        assertThat(suppressed).contains(state.cleanupFailure);
                    } else {
                        assertThat(suppressed).isEmpty();
                    }
                    assertThat(state.connections).hasValue(1);
                    assertThat(state.closes).hasValue(1);
                    assertThat(state.invocations).hasValue(0);
                    assertThat(secondary.connectionCount()).isZero();
                    if (observed) {
                        assertThat(outcomes).hasSize(1);
                        assertThat(outcomes.get(0).getFailure()).containsSame(failure);
                        assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
                    }
                } finally {
                    finishCleanup.countDown();
                    state.beforeClose = () -> { };
                    state.cleanupFailure = null;
                }
            }
        }
    }

    @Test
    void providerPreflightFailureCannotBeReinterpretedAsAConnectionOutage() throws Exception {
        final FailoverTestProvider.State state = new FailoverTestProvider.State();
        state.submissionFailure = new MessagingException("provider preflight failed", new ConnectException("nested connection-looking cause"));
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = FailoverTestProvider.builder(state).withFailoverMailer(selected, policy())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            final Throwable failure = catchThrowable(() -> initiating.sync().sendMail(email()));
            assertThat(failure).isInstanceOf(MailSubmissionException.class).hasCause(state.submissionFailure);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(((MailSubmissionException) failure).getSubmissionReceipt().orElseThrow());
            assertThat(state.invocations).hasValue(1);
            assertThat(secondary.connectionCount()).isZero();
        }
    }

    @Test
    void unknownSetupEvidenceStopsEvenWithSecurityOptIns() throws Exception {
        final FailoverTestProvider.State state = new FailoverTestProvider.State();
        state.connectionFailure = new MessagingException("opaque setup failure");
        try (RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = FailoverTestProvider.builder(state).withFailoverMailer(selected,
                     FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).withFailoverOnCertificateVerificationFailure(true).build())
                     .buildMailer()) {
            assertThat(catchThrowable(() -> initiating.sync().sendMail(email()))).isInstanceOf(MailException.class);
            assertThat(state.invocations).hasValue(0);
            assertThat(secondary.connectionCount()).isZero();
        }
    }

    @ParameterizedTest
    // The real TLS contract covers all four flag combinations. The provider case keeps both conflicting flags.
    @CsvSource({"false,true", "true,false"})
    void certificateEvidenceUsesOnlyItsOwnPermission(final boolean allowCertificate, final boolean allowAuthentication) throws Exception {
        final FailoverTestProvider.State state = new FailoverTestProvider.State();
        state.connectionFailure = new MessagingException("certificate verification failed", new CertificateException("expired"));
        try (RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = FailoverTestProvider.builder(state).withFailoverMailer(selected, FailoverPolicy.builder()
                     .withFailoverOnAuthenticationFailure(allowAuthentication).withFailoverOnCertificateVerificationFailure(allowCertificate).build())
                     .buildMailer()) {
            assertThat(catchThrowable(() -> initiating.sync().sendMail(email())) == null).isEqualTo(allowCertificate);
            assertThat(state.invocations).hasValue(0);
            assertThat(secondary.messages()).hasSize(allowCertificate ? 1 : 0);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void anUnreportedProviderFailureSettlesBothViewsAndNeverReplays(final boolean async, final boolean routed) throws Exception {
        final var state = new FailoverTestProvider.State();
        final var standby = new FailoverTestProvider.State();
        final IOException lost = new IOException("lost final reply");
        state.beforeSend = () -> escape(lost);
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final Mailer other = FailoverTestProvider.builder(standby).buildMailer();
        final var builder = FailoverTestProvider.builder(state)
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
        if (routed) {
            builder.withFailoverMailer(other, policy());
        }
        final Mailer sender = builder.buildMailer();
        try {
            final Throwable failure;
            if (async) {
                final var submission = sender.async().sendMail(email());
                failure = catchThrowable(() -> submission.getCompletion().get(3, SECONDS)).getCause();
                assertThat(submission.getOutcome().get(3, SECONDS).getFailure()).containsSame(failure);
            } else {
                failure = catchThrowable(() -> sender.sync().sendMail(email()));
            }
            assertThat(failure).isInstanceOf(MailException.class).hasCause(lost);
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.SUBMISSION);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
            assertThat(state.invocations).hasValue(1);
            assertThat(standby.connections).hasValue(0);
            state.beforeSend = () -> { };
            sender.sync().sendMail(email());
            assertThat(state.connections).hasValue(2);
        } finally {
            // A broken candidate can strand a worker, so keep both waits bounded.
            final var closing = sender.closeAsync();
            final var closingOther = other.closeAsync();
            closing.get(3, SECONDS);
            closingOther.get(3, SECONDS);
        }
    }

    @Test
    void cancellationBeforeAnUnexpectedProviderExitStillWins() throws Exception {
        final var state = new FailoverTestProvider.State();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final IOException lost = new IOException("provider stopped");
        state.beforeSend = () -> {
            entered.countDown();
            try {
                await(resume);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            escape(lost);
        };
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final var sender = FailoverTestProvider.builder(state)
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer();
        try {
            final var handle = sender.async().sendMail(email());
            try {
                assertThat(entered.await(3, SECONDS)).isTrue();
                handle.requestCancellation();
            } finally {
                resume.countDown();
            }
            final var failure = handle.getCompletion().handle((value, error) -> error).get(5, SECONDS);
            assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasRootCause(lost);
            assertThat(handle.getOutcome().get(3, SECONDS).getFailure()).containsSame(failure);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
            assertThat(state.invocations).hasValue(1);
        } finally {
            sender.closeAsync().get(5, SECONDS);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void aCaughtUndeclaredFailureDisqualifiesThePinnedConnection(final boolean routed, final boolean cleanupFails) throws Exception {
        final var state = new FailoverTestProvider.State();
        final IOException lost = new IOException("lost final reply");
        final MessagingException disposal = new MessagingException("failed disposal");
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final var other = FailoverTestProvider.builder(new FailoverTestProvider.State()).buildMailer();
        final var builder = FailoverTestProvider.builder(state)
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
        if (routed) {
            builder.withFailoverMailer(other, policy());
        }
        final var sender = builder.buildMailer();
        try {
            final Throwable scope = catchThrowable(() -> sender.withOpenConnection(open -> {
                state.beforeSend = () -> escape(lost);
                final Throwable failure = catchThrowable(() -> open.sendMail(email()));
                state.beforeSend = () -> { };
                assertThat(failure).isInstanceOf(MailException.class).hasCause(lost);
                final Throwable refused = catchThrowable(() -> open.sendMail(email()));
                assertThat(refused).isInstanceOf(MailException.class);
                assertThat(((MailException) refused).getKind()).isEqualTo(MailFailureKind.CONNECTION);
                assertThat(outcomes).hasSize(2);
                assertThat(outcomes.get(0).getFailure()).containsSame(failure);
                assertThat(outcomes.get(1).getFailure()).containsSame(refused);
                if (cleanupFails) {
                    state.cleanupFailure = disposal;
                }
            }));
            state.cleanupFailure = null;
            if (cleanupFails) {
                assertThat(scope).isInstanceOf(MailException.class).hasRootCause(disposal);
                assertThat(((MailException) scope).getKind()).isEqualTo(MailFailureKind.CLEANUP);
                assertThat(((MailException) scope).getSubmissionReceipt()).isEmpty();
            } else {
                assertThat(scope).isNull();
            }
            assertThat(state.invocations).hasValue(1);
            sender.sync().sendMail(email());
            assertThat(state.connections).hasValue(2);
        } finally {
            state.cleanupFailure = null;
            final var closing = sender.closeAsync();
            final var closingOther = other.closeAsync();
            closing.get(3, SECONDS);
            closingOther.get(3, SECONDS);
        }
    }

    @lombok.SneakyThrows
    private static void escape(final IOException failure) {
        throw failure;
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "false,true"})
    void sharedDisposalKeepsSubmissionAndCallbackFailuresSeparate(final boolean callbackFails, final boolean batch) throws Exception {
        final var state = new FailoverTestProvider.State();
        final MessagingException disposal = new MessagingException("failed disposal");
        final CompletionException callback = new CompletionException(new IOException("application work"));
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer other = FailoverTestProvider.builder(new FailoverTestProvider.State()).buildMailer();
             Mailer sender = FailoverTestProvider.builder(state).withFailoverMailer(other, policy())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            state.beforeSend = () -> {
                state.submissionFailure = new MessagingException("submission failed");
                state.cleanupFailure = disposal;
            };
            final Throwable reported;
            try {
                if (batch) {
                    reported = catchThrowable(() -> sender.sync().sendMailsInSimpleBatch(List.of(email(), email())));
                } else {
                    reported = catchThrowable(() -> sender.withOpenConnection(open -> {
                        catchThrowable(() -> open.sendMail(email()));
                        if (callbackFails) {
                            throw callback;
                        }
                    }));
                }
            } finally {
                state.cleanupFailure = null;
            }
            assertThat(outcomes).hasSize(1);
            final Throwable submissionFailure = outcomes.get(0).getFailure().orElseThrow();
            assertThat(submissionFailure).isInstanceOf(MailSubmissionException.class);
            assertThat(state.invocations).hasValue(1);
            final Throwable cleanup;
            if (batch || callbackFails) {
                assertThat(reported).isSameAs(batch ? submissionFailure : callback);
                assertThat(reported.getSuppressed()).hasSize(1);
                cleanup = reported.getSuppressed()[0];
            } else {
                cleanup = reported;
            }
            assertThat(cleanup).isInstanceOf(MailException.class).hasRootCause(disposal);
            assertThat(((MailException) cleanup).getKind()).isEqualTo(MailFailureKind.CLEANUP);
            assertThat(((MailException) cleanup).getSubmissionReceipt()).isEmpty();
        }
    }

    @Test
    void caughtCallbackSubmissionFailureDoesNotHideScopeCleanupFailure() throws Exception {
        final FailoverTestProvider.State state = new FailoverTestProvider.State();
        state.submissionFailure = new MessagingException("submission failed");
        state.cleanupFailure = new MessagingException("scope cleanup failed");
        final AtomicReference<Throwable> caughtSubmission = new AtomicReference<>();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer mailer = FailoverTestProvider.builder(state).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            try {
                final Throwable scopeFailure = catchThrowable(() -> mailer.withOpenConnection(sender ->
                        caughtSubmission.set(catchThrowable(() -> sender.sendMail(email())))));
                assertThat(scopeFailure).hasRootCause(state.cleanupFailure);
                assertThat(caughtSubmission.get()).isInstanceOf(MailSubmissionException.class);
                assertThat(outcomes).hasSize(1);
                assertThat(outcomes.get(0).getFailure()).containsSame(caughtSubmission.get());
            } finally {
                state.cleanupFailure = null;
            }
        }
    }

    @Test
    void customMailerIsInvokedOnceAndLoggingOnlyDoesNotConnect() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final IllegalStateException callbackFailure = new IllegalStateException("external service failed");
        final CustomMailer custom = new CustomMailer() {
            @Override
            public void testConnection(final OperationalConfig configuration, final Session session) {
                throw new AssertionError("not a connection probe");
            }

            @Override
            public void sendMessage(final OperationalConfig configuration, final Session session, final Email email, final MimeMessage message) {
                calls.incrementAndGet();
                throw callbackFailure;
            }
        };
        try (RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer selected = builder(secondary.port()).buildMailer();
             Mailer invoking = builder(secondary.port()).withCustomMailer(custom).withFailoverMailer(selected, policy())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer();
             Mailer loggingOnly = builder(secondary.port()).withTransportModeLoggingOnly(true).withFailoverMailer(selected, policy()).buildMailer()) {
            final Throwable failure = catchThrowable(() -> invoking.sync().sendMail(email()));
            assertThat(failure).isSameAs(callbackFailure);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(calls).hasValue(1);
            loggingOnly.sync().sendMail(email());
            assertThat(secondary.connectionCount()).isZero();
        }
    }
}
