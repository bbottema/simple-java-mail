package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** A nested connection check can fail while an outer handoff still needs both owners to return. */
@Timeout(25)
class RetryEntryScopeTest {
    @Test
    void retryWorkProtectsItsOwnParticipantsUntilCleanupReturns() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var sender = participant(mail); var delegate = participant(mail); var unrelated = participant(mail)) {
            final var observations = new ArrayList<String>();
            final var operation = sender.operations().<String>begin(
                    result -> observations.add("report " + delegate.operations().isCurrentOperation()),
                    failure -> { throw new AssertionError(failure); });
            class Retry implements MailSendOperation.RetryingWork<String> {
                @Override public boolean retains(final MailSendOperations participant) {
                    return participant == delegate.operations();
                }
                @Override public MailSendOperation.RetryResult<String> execute() {
                    observations.add("execute " + testClose(delegate));
                    observations.add("unrelated " + afterReturn(unrelated));
                    return MailSendOperation.RetryResult.completed("sent");
                }
                @Override public void close() { observations.add("cleanup " + testClose(delegate)); }
                @Override public RuntimeException lastFailure() { return null; }
                @Override public void waiting() { throw new AssertionError(); }
                @Override public void resumed() { }
            }
            operation.executeSync(() -> operation.executeRetrying(new Retry()));
            assertThat(observations).containsExactly("execute guarded", "unrelated closed", "cleanup guarded", "report false");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void directConnectionCloseStillOwnsTheIntermediateMailer(final boolean batch) throws Exception {
        final var history = new ArrayList<String>();
        final var route = new RetainedScopeReplay(List.of(batch ? "batch" : "open", "first", "next", "finish"),
                false, (event, value) -> history.add(event + " " + value));
        route.closeFromProvider();
        assertThat(history).containsExactly("first C", "next C", "finish released");
    }

    @Test
    void closingARouteInsideItsHandoffStopsGuardingTheReleasedDelegates() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var a = participant(mail); var b = participant(mail); var c = participant(mail);
             var d = participant(mail); var unrelated = participant(mail)) {
            final var stages = List.of(a, b, c);
            // D is the peer selected from C's cluster. It has no entry in the governance list.
            try (var route = b.withDelegatedOperation(() -> c.withDelegatedOperation(() ->
                    d.withDelegatedOperation(() -> retained(a, stages, d))))) {
                final var released = new ArrayList<String>();
                b.operations().shutdown().thenRun(() -> released.add("B"));
                c.operations().shutdown().thenRun(() -> released.add("C"));
                d.operations().shutdown().thenRun(() -> released.add("D"));
                assertThat(released).isEmpty();
                route.executeWithinOwners(() -> {
                    assertThat(List.of(testClose(a), testClose(b), testClose(c), testClose(d))).containsOnly("guarded");
                    assertThat(afterReturn(unrelated)).isEqualTo("closed");
                    // Inline completion can release all delegates before the outer executor call returns.
                    try {
                        route.close();
                    } catch (MessagingException failure) {
                        throw new AssertionError(failure);
                    }
                    assertThat(released).containsExactly("D", "C", "B");
                    assertThat(List.of(b, c, d)).noneMatch(peer -> peer.operations().isCurrentOperation());
                    assertThat(testClose(a)).isEqualTo("guarded");
                    return null;
                });
                assertThat(a.operations().isCurrentOperation()).isFalse();
            }
        }
    }

    @Test
    void retainingAPartialRouteRollsBackOnlyTheAcquiredPrefix() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var a = participant(mail); var b = participant(mail); var c = participant(mail); var d = participant(mail)) {
            final var stages = List.of(a, b, c);
            final var failure = catchThrowable(() -> b.withDelegatedOperation(() ->
                    c.withDelegatedOperation(() -> retained(a, stages, d))));
            assertThat(failure).isInstanceOf(IllegalStateException.class).hasMessageContaining("retain");
            for (MailerImpl participant : List.of(b, c, d)) {
                assertThat(participant.operations().shutdown()).isCompleted();
            }
        }
    }

    private static MailerImpl participant(final SimpleJavaMail mail) {
        return (MailerImpl) mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
    }

    private static RoutedConnectionScope retained(final MailerImpl initiator, final List<MailerImpl> stages,
            final MailerImpl selected) {
        return new RoutedConnectionScope(initiator, selected, stages, MailSendDiagnosticsRecorder.unobserved()) { };
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void startupRetainsOnlyTheCurrentOwnersThroughANestedFailedCheck(final boolean probe) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var active = new AtomicReference<Mailer>();
        final var observations = new ArrayList<String>();
        final var checks = new ArrayList<String>();
        try (var relay = new RecordingSmtpServer();
             var sender = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
             var check = mail.mailerBuilder().withSMTPServer("localhost", relay.port(), "probe-user")
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                     .withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                     .withOAuth2AccessTokenProvider(() -> {
                         // A probe is independent. A test connection borrows through the real pool.
                         final String reason = probe ? "own shutdown" : "connection pool callback";
                         observations.add("nested sender " + testClose(sender, reason));
                         observations.add("nested check " + testClose(active.get(), reason));
                         throw new IllegalStateException("token source unavailable");
                     }).buildMailer()) {
            active.set(check);
            final var worker = (MailSendExecutor) sender.getOperationalConfig().getExecutorService();
            final var original = worker.getThreadFactory();
            worker.setThreadFactory(task -> {
                observations.add("startup sender " + testClose(sender));
                if (probe) {
                    checks.add(String.valueOf(check.sync().probe().withAuthentication().connection().getFailurePhase()));
                } else {
                    final var failure = catchThrowable(check.sync()::testConnection);
                    checks.add(failure == null ? "unexpected success" : "failed");
                }
                observations.add("returned sender " + testClose(sender));
                observations.add("returned check " + afterReturn(check));
                return original.newThread(task);
            });
            final var message = mail.emailBuilder().startingBlank().fixingMessageId("<nested@example.org>")
                    .from("sender@example.org")
                    .to("reader@example.org").withPlainText("invoice").buildEmail();
            ReplayBarrier.await(sender.async().sendMail(message).getCompletion(), "handoff after nested failure");
            assertThat(checks).containsExactly(probe ? SmtpConnectionPhase.AUTHENTICATION.name() : "failed");
            assertThat(observations).containsExactly("startup sender guarded", "nested sender guarded",
                    "nested check guarded", "returned sender guarded", "returned check closed");
            assertThat(afterReturn(sender)).isEqualTo("closed");
            assertThat(relay.connectionCount()).isZero();
        }
    }

    private static String afterReturn(final Mailer participant) {
        return catchThrowable(participant::close) == null ? "closed" : "guarded";
    }

    private static String testClose(final Mailer participant) {
        return testClose(participant, "own shutdown");
    }

    private static String testClose(final Mailer participant, final String reason) {
        // A missing guard must fail immediately without asking a thread to block on its own work.
        if (!((MailerImpl) participant).operations().isCurrentOperation()) {
            return "unguarded";
        }
        assertThatThrownBy(participant::close).isInstanceOf(IllegalStateException.class).hasMessageContaining(reason);
        return "guarded";
    }
}
