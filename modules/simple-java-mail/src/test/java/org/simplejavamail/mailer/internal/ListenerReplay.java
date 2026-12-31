package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.config.ConfigLoader;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static jakarta.mail.Message.RecipientType.TO;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Stop at application boundaries. Only the callback thread ever sees or spends a grant. */
final class ListenerReplay {
    enum Provider { CUSTOM, SMTP }

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch decide = new CountDownLatch(1);
    private final CompletableFuture<Provider> submitted = new CompletableFuture<>();
    private final CountDownLatch exit = new CountDownLatch(1);
    private final CountDownLatch reply = new CountDownLatch(1);
    private final CompletableFuture<MailSubmission> handle = new CompletableFuture<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger entries = new AtomicInteger();
    private final PausedAlarm alarm = new PausedAlarm();
    private final ExecutionScenario.Replay replay;
    private final boolean closeFirst;
    private int reservedAtFirst = -1;
    private boolean spend;
    private Mailer mailer;
    private CapacityRegistration registration;
    private CompletableFuture<Void> closed;
    private Future<?> running;
    private Runnable queued;

    private ListenerReplay(final ExecutionScenario scenario, final boolean closeFirst) {
        replay = scenario.replay();
        this.closeFirst = closeFirst;
    }

    static Provider run(final ExecutionScenario scenario, final boolean smtp) throws Exception {
        final var first = new ListenerReplay(scenario, true);
        first.execute(scenario, smtp);
        if (scenario.inputs.contains("race-return")) {
            final var second = new ListenerReplay(scenario, false);
            second.execute(scenario, smtp);
            assertThat(new int[]{first.reservedAtFirst, second.reservedAtFirst})
                    .as("reservations after the first action").containsExactlyInAnyOrder(1, 0);
        }
        return first.submitted.getNow(null);
    }

    @SuppressWarnings("try") // Both public close contracts allow interruption. Propagate it to JUnit.
    private void execute(final ExecutionScenario scenario, final boolean smtp) throws Exception {
        try (var relay = smtp ? relay() : null; var owner = buildMailer(relay)) {
            mailer = owner;
            try (var controlled = scenario.inputs.contains("hold-grant") ? withPausedTimer(owner) : null;
                 var listener = register(controlled)) {
                registration = listener;
                try {
                    registration.resume();
                    for (String input : scenario.inputs) {
                        perform(input);
                    }
                    replay.finish();
                    if (relay != null) {
                        assertThat(relay.messages()).hasSize(1);
                        assertThat(handle.join().getCompletion().join().getStatus()).isEqualTo(ACCEPTED);
                    }
                } finally {
                    decide.countDown();
                    exit.countDown();
                    reply.countDown();
                    alarm.install();
                }
            }
        } finally {
            worker.shutdownNow();
            alarm.shutdownNow();
            ReplayBarrier.awaitTermination(worker);
            ReplayBarrier.awaitTermination(alarm);
        }
    }

    private Mailer buildMailer(final RecordingSmtpServer relay) {
        final var builder = mail.mailerBuilder()
                .withTransportStrategy(SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build());
        if (relay == null) {
            builder.withCustomMailer(new BlockingProvider());
        } else {
            builder.withSMTPServer("localhost", relay.port());
        }
        return builder.buildMailer();
    }

