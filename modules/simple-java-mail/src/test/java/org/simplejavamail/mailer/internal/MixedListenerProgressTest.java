package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mockConstruction;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Both outboxes have work. Each shared inspection gets to run while the one connection is occupied. */
@Timeout(45)
@SuppressWarnings("try")
class MixedListenerProgressTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().from("sender@example.test")
            .to("reader@example.test").withPlainText("fixture").buildEmail();
    private final LinkedBlockingQueue<Runnable> inspections = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<MailSubmission> submissions = new LinkedBlockingQueue<>();
    private final Semaphore dataReceived = new Semaphore(0);
    private final Semaphore replies = new Semaphore(0);
    private final List<String> turns = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void neitherOutboxCanTakeEveryOpening(final boolean zeroWait) throws Exception {
        try (var server = relay(); var sender = mailer(server.port(), zeroWait)) {
            try (var workers = captureInspections();
                 var orders = sender.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(grant -> send("Orders", grant)).register();
                 var bulk = sender.capacity().listener().onAdmissionGranted(grant -> send("Bulk", grant)).register()) {
                for (int i = 0; i < 12; i++) {
                    sendOne(sender);
                }
                assertThat(turns.subList(0, 6)).contains("Orders", "Bulk");
                assertThat(turns.subList(6, 12)).contains("Orders", "Bulk");
                assertThat(server.messages()).hasSize(12);
                assertThat(server.connectionCount()).isOne();
            } finally {
                replies.release(12);
            }
        }
    }

    private PullResult send(final String name, final AdmissionGrant grant) {
        turns.add(name);
        submissions.add(grant.sendMail(email));
        return PullResult.CONTINUE;
    }

    private void sendOne(final Mailer sender) throws Exception {
        awaitState(sender.capacity()::hasAsyncCapacity, "send worker available");
        assertThat(sender.capacity().hasPoolCapacity()).isTrue();
        for (int pass = 0; pass < 12 && submissions.isEmpty(); pass++) {
            final Runnable next = inspections.poll(8, SECONDS);
            assertThat(next).as("inspection for the next opening").isNotNull();
            next.run();
        }
        final MailSubmission submission = submissions.remove();
        assertThat(dataReceived.tryAcquire(8, SECONDS)).as("relay has the message").isTrue();
        assertThat(sender.capacity().hasPoolCapacity()).isFalse();
        // Drain every submitted inspection before letting the relay return the connection.
        for (int pass = 0; pass < 12 && !inspections.isEmpty(); pass++) {
            inspections.remove().run();
        }
        assertThat(inspections).isEmpty();
        assertThat(submissions).isEmpty();
        replies.release();
        assertThat(await(submission.getCompletion(), "relay accepted the message").isFullyAcceptedForSubmission()).isTrue();
    }

    private AutoCloseable captureInspections() {
        return mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                doAnswer(call -> {
                    inspections.add(call.getArgument(0));
                    return null;
                }).when(executor).execute(any(Runnable.class)));
    }

    private RecordingSmtpServer relay() throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, ignored -> {
                dataReceived.release();
                try {
                    assertThat(replies.tryAcquire(12, SECONDS)).as("allow the final reply").isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
                return "250 queued";
            });
        });
    }

    private Mailer mailer(final int port, final boolean zeroWait) {
        return mail.mailerBuilder().withSMTPServer("localhost", port).withTransportStrategy(TransportStrategy.SMTP)
                .withProperty("mail.host", "localhost")
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1)
                        .withExpireAfter(Duration.ofMinutes(1)).withClaimTimeout(zeroWait ? Duration.ZERO : Duration.ofSeconds(4)).build())
                .buildMailer();
    }
}
