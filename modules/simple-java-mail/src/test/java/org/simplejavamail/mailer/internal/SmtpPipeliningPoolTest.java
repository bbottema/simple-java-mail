package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.EmailHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.SmtpConversation;

import java.time.Duration;

import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.PARTIALLY_ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.REJECTED;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.expectCommand;

@Timeout(25)
class SmtpPipeliningPoolTest {
    private static final String FIRST = "first@example.test";
    private static final String SECOND = "second@example.test";

    @ParameterizedTest(name = "pipelining={0}, SMTP rejection={1}")
    @CsvSource({"false, 550", "true, 550", "false, 421", "true, 421"})
    void replacesTheFailedConnectionAndReusesItsHealthyReplacement(final boolean pipelining, final int rejection) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) ->
                serveConnection(peer, connection, pipelining, rejection));
             Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                             .withSessionTimeout(Duration.ofSeconds(5)).build())
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1)
                             .withClaimTimeout(Duration.ofSeconds(5)).build())
                     .withProperty("mail.host", "localhost").withProperty("mail.smtp.pipelining", pipelining).buildMailer()) {
            final Email email = mail.emailBuilder().startingBlank().from("sender@example.test")
                    .withRecipients(EmailHelper.parsedRecipients(null, false, TO, FIRST, SECOND))
                    .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build())
                    .withSubject("Pool recovery").withPlainText("body").buildEmail();

            final MailSubmissionException failure = catchThrowableOfType(() -> mailer.sync().sendMail(email), MailSubmissionException.class);
            assertThat(failure).isNotNull();
            assertThat(failure.getStatus()).isEqualTo(rejection == 421 ? REJECTED : PARTIALLY_ACCEPTED);
            assertThat(server.messages()).hasSize(rejection == 421 ? 0 : 1);
            assertThat(server.connectionCount()).isOne();

            final MailSubmissionReceipt recovered = mailer.sync().sendMail(email);
            assertThat(recovered.getStatus()).isEqualTo(ACCEPTED);
            assertThat(recovered.getAcceptedRecipients()).containsExactly(FIRST, SECOND);
            assertThat(server.connectionCount()).as("replacement after the failed send").isEqualTo(2);

            assertThat(mailer.sync().sendMail(email).getStatus()).isEqualTo(ACCEPTED);
            assertThat(server.connectionCount()).as("reuse of the healthy replacement").isEqualTo(2);
            assertThat(server.messages()).hasSize(rejection == 421 ? 2 : 3);
        }
    }

    private static void serveConnection(final SmtpConversation peer, final RecordingSmtpServer.Connection connection,
                                        final boolean pipelining, final int rejection) throws Exception {
        connection.greet(peer, "250-localhost\r\n250 PIPELINING");
        expectCommand(peer, "MAIL FROM:<sender@example.test>");
        if (pipelining) {
            // Both the original and the replacement must send both recipients before the MAIL reply.
            connection.expect(peer, "RCPT TO:<" + FIRST + ">");
            connection.expect(peer, "RCPT TO:<" + SECOND + ">");
        }
        peer.reply("250 sender accepted");
        if (!pipelining) {
            connection.expect(peer, "RCPT TO:<" + FIRST + ">");
        }
        if (connection.number() == 1 && rejection == 421) {
            peer.reply("421 closing connection");
            return;
        }
        peer.reply("250 first recipient accepted");
        if (!pipelining) {
            connection.expect(peer, "RCPT TO:<" + SECOND + ">");
        }
        peer.reply(connection.number() == 1 ? "550 second recipient rejected" : "250 second recipient accepted");
        connection.expect(peer, "DATA");
        peer.reply("354 send message");
        connection.receiveMessage(peer);
        peer.reply("250 queued");
        // Keep the first peer available after a partial rejection so the pool decides which socket to reuse.
        connection.acceptMessages(peer, ignored -> {
            assertThat(connection.number()).as("physical connection reused for the next message").isEqualTo(2);
            return "250 queued";
        });
    }
}
