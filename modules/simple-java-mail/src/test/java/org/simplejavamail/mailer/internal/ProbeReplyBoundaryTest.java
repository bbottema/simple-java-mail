package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.SmtpTestTls;

import javax.net.SocketFactory;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.NOT_ATTEMPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.UNKNOWN;

/** An interruption during a pending reply can enter another SJM hook before the read returns. */
@Timeout(20)
class ProbeReplyBoundaryTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final FailoverPolicy POLICY = FailoverPolicy.builder().build();

    @ParameterizedTest
    @CsvSource({"RCPT,true,true,true,false", "RCPT,true,false,true,false", "RCPT,false,true,true,false", "RCPT,true,true,false,false",
            "QUIT,true,true,true,false", "QUIT,true,false,true,false", "QUIT,false,true,true,false", "QUIT,true,true,false,false",
            "RCPT,true,true,true,true", "QUIT,true,true,true,true"})
    void nestedCloseRetainsTheSignal(final String target, final boolean signal, final boolean clear, final boolean malformed,
            final boolean failQuit) throws Exception {
        final boolean recipients = target.equals("RCPT");
        final var pending = new PendingReply(recipients ? "RCPT TO:<two@example.org>" : target, clear);
        pending.failQuit = failQuit;
        try (var a = new RecordingSmtpServer((peer, ledger) -> {
            ledger.greet(peer, "250 localhost");
            if (recipients) {
                ledger.expect(peer, "MAIL FROM:<returns@example.org>");
                peer.reply("250 OK");
                ledger.expect(peer, "RCPT TO:<one@example.org>");
                peer.reply("250 OK");
            }
            ledger.expect(peer, pending.command);
            pending.release(signal);
            peer.reply(malformed ? "BAD malformed" : recipients ? "250 accepted" : "221 bye");
            // A malformed reply can cause Angus itself to close while still parsing the response.
            for (String command; (command = ledger.readCommand(peer)) != null;) {
                assertThat(command).isIn("QUIT", "RSET");
                peer.reply(command.equals("QUIT") ? "221 bye" : "250 reset");
            }
        }); var b = new RecordingSmtpServer();
             var next = builder(b.port()).buildMailer();
             var mailer = builder(a.port()).withProperties(pending.settings()).withFailoverMailer(next, POLICY).buildMailer()) {
            final var probe = mailer.sync().probe().withEnvelopeSender("returns@example.org").allRoutes();
            final MailRouteReport<?> report;
            final boolean restored;
            try {
                report = recipients ? probe.recipients(List.of(to("one"), to("two"), to("three"))) : probe.connection();
            } finally {
                restored = Thread.interrupted();
            }
            if (signal && clear && malformed) {
                assertThat(pending.cleared).isTrue();
            }
            assertThat(b.connectionCount()).as("visits to B").isEqualTo(signal ? 0 : 1);
            assertThat(report.isInterrupted()).isEqualTo(signal);
            assertThat(restored).isEqualTo(signal);
            assertThat(report.isSuccessful()).isFalse();
            assertThat(a.messages()).isEmpty();
            assertThat(b.messages()).isEmpty();
            if (recipients) {
                final var first = (SmtpRecipientProbeReport) report.getRoutes().get(0).getResult().orElseThrow();
                assertThat(first.getRecipientResults()).extracting(result -> result.getRcptStatus())
                        .containsExactly(ACCEPTED, malformed ? UNKNOWN : ACCEPTED, NOT_ATTEMPTED);
                assertThat(first.getConnectionReport().getFailurePhase()).isEqualTo(failQuit ? SmtpConnectionPhase.CLOSE : null);
            }
        }
    }

    private static Recipient to(final String name) {
        return MAIL.recipientBuilder().to(name + "@example.org");
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true", "false,false"})
    void nestedQuitRecordsReadAndPhysicalCloseFailures(final boolean failRead, final boolean failClose) throws Exception {
        final var pending = new PendingReply("MAIL FROM:<returns@example.org>", true);
        pending.failQuitRead = failRead;
        pending.failClose = failClose;
        try (var relay = new RecordingSmtpServer((peer, ledger) -> {
            ledger.greet(peer, "250 localhost");
            ledger.expect(peer, pending.command);
            pending.release(true);
            peer.reply("BAD malformed");
            ledger.expect(peer, "QUIT");
            if (!failRead) { peer.reply("221 bye"); }
            peer.expectClosed();
        }); var mailer = builder(relay.port()).withProperties(pending.settings()).buildMailer()) {
            final SmtpRecipientProbeReport result;
            final boolean restored;
            try {
                result = mailer.sync().probe().withEnvelopeSender("returns@example.org").recipients(List.of(to("one")));
            } finally {
                restored = Thread.interrupted();
            }
            assertThat(restored).isTrue();
            assertThat(pending.cleared).isTrue();
            assertThat(pending.isClosed()).isTrue();
            assertThat(result.getFailureDescription()).contains("MAIL FROM", "interrupted");
            assertThat(result.getConnectionReport().getFailurePhase()).isEqualTo(failRead || failClose ? SmtpConnectionPhase.CLOSE : null);
            assertThat(result.getConnectionReport().toString()).doesNotContain("private failure");
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void aLocalStopAfterPositiveStartTlsDoesNotBlameCertificates(final boolean signal, final boolean refused) throws Exception {
        final var pending = new PendingReply("STARTTLS", false);
        final Properties props = pending.settings();
        props.put("mail.smtp.ssl.socketFactory", SmtpTestTls.tlsContext(SmtpTestTls.testKeyStore()).getSocketFactory());
        try (var a = new RecordingSmtpServer((peer, ledger) -> {
            ledger.greet(peer, "250-localhost\r\n250 STARTTLS");
            ledger.expect(peer, "STARTTLS");
            pending.release(signal);
            peer.reply(refused ? "454 unavailable" : "220 proceed");
            if (signal || refused) {
                peer.expectClosed();
            } else {
                peer.upgradeToTls();
                ledger.expect(peer, "EHLO probe.example.test");
                peer.reply("250 localhost");
                peer.quit();
            }
        }); var b = new RecordingSmtpServer();
             var next = builder(b.port()).buildMailer();
             var first = builder(a.port()).withTransportStrategy(TransportStrategy.SMTP_TLS).withProperties(props)
                     .withFailoverMailer(next, POLICY).buildMailer()) {
            final var setup = checkSetup(first.sync().probe().allRoutes().connection(), b, signal, refused, SmtpConnectionPhase.STARTTLS);
            assertThat(setup.isStartTlsAttempted()).isTrue();
            assertThat(setup.isStartTlsCompleted()).isEqualTo(!signal && !refused);
            assertThat(setup.getAfterTls().isPresent()).isEqualTo(!signal && !refused);
            assertThat(setup.toString()).contains("STARTTLS: " + (refused ? "failed" : signal ? "not completed" : "completed"));
        }
    }

    @ParameterizedTest
    @CsvSource({"true,true,false", "false,true,false", "true,true,true", "false,true,true",
            "true,false,true", "false,false,true", "true,false,false", "false,false,false"})
    void aLocalStopBeforeLoginDoesNotBlameCredentials(final boolean sasl, final boolean signal, final boolean refused) throws Exception {
        final var pending = new PendingReply(refused ? "AUTH " : "EHLO ", false);
        final Properties props = pending.settings();
        props.setProperty("mail.smtp.auth.mechanisms", "PLAIN");
        props.setProperty("mail.smtp.sasl.mechanisms", "PLAIN");
        props.setProperty("mail.smtp.sasl.enable", Boolean.toString(sasl));
        final var login = new AtomicBoolean();
        try (var a = new RecordingSmtpServer((peer, ledger) -> {
            peer.reply("220 local");
            ledger.expect(peer, "EHLO probe.example.test");
            if (!refused) {
                pending.release(signal);
            }
            peer.reply("250-localhost\r\n250 AUTH PLAIN");
            final String next = peer.readLine();
            if (next != null) {
                login.set(next.startsWith("AUTH PLAIN "));
                assertThat(login).isTrue();
                if (refused) {
                    pending.release(signal);
                    peer.reply("535 declined");
                } else {
                    peer.reply("235 authenticated");
                    peer.quit();
                }
            }
        }); var b = new RecordingSmtpServer((peer, ledger) -> {
            ledger.greet(peer, "250-localhost\r\n250 AUTH PLAIN");
            assertThat(peer.readLine().startsWith("AUTH PLAIN ")).isTrue();
            peer.reply("235 authenticated");
            peer.quit();
        }); var next = builder(b.port()).buildMailer();
             var first = builder(a.port()).withProperties(props).withFailoverMailer(next, POLICY).buildMailer()) {
            final var setup = checkSetup(first.sync().probe().withAuthentication().allRoutes().connection(), b, signal, refused,
                    SmtpConnectionPhase.AUTHENTICATION);
            assertThat(login.get()).isEqualTo(refused || !signal);
            assertThat(setup.isAuthenticated()).isEqualTo(!signal && !refused);
            if (!login.get()) {
                assertThat(setup.getAuthenticationMechanism()).isNull();
            }
        }
    }

    private static SmtpConnectionReport checkSetup(final MailRouteReport<SmtpConnectionReport> report, final RecordingSmtpServer b,
            final boolean signal, final boolean refused, final SmtpConnectionPhase phase) {
        final boolean restored = Thread.interrupted();
        final var setup = report.getRoutes().get(0).getResult().orElseThrow();
        assertThat(b.connectionCount()).isEqualTo(signal ? 0 : 1);
        assertThat(report.isInterrupted()).isEqualTo(signal);
        assertThat(restored).isEqualTo(signal);
        assertThat(report.isSuccessful()).isEqualTo(!signal && !refused);
        assertThat(setup.getBeforeTls()).isPresent();
        assertThat(setup.getFailurePhase()).isEqualTo(refused ? phase : null);
        assertThat(setup.getWarnings().stream().filter(warning -> warning.contains("interrupted")).count())
                .isEqualTo(signal && refused ? 1 : 0);
        if (signal && !refused) {
            assertThat(setup.getFailureDescription()).contains("interrupted").doesNotContain("certificate", "credentials");
        }
        return setup;
    }

    private static MailerRegularBuilder<?> builder(final int port) {
        return MAIL.mailerBuilder().withSMTPServer("localhost", port, "synthetic", "synthetic")
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withSessionTimeout(Duration.ofSeconds(5)).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
    }

    private static final class PendingReply extends Socket {
        private final Thread caller = Thread.currentThread();
        private final CountDownLatch reading = new CountDownLatch(1);
        private final String command;
        private final boolean clearOnQuit;
        private boolean failQuit;
        private boolean failQuitRead;
        private boolean quitWritten;
        private boolean failClose;
        private boolean armed;
        private boolean cleared;

        private PendingReply(final String command, final boolean clearOnQuit) {
            this.command = command;
            this.clearOnQuit = clearOnQuit;
        }

        private Properties settings() throws IOException {
            final var factory = mock(SocketFactory.class);
            when(factory.createSocket()).thenReturn(this);
            final var props = new Properties();
            props.put("mail.smtp.socketFactory", factory);
            props.put("mail.smtp.socketFactory.fallback", "false");
            return props;
        }

        private void release(final boolean interrupt) {
            ReplayBarrier.await(reading, "pending " + command);
            if (interrupt) {
                caller.interrupt();
            }
        }

        @Override public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override public int read(final byte[] bytes, final int offset, final int length) throws IOException {
                    if (quitWritten && failQuitRead) { throw new IOException("private failure reading QUIT"); }
                    if (armed) {
                        reading.countDown();
                    }
                    return super.read(bytes, offset, length);
                }
            };
        }

        @Override public OutputStream getOutputStream() throws IOException {
            return new FilterOutputStream(super.getOutputStream()) {
                @Override public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                    final String prefix = new String(bytes, offset, Math.min(length, command.length()), US_ASCII);
                    armed |= prefix.equals(command);
                    if (clearOnQuit && reading.getCount() == 0 && new String(bytes, offset, Math.min(length, 4), US_ASCII).equals("QUIT")) {
                        quitWritten = true;
                        cleared |= Thread.interrupted();
                        if (failQuit) {
                            throw new IOException("cleanup failed");
                        }
                    }
                    out.write(bytes, offset, length);
                }
            };
        }

        @Override public void close() throws IOException {
            super.close();
            if (failClose) { throw new IOException("private failure on close"); }
        }
    }
}
