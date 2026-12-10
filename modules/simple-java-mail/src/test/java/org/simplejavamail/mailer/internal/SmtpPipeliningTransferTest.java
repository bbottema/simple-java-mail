package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.SmtpConversation;

import java.io.ByteArrayOutputStream;
import java.time.Duration;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.REJECTED;

@Timeout(25)
class SmtpPipeliningTransferTest {
    private static final String FIRST = "first@example.test";
    private static final String SECOND = "second@example.test";
    private static final byte[] MESSAGE = ("From: sender@example.test\r\nTo: " + FIRST + ", " + SECOND + "\r\n"
            + "Message-ID: <transfer@example.test>\r\nSubject: Transfer choice\r\nContent-Type: text/plain\r\n"
            + "\r\nmessage body\r\n.leading dot\r\n").getBytes(US_ASCII);

    private enum Transfer { DATA, BDAT, NONE }

    @ParameterizedTest(name = "allowed={0}, PIPELINING={1}, CHUNKING={2}, chunksize={3}: {4}")
    @CsvSource({"true, true, true, 64, BDAT", "false, true, true, 64, BDAT", "true, false, true, 64, BDAT",
            "true, true, false, 64, DATA", "true, true, true, 0, DATA", "true, true, true, 64, NONE"})
    void transferChoiceRemainsIndependentOfPipelining(final boolean enabled, final boolean pipelining, final boolean chunking,
                                                      final int chunkSize, final Transfer expected) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250-localhost\r\n" + (pipelining ? "250-PIPELINING\r\n" : "")
                    + (chunking ? "250 CHUNKING" : "250 HELP"));
            receiveEnvelope(peer, connection, enabled && pipelining, expected == Transfer.NONE);
            receiveBody(peer, connection, expected);
            connection.acceptMessages(peer);
        }); Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpPipelining(enabled).withSmtpClientHostname("probe.example.test")
                        .withSessionTimeout(Duration.ofSeconds(5)).build())
                .withProperty("mail.host", "localhost").withProperty("mail.smtp.chunksize", chunkSize).buildMailer()) {
            final Email email = mail.emailBuilder().startingFromExactEml(MESSAGE).withEnvelopeSender("sender@example.test")
                    .withEnvelopeRecipients(FIRST, SECOND).buildEmail();
            if (expected == Transfer.NONE) {
                final MailSubmissionException failure = catchThrowableOfType(() -> mailer.sync().sendMail(email), MailSubmissionException.class);
                assertThat(failure).isNotNull();
                assertThat(failure.getStatus()).isEqualTo(REJECTED);
                assertThat(server.commands()).contains("RSET").noneMatch(command -> command.equals("DATA") || command.startsWith("BDAT "));
            } else {
                final var receipt = mailer.sync().sendMail(email);
                assertThat(receipt.getStatus()).isEqualTo(ACCEPTED);
                assertThat(receipt.getAcceptedRecipients()).containsExactly(FIRST, SECOND);
                if (expected == Transfer.DATA) {
                    assertThat(server.messages()).hasSize(1);
                    assertThat(server.messages().get(0)).isEqualTo(MESSAGE);
                }
            }
        }
    }

    private static void receiveEnvelope(final SmtpConversation peer, final RecordingSmtpServer.Connection connection,
                                        final boolean pipelined, final boolean rejectLastRecipient) throws Exception {
        connection.expect(peer, "MAIL FROM:<sender@example.test>");
        if (pipelined) {
            connection.expect(peer, "RCPT TO:<" + FIRST + ">");
            connection.expect(peer, "RCPT TO:<" + SECOND + ">");
        }
        peer.reply("250 sender accepted");
        if (!pipelined) {
            connection.expect(peer, "RCPT TO:<" + FIRST + ">");
        }
        peer.reply("250 first recipient accepted");
        if (!pipelined) {
            connection.expect(peer, "RCPT TO:<" + SECOND + ">");
        }
        peer.reply(rejectLastRecipient ? "550 second recipient rejected" : "250 second recipient accepted");
    }

    private static void receiveBody(final SmtpConversation peer, final RecordingSmtpServer.Connection connection,
                                    final Transfer expected) throws Exception {
        switch (expected) {
            case NONE:
                // No DATA or BDAT may have followed the pipelined envelope before the rejection was processed.
                connection.expect(peer, "RSET");
                peer.reply("250 reset");
                break;
            case DATA:
                connection.expect(peer, "DATA");
                peer.reply("354 send message");
                connection.receiveMessage(peer);
                peer.reply("250 queued");
                break;
            case BDAT:
                final ByteArrayOutputStream received = new ByteArrayOutputStream();
                boolean last;
                do {
                    final String chunk = connection.readCommand(peer);
                    assertThat(chunk).matches("BDAT [0-9]+( LAST)?");
                    received.write(peer.readOctets(Integer.parseInt(chunk.split(" ")[1])));
                    last = chunk.endsWith(" LAST");
                    peer.reply(last ? "250 queued" : "250 chunk accepted");
                } while (!last);
                assertThat(received.toByteArray()).isEqualTo(MESSAGE);
                break;
        }
    }
}
