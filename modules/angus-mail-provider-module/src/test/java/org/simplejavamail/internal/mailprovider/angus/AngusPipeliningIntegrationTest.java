package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.Address;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.spi.ContentRequirement;
import org.simplejavamail.api.mailer.spi.DeliveryEnvelope;
import org.simplejavamail.api.mailer.spi.DeliveryRecipient;
import org.simplejavamail.api.mailer.spi.MailTransportResult;
import org.simplejavamail.api.mailer.spi.PreparedMail;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption.*;

class AngusPipeliningIntegrationTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callerOwnsTheTimeoutExecutorOnBothBackends(final boolean pipelining) throws Exception {
        final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);
        scheduler.setRemoveOnCancelPolicy(true);
        try (Peer peer = new Peer(pipelining)) {
            final Session session = session(pipelining);
            session.getProperties().setProperty("mail.smtp.writetimeout", "5000");
            session.getProperties().put("mail.smtp.executor.writetimeout", scheduler);
            try (ManagedAngusTransport transport = new ManagedAngusTransport(session, null)) {
                transport.connect("127.0.0.1", peer.listener.getLocalPort(), null, null);
                assertThat(scheduler.getPoolSize()).isEqualTo(pipelining ? 0 : 1);
                assertThat(scheduler.getQueue()).isEmpty();
            }
            peer.exchange.get(7, TimeUnit.SECONDS);
            assertThat(scheduler.isShutdown()).isFalse();
            assertThat(scheduler.submit(() -> "still caller-owned").get(5, TimeUnit.SECONDS)).isEqualTo("still caller-owned");
        } finally {
            scheduler.shutdownNow();
            assertThat(scheduler.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void preservesOrderedRecipientRepliesSizeAndReceiptsOnAReusedConnection(final boolean pipelining) throws Exception {
        try (Peer peer = new Peer(pipelining)) {
            final Session session = session(pipelining);
            try (ManagedAngusTransport transport = new ManagedAngusTransport(session, null)) {
                transport.connect("127.0.0.1", peer.listener.getLocalPort(), null, null);
                for (int attempt = 0; attempt < 2; attempt++) {
                    final MimeMessage message = new MimeMessage(session);
                    message.setFrom("sender@example.test");
                    message.setText("same content on both paths");
                    message.saveChanges();
                    final Address[] recipients = {new InternetAddress("same@example.test"),
                            new InternetAddress("later@example.test"), new InternetAddress("same@example.test")};
                    final PreparedMail mail = PreparedMail.builder().withMimeMessage(message).withRecipients(recipients)
                            .withContentRequirement(ContentRequirement.NORMAL)
                            .withDeliveryEnvelope(DeliveryEnvelope.builder().withRecipientOptions(List.of(
                                    new DeliveryRecipient("same@example.test", List.of(NEVER)),
                                    new DeliveryRecipient("later@example.test", List.of(FAILURE)),
                                    new DeliveryRecipient("same@example.test", List.of(SUCCESS)))).build()).build();
                    final MailTransportResult result = new AngusMailTransportAdapter().sendMessage(transport, mail);
                    assertThat(result.getStatus()).isEqualTo(MailSubmissionStatus.PARTIALLY_ACCEPTED);
                    assertThat(transport.getRecipientResponses()).extracting(response -> response == null ? null : response.getReturnCode())
                            .containsExactly(250, 450, 250);
                    assertThat(result.getSmtpResponse()).hasValueSatisfying(response -> assertThat(response.getReturnCode()).isEqualTo(250));
                    assertThat(result.getMessageSize()).isPositive();
                    assertThat(transport.wasCommitPossible()).isTrue();
                    assertThat(transport.isConnected()).isTrue();
                }
            }
            peer.exchange.get(7, TimeUnit.SECONDS);
            assertThat(peer.mailCommands).hasSize(2).allSatisfy(command -> assertThat(command).contains(" SIZE="));
            assertThat(peer.recipientCommands).hasSize(6);
            for (int offset : new int[]{0, 3}) {
                assertThat(peer.recipientCommands.get(offset)).contains("NOTIFY=NEVER");
                assertThat(peer.recipientCommands.get(offset + 1)).contains("NOTIFY=FAILURE");
                assertThat(peer.recipientCommands.get(offset + 2)).contains("NOTIFY=SUCCESS");
            }
        }
    }

    @Test
    void resetDoesNotBecomeAReplyForTheNextCapturedRecipient() throws Exception {
        try (Peer peer = new Peer(true, true)) {
            final Session session = session(true);
            // Cross the byte limit after capturing RCPT, before the count limit can flush the group.
            session.getProperties().setProperty("mail.smtp.mailextension", "X-TEST=" + "x".repeat(32000));
            final Address[] recipients = new Address[33];
            for (int index = 0; index < recipients.length; index++) {
                recipients[index] = new InternetAddress("recipient" + index + "@example.test");
            }
            final MimeMessage message = new MimeMessage(session);
            message.setFrom("sender@example.test");
            message.setText("healthy reuse after sender rejection");
            message.saveChanges();
            final PreparedMail mail = PreparedMail.builder().withMimeMessage(message).withRecipients(recipients)
                    .withDeliveryEnvelope(DeliveryEnvelope.builder().build()).withContentRequirement(ContentRequirement.NORMAL).build();
            int writtenBeforeReset;
            try (ManagedAngusTransport transport = new ManagedAngusTransport(session, null)) {
                transport.connect("127.0.0.1", peer.listener.getLocalPort(), null, null);
                final AngusMailTransportAdapter adapter = new AngusMailTransportAdapter();
                final MailTransportResult rejected = adapter.sendMessage(transport, mail);
                assertThat(rejected.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
                assertThat(rejected.getSmtpResponse()).hasValueSatisfying(response -> assertThat(response.getReturnCode()).isEqualTo(550));
                final List<org.simplejavamail.api.mailer.SmtpServerResponse> responses = transport.getRecipientResponses();
                assertThat(responses.size()).isBetween(1, 30);
                writtenBeforeReset = responses.size() - 1;
                assertThat(responses.get(writtenBeforeReset)).as("captured but unwritten recipient").isNull();
                assertThat(transport.wasCommitPossible()).isFalse();
                assertThat(transport.isConnected()).isTrue();

                assertThat(adapter.sendMessage(transport, mail).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
                assertThat(transport.getRecipientResponses()).hasSize(33).allSatisfy(response ->
                        assertThat(response.getReturnCode()).isEqualTo(250));
                assertThat(transport.getFinalResponse().getReturnCode()).isEqualTo(250);
            }
            peer.exchange.get(7, TimeUnit.SECONDS);
            assertThat(peer.resets).isEqualTo(1);
            assertThat(peer.recipientCommands).hasSize(writtenBeforeReset + 33);
        }
    }

    private static Session session(final boolean pipelining) {
        final Properties properties = new Properties();
        properties.setProperty("mail.smtp.pipelining", Boolean.toString(pipelining));
        properties.setProperty("mail.smtp.timeout", "5000");
        properties.setProperty("mail.smtp.connectiontimeout", "5000");
        properties.setProperty("mail.smtp.localhost", "integration.example.test");
        properties.setProperty("mail.smtp.sendpartial", "true");
        properties.setProperty("mail.smtp.socketFactory.fallback", "false");
        properties.put("mail.smtp.socketFactory", new AngusSocketFactory(properties, "mail.smtp"));
        return Session.getInstance(properties);
    }

    private static final class Peer implements AutoCloseable {
        final ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        final AtomicReference<Socket> connection = new AtomicReference<>();
        final List<String> mailCommands = new ArrayList<>();
        final List<String> recipientCommands = new ArrayList<>();
        final Future<?> exchange;
        int resets;

        Peer(final boolean pipelining) throws Exception {
            this(pipelining, false);
        }

        Peer(final boolean pipelining, final boolean rejectFirstSender) throws Exception {
            listener.setSoTimeout(7000);
            exchange = worker.submit(() -> {
                try (Socket socket = listener.accept();
                     BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                     PrintWriter output = new PrintWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.US_ASCII))) {
                    connection.set(socket);
                    socket.setSoTimeout(7000);
                    reply(output, "220 test peer");
                    boolean content = false;
                    boolean rejectedSender = false;
                    int recipient = 0;
                    String line;
                    while ((line = input.readLine()) != null) {
                        if (content) {
                            if (line.equals(".")) { content = false; reply(output, "250 2.0.0 queued"); }
                        } else if (line.startsWith("EHLO ")) {
                            reply(output, "250-test peer\r\n250-PIPELINING\r\n250-SIZE 1000000\r\n250 DSN");
                        } else if (line.startsWith("MAIL FROM:")) {
                            mailCommands.add(line);
                            recipient = 0;
                            rejectedSender = rejectFirstSender && mailCommands.size() == 1;
                            if (rejectFirstSender) { reply(output, rejectedSender ? "550 5.1.0 sender rejected" : "250 2.1.0 sender"); }
                            else if (!pipelining) { reply(output, "250 2.1.0 sender"); }
                        } else if (line.startsWith("RCPT TO:")) {
                            recipientCommands.add(line);
                            recipient++;
                            if (rejectFirstSender) { reply(output, rejectedSender ? "503 5.5.1 sender rejected" : "250 2.1.5 accepted"); }
                            else if (pipelining) {
                                if (recipient == 3) { reply(output, "250 2.1.0 sender\r\n250 2.1.5 first\r\n450 4.2.0 later\r\n250 2.1.5 third"); }
                            } else { reply(output, recipient == 2 ? "450 4.2.0 later" : "250 2.1.5 accepted"); }
                        } else if (line.equals("RSET")) { resets++; reply(output, "250 reset"); }
                        else if (line.equals("DATA")) { content = true; reply(output, "354 continue"); }
                        else if (line.equals("QUIT")) { reply(output, "221 bye"); return; }
                        else { reply(output, "250 ok"); }
                    }
                } catch (Exception failure) { throw new AssertionError(failure); }
            });
        }

        private static void reply(final PrintWriter output, final String text) {
            output.print(text + "\r\n");
            output.flush();
        }

        @Override
        public void close() throws Exception {
            try {
                final Socket socket = connection.get();
                if (socket != null) { socket.close(); }
            } finally {
                listener.close();
                worker.shutdownNow();
                assertThat(worker.awaitTermination(7, TimeUnit.SECONDS)).isTrue();
            }
        }
    }
}
