package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Probe admission from another caller while the real send worker is still on the callback stack. */
@Timeout(30)
class WorkerReleaseTest {
    private final CountDownLatch reporting = new CountDownLatch(1);
    private final CountDownLatch returnFromReporting = new CountDownLatch(1);
    private final CountDownLatch continuing = new CountDownLatch(1);
    private final CountDownLatch returnFromContinuation = new CountDownLatch(1);
    private final AtomicReference<MailSendOutcome> observed = new AtomicReference<>();
    private final AtomicReference<Runnable> deferred = new AtomicReference<>();
    private CompletableFuture<MailSubmissionReceipt> completion;
    private CompletableFuture<Void> continued;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(WorkerReleaseTest.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @SuppressWarnings("try")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var message = mail.emailBuilder().startingBlank().fixingMessageId("<turn@example.test>")
                .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
        final var replay = scenario.replay();
        final int queue = scenario.bound("queue");
        final var execution = AsyncExecutionConfig.builder()
                .withThreadPoolSize(scenario.bound("workers"))
                .withQueueCapacity(queue)
                .build();
        try (var relay = new RecordingSmtpServer();
             var mailer = mail.mailerBuilder().withSMTPServer("localhost", relay.port())
                     .withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                     .withAsyncExecutionConfig(execution)
                     .withSendHandlers(handlers(scenario.variant)).buildMailer()) {
            try {
                completion = mailer.async().sendMail(message).getCompletion();
                for (String input : scenario.inputs) {
                    apply(input, mailer, queue, replay);
                }
                replay.finish();
                assertThat(observed.get().isSuccessfulAndFullyAccepted()).isTrue();
                assertThat(observed.get().getSubmissionReceipt().orElseThrow()).isSameAs(completion.join());
                assertThat(relay.messages()).hasSize(1);
            } finally {
                returnFromReporting.countDown();
                returnFromContinuation.countDown();
            }
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private MailSendHandlers handlers(final String variant) {
        final var builder = MailSendHandlers.builder();
        if (variant.equals("deferred")) {
            return builder.withResultObserver(observed::set, task -> {
                deferred.set(task);
                holdReporting();
            }).build();
        }
        return builder.withResultObserver(outcome -> {
            observed.set(outcome);
            holdReporting();
        }).build();
    }

    private void holdReporting() {
        reporting.countDown();
        await(returnFromReporting, "allow observer or executor handoff to return");
    }

    private void apply(final String input, final Mailer mailer, final int queue,
                       final ExecutionScenario.Replay replay) throws Exception {
        switch (input) {
            case "accept":
            case "handoff":
                await(reporting, "reporting");
                final boolean inline = input.equals("accept");
                assertThat(observed.get() != null).isEqualTo(inline);
                replay.observe(inline ? "observer" : "handoff", probe(mailer, queue > 0));
                break;
            case "complete":
                // Use the very same detached view here and in the probe. A different
                // view might itself be waiting for this continuation to return.
                assertThat(completion).isNotDone();
                continued = completion.thenRun(() -> {
                    continuing.countDown();
                    await(returnFromContinuation, "allow continuation to return");
                });
                returnFromReporting.countDown();
                await(continuing, "synchronous continuation");
                replay.observe("continuation", probe(mailer, queue > 0));
                break;
            case "exit":
                returnFromContinuation.countDown();
                await(continued, "continuation returned");
                awaitAllPlaces(mailer, queue + 1);
                replay.observe("released", probe(mailer));
                break;
            case "notify":
                assertThat(observed.get()).isNull();
                deferred.getAndSet(null).run();
                replay.observe("observer", probe(mailer));
                break;
            default:
                throw new AssertionError("Unexpected worker input " + input);
        }
    }

    private String probe(final Mailer mailer) {
        return probe(mailer, false);
    }

    private String probe(final Mailer mailer, final boolean expectOnlyQueueSlot) {
        final var reservation = mailer.async().sendReservation().reserveIfAvailable();
        try {
            if (expectOnlyQueueSlot && reservation.isPresent()) {
                // A spare waiting slot can mask a worker returned too early.
                // Keep it occupied while another caller asks for a place.
                final var extra = mailer.async().sendReservation().reserveIfAvailable();
                extra.ifPresent(SendReservation::close);
                assertThat(extra).as("only the waiting slot can be free during reporting").isEmpty();
            }
            return (completion.isDone() ? "complete/" : "pending/") + (reservation.isPresent() ? "free" : "busy");
        } finally {
            reservation.ifPresent(SendReservation::close);
        }
    }

    private static void awaitAllPlaces(final Mailer mailer, final int capacity) throws InterruptedException {
        // With a spare queue slot a single successful reservation would prove
        // nothing about the worker. Hold every place until the last one returns.
        final var held = new ArrayList<SendReservation>();
        try {
            for (int i = 0; i < capacity; i++) {
                held.add(mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(5))
                        .orElseThrow(() -> ReplayBarrier.timeout("all worker and queue places")));
            }
            assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
        } finally {
            held.forEach(SendReservation::close);
        }
    }
}
