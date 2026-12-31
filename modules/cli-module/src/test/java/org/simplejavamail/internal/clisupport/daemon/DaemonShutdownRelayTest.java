package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.subethamail.smtp.RejectException;
import org.subethamail.smtp.server.SMTPServer;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.value;

/** The daemon admits commands. The Mailer decides whether a refused SMTP submission can be tried again. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DaemonShutdownRelayTest {
    @TempDir Path stateRoot;

    @Test
    void stopDrainsBothProbesWaitingOnOneCachedMailer() throws Exception {
        try (var relay = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             var daemon = new DaemonServerFixture(stateRoot, null, () -> {});
             var first = probe(daemon, relay)) {
            relay.setSoTimeout(10000);
            try (var greeting = relay.accept(); var second = probe(daemon, relay)) {
                daemon.awaitStatus(status -> value(status, "mailers") == 1 && value(status, "activeMailerLeases") == 2);
                assertThat(daemon.stop().category()).isEqualTo(CliExitCode.SUCCESS);
                finishProbe(greeting);
                assertThat(first.await().category()).isEqualTo(CliExitCode.SUCCESS);
                try (var next = relay.accept()) {
                    finishProbe(next);
                }
                assertThat(second.await().category()).isEqualTo(CliExitCode.SUCCESS);
            }
            assertThat(daemon.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
        }
    }

    private static DaemonServerFixture.PendingReply probe(final DaemonServerFixture daemon, final ServerSocket relay) throws Exception {
        final var arguments = List.of("probe", "--mailer:withSMTPServer", "127.0.0.1", Integer.toString(relay.getLocalPort()),
                "--mailer:withTransportStrategy", "SMTP", "--mailer:withOpportunisticTLS", "false",
                "--mailer:withConnectionPoolCoreSize", "0", "--mailer:withSmtpClientHostname", "localhost");
        final var request = new DaemonRequest(DaemonOperation.EXECUTE, daemon.discovery.sessionId(), UUID.randomUUID(),
                Instant.now(), daemon.workingDirectory, arguments);
        return daemon.open(request, daemon.discovery.authenticationSecret());
    }

    private static void finishProbe(final Socket connection) throws Exception {
        connection.setSoTimeout(5000);
        final var reader = new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.US_ASCII));
        final var writer = new PrintWriter(connection.getOutputStream(), true, StandardCharsets.US_ASCII);
        writer.printf("220 localhost\r\n");
        assertThat(reader.readLine()).isEqualTo("EHLO localhost");
        writer.printf("250 localhost\r\n");
        assertThat(reader.readLine()).isEqualTo("QUIT");
        writer.printf("221 bye\r\n");
    }

    @Test
    void lostReplyAndDuplicateStillSubmitOnce() throws Exception {
        sendWhileStopping(false);
    }

    @Test
    void temporaryRefusalRetriesWithinOneCommand() throws Exception {
        sendWhileStopping(true);
    }

    private void sendWhileStopping(final boolean refuseFirst) throws Exception {
        final AtomicInteger commands = new AtomicInteger();
        final AtomicInteger attempts = new AtomicInteger();
        final AtomicInteger accepted = new AtomicInteger();
        final CountDownLatch uploaded = new CountDownLatch(1);
        final CountDownLatch answer = new CountDownLatch(1);
        final SMTPServer relay = SMTPServer.port(0).bindAddress(InetAddress.getByName("127.0.0.1"))
                .hostName("localhost").messageHandler((context, from, to, bytes) -> {
                    final int attempt = attempts.incrementAndGet();
                    uploaded.countDown();
                    try {
                        if (!answer.await(20, TimeUnit.SECONDS)) { throw new AssertionError("Missing SMTP response"); }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    if (refuseFirst && attempt == 1) { throw new RejectException(451, "Try again"); }
                    accepted.incrementAndGet();
                }).build();
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        final var message = mail.emailBuilder().startingBlank().from("sender@example.test").to("to@example.test")
                .withSubject("One command").withPlainText("An observer may disconnect.").buildEmail();
        final var policy = MailSendRetryPolicy.builder();
        if (refuseFirst) { policy.withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(5)); }
        else { policy.clearRetrySchedule(); }

        relay.start();
        try (Mailer mailer = mail.mailerBuilder().withSMTPServer("127.0.0.1", relay.getPortAllocated())
                .withTransportStrategy(TransportStrategy.SMTP).withProperty("mail.host", "localhost")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("client.example.test")
                        .withSessionTimeout(Duration.ofSeconds(25)).build())
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withMailSendRetryPolicy(policy.build()).buildMailer();
             DaemonServerFixture daemon = new DaemonServerFixture(stateRoot, request -> {
                 commands.incrementAndGet();
                 mailer.sync().sendMail(message);
                 return CliExecutionResult.success("Sent", "");
             }, answer::countDown)) {
            final UUID id = UUID.randomUUID();
            try (var original = daemon.execute(id, "send")) {
                assertThat(uploaded.await(15, TimeUnit.SECONDS)).isTrue();
            }
            try (var first = daemon.execute(id, "send"); var second = daemon.execute(id, "send")) {
                daemon.awaitStatus(status -> value(status, "activeReplies") == 3);
                assertThat(daemon.stop().category()).isEqualTo(CliExitCode.SUCCESS);
                answer.countDown();
                assertThat(first.await().category()).isEqualTo(CliExitCode.SUCCESS);
                assertThat(second.await().category()).isEqualTo(CliExitCode.SUCCESS);
            }
            assertThat(daemon.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
            assertThat(commands).hasValue(1);
            assertThat(attempts).hasValue(refuseFirst ? 2 : 1);
            assertThat(accepted).hasValue(1);
        } finally {
            answer.countDown();
            relay.stop();
        }
    }
}
