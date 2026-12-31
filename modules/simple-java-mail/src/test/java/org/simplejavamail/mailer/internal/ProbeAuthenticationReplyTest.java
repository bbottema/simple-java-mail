package org.simplejavamail.mailer.internal;

import jakarta.mail.Authenticator;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpProbe;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.mailprovider.angus.AngusSmtpConnectionProbeAdapter;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.SmtpConversation;
import testutil.smtp.SmtpTestTls;

import java.time.Duration;
import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A later Jakarta Mail password callback cannot erase a reply that already settled the login. */
@Timeout(25)
class ProbeAuthenticationReplyTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final Email INVOICE = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();

    enum Reply {
        REFUSED(535), TEMPORARY(454), ACCEPTED(235), CHALLENGE(334), UPGRADE(530), BEFORE_AUTH(0);
        final int code;
        Reply(final int code) { this.code = code; }
    }

    static Stream<Arguments> reports() {
        final var trials = Stream.<Arguments>builder();
        for (boolean async : new boolean[]{false, true}) {
            for (boolean recipients : new boolean[]{false, true}) {
                for (boolean allRoutes : new boolean[]{false, true}) {
                    trials.add(Arguments.of(Reply.REFUSED, async, recipients, allRoutes, true));
                    trials.add(Arguments.of(Reply.REFUSED, async, recipients, allRoutes, false));
                }
                trials.add(Arguments.of(Reply.ACCEPTED, async, recipients, true, true));
            }
        }
        trials.add(Arguments.of(Reply.TEMPORARY, false, false, false, true));
        trials.add(Arguments.of(Reply.TEMPORARY, true, true, true, true));
        trials.add(Arguments.of(Reply.ACCEPTED, false, true, true, false));
        trials.add(Arguments.of(Reply.CHALLENGE, true, false, false, true));
        trials.add(Arguments.of(Reply.UPGRADE, false, false, true, true));
        trials.add(Arguments.of(Reply.BEFORE_AUTH, true, true, true, true));
        return trials.build();
    }

    @ParameterizedTest
    @MethodSource("reports")
    void theReplyAndTheWorkerStopAreIndependent(final Reply reply, final boolean async, final boolean recipients,
            final boolean allRoutes, final boolean interrupt) throws Exception {
        final var worker = new Worker();
        final var tokens = new AtomicInteger();
        final var logins = new AtomicInteger();
        final boolean refused = reply == Reply.REFUSED || reply == Reply.TEMPORARY;
        final boolean accepted = reply == Reply.ACCEPTED;
        try (var a = new RecordingSmtpServer((peer, ledger) -> {
            peer.greet("250-localhost\r\n250 STARTTLS");
            peer.expect("STARTTLS");
            peer.reply("220 proceed");
            peer.upgradeToTls();
            peer.expect("EHLO probe.example.test");
            if (reply == Reply.BEFORE_AUTH) {
                worker.interruptRead();
                peer.reply("250-localhost\r\n250 AUTH XOAUTH2");
                peer.expectClosed();
                return;
            }
            peer.reply("250-localhost\r\n250 AUTH XOAUTH2");
            expectLogin(peer, "XOAUTH2");
            logins.incrementAndGet();
            if (interrupt) {
                worker.interruptRead();
            }
            peer.reply(reply.code + " private-server-text");
            if (accepted) {
                ledger.acceptMessages(peer);
            } else {
                peer.expectClosed();
            }
        }); var b = new RecordingSmtpServer((peer, ledger) -> {
            peer.greet("250-localhost\r\n250 AUTH PLAIN");
            expectLogin(peer, "PLAIN");
            peer.reply("235 logged in");
            ledger.acceptMessages(peer);
        }); var next = builder(b.port()).withSMTPServer("localhost", b.port(), "demo", "synthetic")
                .withTransportStrategy(TransportStrategy.SMTP).buildMailer();
             var first = builder(a.port()).withFailoverMailer(next, FailoverPolicy.builder().build())
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(worker).build())
                     .withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                     .withOAuth2AccessTokenProvider(() -> { tokens.incrementAndGet(); return "synthetic-token"; })
                     .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(
                             SmtpTestTls.tlsContext(SmtpTestTls.testTrustStoreWithSystemRoots()).getSocketFactory()).build())
                     .buildMailer()) {
            final Object result = worker.check(first, async, recipients, allRoutes);
            assertThat(await(worker.returned, "probe worker returned")).isEqualTo(interrupt);
            assertThat(tokens).hasValue(1);
            assertThat(logins).hasValue(reply == Reply.BEFORE_AUTH ? 0 : 1);
            assertThat(a.connectionCount()).isOne();
            assertThat(b.connectionCount()).isEqualTo(allRoutes && !interrupt ? 1 : 0);
            assertThat(a.messages()).isEmpty();
            assertThat(b.messages()).isEmpty();
            final boolean successful = accepted && !interrupt;
            final Object single;
            if (allRoutes) {
                final var routes = (MailRouteReport<?>) result;
                assertThat(routes.isInterrupted()).isEqualTo(interrupt);
                assertThat(routes.isSuccessful()).isEqualTo(successful);
                assertThat(routes.getRoutes().get(1).getResult().isPresent()).isEqualTo(!interrupt);
                single = routes.getRoutes().get(0).getResult().orElseThrow();
            } else {
                single = result;
            }
            final SmtpConnectionReport connection;
            if (recipients) {
                final var report = (SmtpRecipientProbeReport) single;
                assertThat(report.isInterrupted()).as("recipient check").isEqualTo(interrupt);
                assertThat(report.isSuccessful()).isEqualTo(successful);
                assertThat(report.getRecipientResults()).extracting(answer -> answer.getRcptStatus())
                        .containsExactly(successful ? SmtpRecipientStatus.ACCEPTED : SmtpRecipientStatus.NOT_ATTEMPTED);
                connection = report.getConnectionReport();
            } else {
                connection = (SmtpConnectionReport) single;
            }
            // The final 235 can complete setup while the enclosing check still has recipients to inspect.
            assertThat(connection.isInterrupted()).as("connection check").isEqualTo(interrupt && !(recipients && accepted));
            assertThat(connection.isSuccessful()).isEqualTo(successful || recipients && accepted);
            assertThat(connection.isAuthenticated()).isEqualTo(accepted);
            assertThat(connection.getAuthenticationMechanism()).isEqualTo(reply == Reply.BEFORE_AUTH ? null : "XOAUTH2");
            assertThat(connection.getFailurePhase()).isEqualTo(refused ? SmtpConnectionPhase.AUTHENTICATION : null);
            if (refused) {
                assertThat(connection.getFailureDescription()).contains("Authentication did not complete");
            }
            assertThat(connection.toString()).doesNotContain("private-server-text", "synthetic-token", "AUTH XOAUTH2 ");
            assertThat(single.toString().split("interrupted", -1)).hasSize(interrupt ? 2 : 1);
        } finally {
            worker.shutdownNow();
            ReplayBarrier.awaitTermination(worker);
        }
    }

    @Test
    void aSuccessfulProviderRetrySupersedesTheFirstRefusal() throws Exception {
        final var callbacks = new AtomicInteger();
        try (var relay = new RecordingSmtpServer((peer, ledger) -> {
            peer.greet("250-localhost\r\n250 AUTH PLAIN");
            expectLogin(peer, "PLAIN");
            if (ledger.number() == 1) {
                peer.reply("535 declined");
                peer.expectClosed();
            } else {
                peer.reply("235 welcome");
                peer.quit();
            }
        })) {
            final var properties = new Properties();
            properties.setProperty("mail.transport.protocol", "smtp");
            properties.setProperty("mail.smtp.localhost", "probe.example.test");
            properties.setProperty("mail.smtp.auth", "true");
            final var session = Session.getInstance(properties, new Authenticator() {
                @Override protected PasswordAuthentication getPasswordAuthentication() {
                    callbacks.incrementAndGet();
                    return new PasswordAuthentication("demo", "replacement");
                }
            });
            final var connection = new AngusSmtpConnectionProbeAdapter().probe(session, true,
                    transport -> transport.connect("localhost", relay.port(), "demo", "initial"));
            assertThat(callbacks).hasValue(1);
            assertThat(relay.connectionCount()).isEqualTo(2);
            assertThat(connection.isSuccessful()).isTrue();
            assertThat(connection.getFailurePhase()).isNull();
            assertThat(connection.isAuthenticated()).isTrue();
            assertThat(connection.getWarnings()).singleElement().asString().contains("retried connection setup");
        }
    }

    private static void expectLogin(final SmtpConversation peer, final String mechanism) throws Exception {
        // Keep the command and its initial response out of the command ledger and failure messages.
        final String command = peer.readLine();
        assertThat(command != null && command.startsWith("AUTH " + mechanism + " ")).as("initial login").isTrue();
    }

    private static MailerRegularBuilder<?> builder(final int port) {
        return MAIL.mailerBuilder().withSMTPServer("localhost", port, "demo")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withSessionTimeout(Duration.ofSeconds(5)).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
    }

    private static final class Worker extends ThreadPoolExecutor {
        private final CompletableFuture<Boolean> returned = new CompletableFuture<>();
        private volatile Thread owner;

        Worker() { super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>()); }

        @Override protected void beforeExecute(final Thread thread, final Runnable task) { owner = thread; }

        @Override protected void afterExecute(final Runnable task, final Throwable failure) {
            returned.complete(Thread.currentThread().isInterrupted());
        }

        void interruptRead() throws InterruptedException {
            ReplayBarrier.awaitState(() -> Arrays.stream(owner.getStackTrace()).anyMatch(frame ->
                    frame.getMethodName().equals("readServerResponse") && frame.getClassName().endsWith(".AngusProbeTransport")),
                    "waiting for the held reply");
            owner.interrupt();
        }

        Object check(final Mailer mailer, final boolean async, final boolean recipients, final boolean allRoutes) throws Exception {
            if (async) {
                final var request = mailer.async().probe().withAuthentication();
                final SmtpProbe<? extends CompletableFuture<?>, ? extends CompletableFuture<?>> probe = allRoutes ? request.allRoutes() : request;
                final CompletableFuture<?> pending = recipients ? probe.recipients(INVOICE) : probe.connection();
                return await(pending, "async probe");
            }
            owner = Thread.currentThread();
            try {
                final var request = mailer.sync().probe().withAuthentication();
                final SmtpProbe<?, ?> probe = allRoutes ? request.allRoutes() : request;
                return recipients ? probe.recipients(INVOICE) : probe.connection();
            } finally {
                returned.complete(Thread.interrupted());
            }
        }
    }
}
