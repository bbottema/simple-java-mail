package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Can an inline observer close another Mailer while that Mailer still needs the observer's worker? */
@Timeout(40)
class ExecutionDependenciesTest {
    private static final String OBSERVED = "<observed@example.org>";
    private static final Map<String, List<String>> SCHEDULES = Map.of(
            "self", List.of("observe independent guard release return check"),
            "separate", List.of("observe independent wait release drain return check"),
            "borrowed", List.of("observe borrow async settle check", "observe borrow guard continue check"),
            "owner", List.of("prior observe guard return check", "prior observe async terminate check"),
            "borrowerSelf", List.of("prior observe guard return check"),
            "idle", List.of("prior observe wait drain return check"),
            "accepted", List.of("delegate accept wait drain return check"),
            "retry", List.of("delegate refuse async resume finish check", "delegate timer async fire queue resume finish check",
                    "delegate due async queue resume finish check"));

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AsyncExecutionConfig singleWorker = AsyncExecutionConfig.builder()
            .withThreadPoolSize(1).withQueueCapacity(1).rejectWhenFull().build();
    private final CountDownLatch firstUpload = new CountDownLatch(1);
    private final CountDownLatch allowReply = new CountDownLatch(1);
    private final CountDownLatch fireAlarm = new CountDownLatch(1);
    private final CountDownLatch retryUpload = new CountDownLatch(1);
    private final CountDownLatch retryReply = new CountDownLatch(1);
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch allowClose = new CountDownLatch(1);
    private final CountDownLatch allowReturn = new CountDownLatch(1);
    private final AtomicInteger uploads = new AtomicInteger();
    private final AtomicReference<Thread> worker = new AtomicReference<>();
    private final CompletableFuture<String> closeResult = new CompletableFuture<>();
    private Mailer target;
    private CompletableFuture<Void> closing;
    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ExecutionDependenciesTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(SCHEDULES.getOrDefault(scenario.variant, List.of()).contains(String.join(" ", scenario.inputs)),
                scenario.id + " unknown close sequence");
        final boolean async = scenario.inputs.contains("async");
        final boolean historical = async && (scenario.inputs.contains("borrow") || scenario.inputs.contains("refuse"));
        require(cycle.equals(historical ? "stutter" : "none"), scenario.id + " unexpected shutdown control");
        scenario.checkConfiguration(Map.of("workers", 1, "queue", 1, "emails", 2),
                Map.of("Arrangement", scenario.variant, "CloseMode", async ? "async" : "wait",
                        "Fault", "none", "OtherWork", false), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        final var handlers = MailSendHandlers.builder()
                .withResultObserver(result -> observe(result, scenario)).build();
        if (scenario.inputs.contains("prior")) {
            runOnSharedWorker(handlers, scenario);
        } else if (scenario.inputs.contains("delegate")) {
            sendThroughFailover(handlers, scenario);
        } else {
            sendThroughTwoMailers(handlers, scenario);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    // Only the second result in the failover case tries to close B. The first send may still need B.
    private void observe(final MailSendOutcome result, final ExecutionScenario scenario) {
        if (!OBSERVED.equals(result.getInitialMessageId())) {
            return;
        }
        worker.set(Thread.currentThread());
        entered.countDown();
        try {
            await(allowClose, "application ready to close");
            if (scenario.inputs.contains("async")) {
                closing = target.closeAsync();
                closeResult.complete(closing.isDone() ? "closed" : "pending");
            } else {
                target.close();
                // A fresh view reflects actual completion. A closed admission gate alone is insufficient.
                closeResult.complete(target.closeAsync().isDone() ? "closed" : "pending");
            }
        } catch (IllegalStateException rejected) {
            // A borrower closing itself must trip the operation guard even if the
            // last-worker check would also refuse it. A different refusal is evidence.
            final String reason = scenario.inputs.contains("borrow") ? "leave no worker" : "own shutdown";
            closeResult.complete(rejected.getMessage().contains(reason) ? "rejected" : rejected.getMessage());
        } catch (Exception failure) {
            closeResult.completeExceptionally(failure);
        } finally {
            await(allowReturn, "return the observer's worker");
        }
    }

    private void runOnSharedWorker(final MailSendHandlers handlers, final ExecutionScenario scenario) throws Exception {
        try (var a = mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(singleWorker)
                     .withSendHandlers(handlers).buildMailer();
             var b = mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(borrow(a))
                     .withSendHandlers(handlers).buildMailer()) {
            final boolean idle = scenario.variant.equals("idle");
            target = scenario.variant.equals("owner") ? a : b;
            try {
                final var other = (idle ? b : a).async().sendMail(email("<other@example.org>"));
                await(other.getCompletion(), "control send finished");
                replay.observe("peer", other.getCompletion().isDone() ? "done" : "outstanding");
                final var observed = (idle ? a : b).async().sendMail(email(OBSERVED));
                await(entered, "observer entered on borrowed executor");
                allowClose.countDown();
                if (scenario.inputs.contains("terminate")) {
                    final var executor = a.getOperationalConfig().getExecutorService();
                    awaitState(executor::isShutdown, "logical work drained before worker termination");
                    assertThat(executor.isTerminated()).isFalse();
                    assertThat(a.closeAsync()).isNotDone();
                }
                finish(observed, other, scenario);
            } finally {
                releaseBarriers();
            }
        }
    }

    private void sendThroughTwoMailers(final MailSendHandlers handlers, final ExecutionScenario scenario) throws Exception {
        final var inputs = scenario.inputs;
        final boolean borrowed = inputs.contains("borrow");
        try (var relay = relay(false);
             var a = mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(singleWorker)
                     .withSendHandlers(handlers).buildMailer();
             var b = smtp(relay).withAsyncExecutionConfig(borrowed ? borrow(a) : singleWorker).buildMailer()) {
            target = scenario.variant.equals("self") ? a : b;
            try {
                final var observed = a.async().sendMail(email(OBSERVED));
                await(entered, "observer holds A's only worker");
                final var other = b.async().sendMail(email("<other@example.org>"));
                if (borrowed) {
                    awaitQueued(a, other);
                } else {
                    await(firstUpload, "B is waiting for its own server");
                    replay.observe("peer", b.getAsyncQueueSnapshot().orElseThrow().getActiveCount() == 1 ? "running" : "idle");
                }
                allowClose.countDown();
                if (inputs.contains("wait")) {
                    awaitState(() -> b.getAsyncQueueSnapshot().orElseThrow().isShutdown(), "close started during B's send");
                    assertThat(closeResult).isNotDone();
                    allowReply.countDown();
                }
                finish(observed, other, scenario);
                assertThat(uploads).hasValue(1);
            } finally {
                releaseBarriers();
            }
        }
    }

    private void sendThroughFailover(final MailSendHandlers handlers, final ExecutionScenario scenario) throws Exception {
        final List<String> inputs = scenario.inputs;
        final boolean refuse = !inputs.contains("accept");
        final var retry = MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(1)).build();
        try (var offline = new RecordingSmtpServer((peer, connection) -> peer.close());
             var relay = relay(refuse);
             var b = smtp(relay).withMailSendRetryPolicy(retry).buildMailer();
             var a = smtp(offline).withFailoverMailer(b, FailoverPolicy.builder().build())
                     .withSendHandlers(handlers).buildMailer()) {
            target = b;
            try {
                if (refuse) {
                    holdAlarm(a);
                }
                final var other = a.async().sendMail(email("<other@example.org>"));
                await(firstUpload, "first delegated upload");
                final var observed = a.async().sendMail(email(OBSERVED));
                assertThat(a.getAsyncQueueSnapshot().orElseThrow().getQueuedCount()).isOne();
                allowReply.countDown();
                await(entered, "second result on A's worker");
                assertThat(uploads).hasValue(2);
                if (refuse) {
                    closeAtRetryBoundary(a, other, inputs);
                    assertThat(b.getAsyncQueueSnapshot().orElseThrow().getActiveCount()).isZero();
                } else {
                    replay.observe("peer", other.getCompletion().isDone() ? "done" : "outstanding");
                }
                allowClose.countDown();
                finish(observed, other, scenario);
                assertThat(offline.messages()).isEmpty();
                assertThat(relay.messages()).hasSize(refuse ? 3 : 2);
                assertThat(relay.messages().get(1)).isNotEqualTo(relay.messages().get(0));
                if (refuse) {
                    assertThat(relay.messages().get(2)).isEqualTo(relay.messages().get(0));
                }
            } finally {
                releaseBarriers();
            }
        }
    }

    private void holdAlarm(final Mailer a) {
        final var held = new CountDownLatch(1);
        ((MailerImpl) a).operations().timers().execute(() -> {
            held.countDown();
            await(fireAlarm, "allow the retry timer to run");
        });
        await(held, "timer thread is occupied");
    }

    private void closeAtRetryBoundary(final Mailer a, final MailSubmission other, final List<String> inputs) throws Exception {
        final var executor = (MailSendExecutor) a.getOperationalConfig().getExecutorService();
        if (inputs.contains("timer")) {
            assertThat(a.getAsyncQueueSnapshot().orElseThrow().getQueuedCount()).isZero();
            replay.observe("peer", ((MailerImpl) a).operations().timers().getQueue().isEmpty() ? "missing" : "timer");
            allowClose.countDown();
            await(closeResult, "start closure before firing the timer");
            fireAlarm.countDown();
        } else if (inputs.contains("due")) {
            // Hold A's gate only while B starts asynchronous closure. B owns a separate executor.
            synchronized (executor.admission) {
                fireAlarm.countDown();
                awaitAdmission(executor.admission);
                replay.observe("peer", executor.getQueue().isEmpty() ? "due" : "queued");
                allowClose.countDown();
                await(closeResult, "start closure during retry handoff");
            }
        } else {
            fireAlarm.countDown();
            awaitQueued(a, other);
        }
    }

    private static void awaitAdmission(final MailSendAdmission admission) throws InterruptedException {
        final var threads = ManagementFactory.getThreadMXBean();
        awaitState(() -> {
            for (var thread : threads.getThreadInfo(threads.getAllThreadIds())) {
                if (thread != null && thread.getThreadName().equals("sjm-retry-dispatcher")
                        && thread.getThreadState() == Thread.State.BLOCKED
                        && thread.getLockOwnerId() == Thread.currentThread().getId()
                        && thread.getLockInfo().getIdentityHashCode() == System.identityHashCode(admission)) {
                    return true;
                }
            }
            return false;
        }, "retry dispatcher entered admission");
    }

    private void awaitQueued(final Mailer a, final MailSubmission other) throws InterruptedException {
        awaitState(() -> a.getAsyncQueueSnapshot().orElseThrow().getQueuedCount() == 1, "other turn queued behind the observer");
        assertThat(a.getAsyncQueueSnapshot().orElseThrow().getActiveCount()).isOne();
        replay.observe("peer", other.getCompletion().isDone() ? "done" : "queued");
    }

    private void finish(final MailSubmission observed, final MailSubmission other, final ExecutionScenario scenario) throws Exception {
        if (scenario.inputs.contains("guard")) {
            // Report the first observable divergence immediately, even if a missing guard
            // strands the callback. Teardown will interrupt the worker that began draining.
            awaitState(() -> closeResult.isDone() || ((MailerImpl) target).operations().isClosing(), "close decision");
            if (((MailerImpl) target).operations().isClosing()) {
                replay.observe("close", "draining");
            }
        }
        final String result = await(closeResult, "close call inside the callback");
        replay.observe("close", result);
        assertThat(observed.getCompletion()).isNotDone();
        allowReply.countDown();
        if (scenario.variant.equals("self")) {
            await(other.getCompletion(), "independent send while the observer still holds A");
        }
        allowReturn.countDown();
        if (scenario.variant.equals("retry")) {
            await(retryUpload, "the retry has reached the provider");
            assertThat(other.getCompletion()).isNotDone();
            replay.observe("provider", target.closeAsync().isDone() ? "closed" : "pending");
            retryReply.countDown();
        }
        await(observed.getCompletion(), "observer returned");
        await(other.getCompletion(), "dependent turn finished");
        if (closing != null) {
            await(closing, "asynchronous close completed after observer return");
        }
        final boolean closed = ((MailerImpl) target).operations().isClosing() && target.closeAsync().isDone();
        replay.observe("result", closed ? "closed" : "open");
    }

    private void releaseBarriers() {
        fireAlarm.countDown();
        retryReply.countDown();
        allowReply.countDown();
        allowClose.countDown();
        allowReturn.countDown();
        // Only a failed check can leave the observer stuck in a blocking close.
        final Thread observer = worker.get();
        if (!closeResult.isDone() && observer != null) {
            observer.interrupt();
        }
    }

    private RecordingSmtpServer relay(final boolean refuse) throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, ignored -> {
                final int upload = uploads.incrementAndGet();
                if (upload == 1) {
                    firstUpload.countDown();
                    await(allowReply, "application allowed first SMTP reply");
                    if (refuse) {
                        return "451 try again";
                    }
                } else if (upload == 3) {
                    retryUpload.countDown();
                    await(retryReply, "hold the final reply during shutdown");
                }
                return "250 accepted";
            });
        });
    }

    private MailerRegularBuilder<?> smtp(final RecordingSmtpServer relay) {
        return mail.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                .withAsyncExecutionConfig(singleWorker)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build());
    }

    private static AsyncExecutionConfig borrow(final Mailer owner) {
        return AsyncExecutionConfig.builder().withExecutorService(owner.getOperationalConfig().getExecutorService()).build();
    }

    private Email email(final String messageId) {
        return mail.emailBuilder().startingBlank().fixingMessageId(messageId)
                .from("sender@example.org").to("recipient@example.org").withPlainText(messageId).buildEmail();
    }
}
