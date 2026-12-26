package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.modules.BatchModule;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Delay the shared read until Bulk occupies the one SMTP connection. The real dispatcher chooses the next offer. */
@Timeout(30)
@SuppressWarnings("try")
class MixedListenerReplayTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final LinkedBlockingQueue<Runnable> inspections = new LinkedBlockingQueue<>();
    private final ArrayDeque<String> outboxes = new ArrayDeque<>();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final CountDownLatch received = new CountDownLatch(1);
    private final CountDownLatch reply = new CountDownLatch(1);
    private MailSubmission sending;
    private boolean entered;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(MixedListenerReplayTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " unsupported grant configuration");
        scenario.checkConfiguration(Map.of("places", 1, "connections", 1),
                Map.of("Fault", "none", "Outside", false, "Stall", false), constants);
        require(List.of("start hold read release publish offer run", "start hold read publish release offer run",
                "start hold read publish release offer lose run", "start hold read publish release offer restrict run")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported grant schedule");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try (var smtp = relay();
             var fallback = sender(smtp.port(), null);
             var owner = sender(smtp.port(), fallback)) {
            final boolean releaseDuringRead = scenario.inputs.indexOf("release") < scenario.inputs.indexOf("publish");
            final var observed = releaseDuringRead ? delayBusyReply(owner, replay) : owner;
            try (var dispatcher = new CapacityDispatcher(observed)) {
                register(dispatcher);
                sendBulk(owner, replay);
                inspect();
                if (!releaseDuringRead) {
                    releaseBulk(owner, replay);
                }
                inspect();
                replay.observe("next", outboxes.isEmpty() ? "none" : outboxes.remove());
                runOffer(owner, scenario.inputs, replay);
                assertThat(smtp.messages()).hasSize(1);
                assertThat(owner.capacity().hasAsyncCapacity()).isTrue();
            } finally {
                reply.countDown();
            }
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void register(final CapacityDispatcher dispatcher) {
        final var email = mail.emailBuilder().startingBlank().from("sender@example.test")
                .to("reader@example.test").withPlainText("fixture").buildEmail();
        try (var workers = mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                doAnswer(call -> {
                    inspections.add(call.getArgument(0));
                    return null;
                }).when(executor).execute(any(Runnable.class)))) {
            dispatcher.builder().withExecutor(job -> offer("Orders", job)).onAdmissionGrantedWhenPoolHasRoom(grant -> {
                entered = true;
                return PullResult.CONTINUE;
            }).register();
            dispatcher.builder().withExecutor(job -> offer("Bulk", job)).onAdmissionGranted(grant -> {
                sending = grant.sendMail(email);
                return PullResult.CONTINUE;
            }).register();
        }
    }

    private void offer(final String name, final Runnable job) {
        outboxes.add(name);
        tasks.add(job);
    }

    private void inspect() throws InterruptedException {
        final Runnable next = inspections.poll(8, SECONDS);
        assertThat(next).as("inspection scheduled").isNotNull();
        next.run();
    }

    private void sendBulk(final MailerImpl owner, final ExecutionScenario.Replay replay) throws Exception {
        inspect();
        replay.observe("first", outboxes.remove());
        tasks.remove().run();
        await(received, "Bulk delivered the content");
        final boolean free = owner.capacity().hasAsyncCapacity() || owner.capacity().hasPoolCapacity();
        replay.observe("held", free ? "free" : "both");
    }

    private void releaseBulk(final MailerImpl owner, final ExecutionScenario.Replay replay) throws Exception {
        reply.countDown();
        assertThat(await(sending.getCompletion(), "Bulk accepted").isFullyAcceptedForSubmission()).isTrue();
        awaitState(owner.capacity()::hasAsyncCapacity, "worker returned");
        replay.observe("returned", owner.capacity().hasPoolCapacity() ? "both" : "held");
    }

    private MailerImpl delayBusyReply(final MailerImpl owner, final ExecutionScenario.Replay replay) {
        final var real = owner.poolModule();
        final var checks = new AtomicInteger();
        final var observed = mock(BatchModule.class, delegatesTo(real));
        doAnswer(call -> {
            final boolean available = real.hasPoolCapacity(call.getArgument(0), call.getArgument(1));
            // The first shared inspection subscribes and reads again to cover the subscription gap.
            if (checks.incrementAndGet() == 2) {
                assertThat(available).isFalse();
                releaseBulk(owner, replay);
            }
            return available;
        }).when(observed).hasPoolCapacity(any(), any());
        final var stage = spy(owner);
        doReturn(observed).when(stage).poolModule();
        return stage;
    }

    private void runOffer(final MailerImpl owner, final List<String> inputs, final ExecutionScenario.Replay replay) {
        if (inputs.contains("restrict")) {
            owner.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("denied"));
        }
        final var competing = inputs.contains("lose") ? owner.poolModule().acquireTransport(
                owner.getOperationalConfig().getClusterKey(), owner.getSession(), true, null) : null;
        try {
            tasks.remove().run();
            replay.observe("handler", entered ? "entered" : "skipped");
        } finally {
            if (competing != null) {
                competing.signalTransportUsed();
            }
        }
    }

    private RecordingSmtpServer relay() throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, ignored -> {
                received.countDown();
                await(reply, "return Bulk's final reply");
                return "250 queued";
            });
        });
    }

    private MailerImpl sender(final int port, final MailerImpl fallback) {
        final var builder = mail.mailerBuilder().withSMTPServer("localhost", port)
                .withProperty("mail.host", "localhost").withTransportStrategy(TransportStrategy.SMTP)
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0)
                        .withMaxSize(1).withExpireAfter(Duration.ofMinutes(1)).build());
        if (fallback != null) {
            builder.withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build());
        }
        return (MailerImpl) builder.buildMailer();
    }
}