    private RecordingSmtpServer relay() throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, number -> {
                holdProvider(Provider.SMTP);
                return "250 accepted";
            });
        });
    }

    // Only the pre-entry case needs the existing internal scheduler seam.
    private CapacityDispatcher withPausedTimer(final Mailer owner) {
        final var selected = spy((MailerImpl) owner);
        final var operations = spy(selected.operations());
        doReturn(alarm).when(operations).timers();
        doReturn(operations).when(selected).operations();
        return new CapacityDispatcher(selected);
    }

    private CapacityRegistration register(final CapacityDispatcher controlled) {
        final var builder = controlled == null ? mailer.capacity().listener()
                : controlled.builder().withGrantExpiry(Duration.ofMinutes(1));
        return builder.withExecutor(tasks::add).onAdmissionGranted(this::prepare).registerPaused();
    }

    private void perform(final String input) throws Exception {
        switch (input) {
            case "enter":
                startCallback();
                await(entered, "callback entry");
                observe("entered");
                break;
            case "close":
                closed = registration.closeAsync();
                observe("closing");
                break;
            case "submit":
                spend = true;
                decide.countDown();
                await(handle, "grant transfer");
                await(submitted, "provider entry");
                observe("submitting");
                break;
            case "return":
                exit.countDown();
                await(running, "callback exit");
                await(closed, "retirement");
                observe("retired");
                break;
            case "reply":
                finishSend();
                break;
            case "race-return":
                returnUnused();
                break;
            case "hold-grant":
                startCallback();
                await(alarm.installing, "pre-entry alarm");
                observe("installing");
                break;
            case "queue-callback":
                queued = takeTask();
                observe("queued");
                break;
            case "retire":
                closed = registration.closeAsync();
                await(closed, "retirement before entry");
                observe("retired");
                if (running != null) {
                    releaseLateTask();
                }
                break;
            case "run-late":
                queued.run();
                observe("detached");
                assertThat(entries).hasValue(0);
                break;
            default:
                throw new AssertionError("Unknown listener action " + input);
        }
    }

    private Runnable takeTask() throws InterruptedException {
        final var task = tasks.poll(8, SECONDS);
        if (task == null) {
            throw ReplayBarrier.timeout("listener handoff");
        }
        return task;
    }

    private void startCallback() throws InterruptedException {
        running = worker.submit(takeTask());
    }

    private PullResult prepare(final AdmissionGrant grant) {
        entries.incrementAndGet();
        entered.countDown();
        await(decide, "callback decision");
        if (spend) {
            try {
                handle.complete(grant.sendMail(mail.emailBuilder().startingBlank().fixingMessageId("<transfer@example.test>")
                        .from("sender@example.org")
                        .withRecipients(mail.recipientBuilder().withAddress("billing@example.org").withType(TO).build())
                        .withPlainText("invoice").buildEmail()));
            } catch (RuntimeException | Error failure) {
                handle.completeExceptionally(failure);
                throw failure;
            }
            await(exit, "callback return");
        }
        return WAIT_FOR_WORK;
    }

    private void returnUnused() throws Exception {
        if (closeFirst) {
            closed = registration.closeAsync();
            observe("first");
        }
        decide.countDown();
        await(running, "unused grant returned");
        if (!closeFirst) {
            observe("first");
            closed = registration.closeAsync();
        }
        await(closed, "unused grant retirement");
        observe("retired");
        assertThat(entries).hasValue(1);
    }

    private void releaseLateTask() throws Exception {
        var successor = mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
        try (successor) {
            alarm.install();
            await(running, "retired callback");
            assertThat(entries).hasValue(0);
            assertThat(alarm.detached()).isTrue();
            assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
        }
    }

    private void holdProvider(final Provider provider) {
        calls.incrementAndGet();
        submitted.complete(provider);
        await(reply, "provider reply");
    }

    private void finishSend() throws Exception {
        reply.countDown();
        await(handle.join().getCompletion(), "send completion");
        // Completion can precede worker exit. A real request establishes that the place came back.
        var successor = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(8)).orElseThrow();
        try (successor) {
            assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
        }
        observe("finished");
        assertThat(calls).hasValue(1);
        assertThat(entries).hasValue(1);
    }

    private void observe(final String checkpoint) {
        final String lifecycle = closed == null ? "open" : closed.isDone() ? "retired" : "closing";
        final int held = mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount();
        final boolean outstanding = handle.isDone() && !handle.join().getCompletion().isDone();
        final String place = outstanding ? "sending" : held == 1 ? "held" : "free";
        if ("first".equals(checkpoint)) {
            reservedAtFirst = held;
        }
        replay.observe(checkpoint, lifecycle + "/" + place);
        assertThat(held).isEqualTo(place.equals("held") ? 1 : 0);
        assertThat(mailer.capacity().hasAsyncCapacity()).isEqualTo(place.equals("free"));
    }

    private final class BlockingProvider implements CustomMailer {
        @Override public void testConnection(final OperationalConfig config, final Session session) {
            throw new AssertionError("unexpected probe");
        }

        @Override public void sendMessage(final OperationalConfig config, final Session session, final Email email, final MimeMessage message) {
            holdProvider(Provider.CUSTOM);
        }
    }
}
