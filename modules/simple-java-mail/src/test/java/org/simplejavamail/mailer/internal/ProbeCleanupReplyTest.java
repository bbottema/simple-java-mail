package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.SmtpTestTls;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.NOT_ATTEMPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.UNKNOWN;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Angus can call close while it is still parsing a malformed MAIL, RCPT or RSET reply. */
@Timeout(20)
class ProbeCleanupReplyTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final List<Recipient> ADDRESSES = List.of(MAIL.recipientBuilder().to("one@example.org"),
            MAIL.recipientBuilder().to("two@example.org"), MAIL.recipientBuilder().to("three@example.org"));
    private static final List<String> EXCHANGE = List.of("EHLO probe.example.test", "MAIL FROM:<returns@example.org>",
            "RCPT TO:<one@example.org>", "RCPT TO:<two@example.org>", "RCPT TO:<three@example.org>", "RSET");

    enum Outstanding {
        SENDER(1), SECOND_RECIPIENT(3), RESET(5);
        final int index;
        Outstanding(final int index) { this.index = index; }
    }

    static Stream<Arguments> exchanges() {
        final var trials = Stream.<Arguments>builder();
        for (boolean async : new boolean[]{true, false}) {
            for (Outstanding command : Outstanding.values()) {
                for (String malformed : List.of("?", "BAD")) {
                    trials.add(Arguments.of(command, malformed, async, false, 221));
                    trials.add(Arguments.of(command, malformed, async, false, 500));
                    trials.add(Arguments.of(command, malformed, async, false, 0));
                    trials.add(Arguments.of(command, malformed, async, true, 0));
                }
            }
        }
        return trials.build();
    }

    @ParameterizedTest
    @MethodSource("exchanges")
    void theQuitReplyIsIndependentOfTheUnfinishedCommand(final Outstanding command, final String malformed,
            final boolean async, final boolean implicitTls, final int quit) throws Exception {
        final var eof = new AtomicBoolean();
        final var relay = new RecordingSmtpServer((peer, ledger) -> {
            if (implicitTls) { peer.upgradeToTls(); }
            ledger.greet(peer, "250 localhost");
            for (int step = 1; step <= command.index; step++) {
                ledger.expect(peer, EXCHANGE.get(step));
                peer.reply(step == command.index ? malformed : "250 accepted");
            }
            ledger.expect(peer, "QUIT");
            if (quit != 0) { peer.reply(quit + " private-quit-text"); }
            peer.expectClosed();
            eof.set(true);
        });
        final SmtpRecipientProbeReport result;
        try (relay; var mailer = builder(relay.port(), implicitTls)
                .withProperty(implicitTls ? "mail.smtps.quitwait" : "mail.smtp.quitwait", Boolean.toString(quit != 0))
                .buildMailer()) {
            result = async
                    ? await(mailer.async().probe().withEnvelopeSender("returns@example.org").recipients(ADDRESSES), "recipient check")
                    : mailer.sync().probe().withEnvelopeSender("returns@example.org").recipients(ADDRESSES);
        }
        // An async result can arrive before the peer reads EOF. Inspect its final ledger only after the join.
        final var expected = new ArrayList<>(EXCHANGE.subList(0, command.index + 1));
        expected.add("QUIT");
        assertThat(relay.commands()).containsExactlyElementsOf(expected);
        assertThat(relay.connectionCount()).isOne();
        assertThat(relay.messages()).isEmpty();
        assertThat(eof).isTrue();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getResetResponse()).isEmpty();
        assertThat(result.getSenderResponse().isPresent()).isEqualTo(command != Outstanding.SENDER);
        final var statuses = assertThat(result.getRecipientResults()).extracting(answer -> answer.getRcptStatus());
        if (command == Outstanding.SENDER) {
            statuses.containsExactly(NOT_ATTEMPTED, NOT_ATTEMPTED, NOT_ATTEMPTED);
            assertThat(result.getFailureDescription()).contains("MAIL FROM");
        } else if (command == Outstanding.SECOND_RECIPIENT) {
            statuses.containsExactly(ACCEPTED, UNKNOWN, NOT_ATTEMPTED);
            assertThat(result.getFailureDescription()).contains("recipient exchange");
        } else {
            statuses.containsExactly(ACCEPTED, ACCEPTED, ACCEPTED);
            assertThat(result.getFailureDescription()).contains("RSET");
        }
        final var connection = result.getConnectionReport();
        assertThat(connection.getFailurePhase()).isEqualTo(quit == 500 ? SmtpConnectionPhase.CLOSE : null);
        assertThat(connection.isSuccessful()).isEqualTo(quit != 500);
        assertThat(connection.getWarnings()).isEmpty();
        assertThat(connection.toString()).doesNotContain("private-quit-text");
    }

    @ParameterizedTest
    @ValueSource(ints = {221, 500})
    void aGreetingRefusalStaysPrimaryWhenAngusQuitsDuringSetup(final int quit) throws Exception {
        try (var relay = new RecordingSmtpServer((peer, ledger) -> {
            peer.reply("421 no service");
            ledger.expect(peer, "QUIT");
            peer.reply(quit + " private-quit-text");
            peer.expectClosed();
        }); var mailer = builder(relay.port(), false).withProperty("mail.smtp.quitonsessionreject", "true").buildMailer()) {
            final var connection = mailer.sync().probe().connection();
            assertThat(connection.isSuccessful()).isFalse();
            assertThat(connection.getFailurePhase()).isEqualTo(SmtpConnectionPhase.GREETING);
            assertThat(connection.getGreeting()).startsWith("421");
            assertThat(connection.getWarnings()).hasSize(quit == 500 ? 1 : 0);
            assertThat(connection.toString()).doesNotContain("private-quit-text");
        }
    }

    @Test
    void aStoppedGreetingDoesNotStartOptionalQuitOrHideTheRefusal() throws Exception {
        final Thread caller = Thread.currentThread();
        final var relay = new RecordingSmtpServer((peer, ledger) -> {
            ReplayBarrier.awaitState(() -> Arrays.stream(caller.getStackTrace()).anyMatch(frame ->
                    frame.getMethodName().equals("readServerResponse") && frame.getClassName().endsWith(".AngusProbeTransport")),
                    "waiting for greeting");
            caller.interrupt();
            peer.reply("421 no service");
            if (ledger.readCommand(peer) != null) { peer.reply("221 bye"); }
        });
        try (relay; var mailer = builder(relay.port(), false).withProperty("mail.smtp.quitonsessionreject", "true").buildMailer()) {
            final SmtpConnectionReport result;
            final boolean restored;
            try {
                result = mailer.sync().probe().connection();
            } finally {
                restored = Thread.interrupted();
            }
            assertThat(restored).isTrue();
            assertThat(relay.commands()).isEmpty();
            assertThat(result.getFailurePhase()).isEqualTo(SmtpConnectionPhase.GREETING);
            assertThat(result.getWarnings()).singleElement().asString().contains("interrupted");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {421, 550, 500})
    void aStopAtDestinationReturnRetainsAnEarlierProblem(final int refusal) throws Exception {
        final Thread caller = Thread.currentThread();
        final var release = new AtomicReference<MailSendOperations>();
        try (var relay = new RecordingSmtpServer((peer, ledger) -> {
            if (refusal != 421) {
                ledger.greet(peer, "250 localhost");
                ledger.expect(peer, EXCHANGE.get(1));
                if (refusal == 550) {
                    peer.reply("550 sender refused");
                } else {
                    peer.reply("250 sender");
                    ledger.expect(peer, EXCHANGE.get(2));
                    peer.reply("250 accepted");
                    ledger.expect(peer, "RSET");
                    peer.reply("250 reset");
                }
                ledger.expect(peer, "QUIT");
            }
            final var scope = release.get();
            synchronized (scope) {
                peer.reply(refusal == 421 ? "421 no service" : refusal == 500 ? "500 declined" : "221 bye");
                ReplayBarrier.awaitMonitor(caller, scope, MailSendOperations.class, "finished");
                caller.interrupt();
            }
            peer.expectClosed();
        }); var mailer = (MailerImpl) builder(relay.port(), false).buildMailer()) {
            release.set(mailer.operations());
            final SmtpRecipientProbeReport result;
            final boolean restored;
            try {
                result = mailer.sync().probe().withEnvelopeSender("returns@example.org").recipients(ADDRESSES.subList(0, 1));
            } finally {
                restored = Thread.interrupted();
            }
            assertThat(restored).isTrue();
            assertThat(result.isSuccessful()).isFalse();
            final var setup = result.getConnectionReport();
            assertThat(result.isInterrupted()).isTrue();
            assertThat(setup.isInterrupted()).as("stop first observed at destination return").isFalse();
            if (refusal == 550) {
                assertThat(setup.isSuccessful()).isTrue();
                assertThat(result.getFailureDescription()).contains("MAIL FROM");
            } else {
                assertThat(setup.getFailurePhase()).isEqualTo(refusal == 421 ? SmtpConnectionPhase.GREETING : SmtpConnectionPhase.CLOSE);
                assertThat(result.getFailureDescription()).contains(setup.getFailureDescription());
            }
            assertThat(result.getFailureDescription()).containsOnlyOnce("interrupted");
        }
    }

    private static MailerRegularBuilder<?> builder(final int port, final boolean implicitTls) throws Exception {
        final var builder = MAIL.mailerBuilder().withSMTPServer("localhost", port)
                .withTransportStrategy(implicitTls ? TransportStrategy.SMTPS : TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withSessionTimeout(Duration.ofSeconds(5)).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
        if (implicitTls) {
            builder.withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(
                    SmtpTestTls.tlsContext(SmtpTestTls.testTrustStoreWithSystemRoots()).getSocketFactory()).build());
        }
        return builder;
    }
}
