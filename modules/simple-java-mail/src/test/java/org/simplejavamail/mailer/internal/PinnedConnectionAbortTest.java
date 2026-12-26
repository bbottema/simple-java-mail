package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.OutputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

@Timeout(30)
class PinnedConnectionAbortTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final CountDownLatch disconnected = new CountDownLatch(1);
    private final AtomicBoolean readAcceptance = new AtomicBoolean();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void acceptingTheFirstEmailDoesNotCertifyTheConnectionForTheNextBorrower(final boolean retries) throws Exception {
        final List<MailSendOutcome> results = new ArrayList<>();
        final var message = mail.emailBuilder().startingBlank().fixingMessageId("<control@example.test>")
                .from("sender@example.test").to("recipient@example.test").withPlainText("fixture").buildEmail();
        try (var primary = relayReportingDisconnect();
             var secondary = new RecordingSmtpServer();
             var alternative = builder(secondary).buildMailer();
             var sender = builder(primary)
                     .withDebugConfig(SessionDebugConfig.builder().withEnabled(true).withPrinter(pauseAfterAcceptance()).build())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(results::add).build())
                     .withFailoverMailer(alternative, FailoverPolicy.builder().build())
                     .withMailSendRetryPolicy(retries ? MailSendRetryPolicy.builder().withMaximumAttempts(2)
                             .withRetryDelay(Duration.ofMillis(25)).build() : MailSendRetryPolicy.builder().build())
                     .withMailSendTimeout(Duration.ofSeconds(3)).buildMailer()) {
            sender.withOpenConnection(open -> {
                final var receipt = open.sendMail(message);
                assertThat(readAcceptance).isTrue();
                assertThat(disconnected.getCount()).isZero();
                assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
                assertThat(results.get(0).getSubmissionReceipt()).containsSame(receipt);
            });
            sender.sync().sendMail(message);
            sender.sync().sendMail(message);
            assertThat(results).hasSize(3);
            // An attempted reconnect on an aborted transport could record an outage, then skip the healthy primary.
            assertThat(secondary.messages()).isEmpty();
            assertThat(primary.messages()).hasSize(3);
            assertThat(primary.connectionCount()).isEqualTo(2);
            for (var result : results.subList(1, 3)) {
                assertThat(result.getDiagnostics().orElseThrow().getConnectionHistory()).singleElement().satisfies(step -> {
                    assertThat(step.isConnectionAcquired()).isTrue();
                    assertThat(step.getSmtpPort()).isEqualTo(primary.port());
                });
            }
        }
    }

    private RecordingSmtpServer relayReportingDisconnect() throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer);
            if (connection.number() == 1) {
                disconnected.countDown();
            }
        });
    }

    private PrintStream pauseAfterAcceptance() {
        // Hold the final 250 in Angus until the relay sees EOF. This fixes the order of the race without sleeping.
        return new PrintStream(OutputStream.nullOutputStream()) {
            @Override public void println(final String line) {
                if (line != null && line.contains("250 queued") && readAcceptance.compareAndSet(false, true)) {
                    ReplayBarrier.await(disconnected, "deadline closed the accepted connection");
                }
            }
        };
    }

    private MailerRegularBuilder<?> builder(final RecordingSmtpServer relay) {
        return mail.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withMaxSize(1).withCoreSize(0)
                        .withExpireAfter(Duration.ZERO).build());
    }
}
