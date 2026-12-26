package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A send gives up its place for a retry. Can a competitor take it twice if the only worker dies? */
@Timeout(35)
@SuppressWarnings("try")
class RetryWorkerJoinTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final CountDownLatch retryDue = new CountDownLatch(1);
    private final CountDownLatch admitRetry = new CountDownLatch(1);
    private final CountDownLatch queued = new CountDownLatch(1);
    private final CountDownLatch retryHandoffEnded = new CountDownLatch(1);
    private final CountDownLatch reportingRequested = new CountDownLatch(1);
    private final IllegalStateException startupFailure = new IllegalStateException("worker creation failed");
    private final CountDownLatch workerBusy = new CountDownLatch(1);
    private final CountDownLatch crash = new CountDownLatch(1);
    private final CountDownLatch exited = new CountDownLatch(1);
    private final CountDownLatch reporting = new CountDownLatch(1);
    private final CountDownLatch unblock = new CountDownLatch(1);
    private final AtomicInteger uploads = new AtomicInteger();
    private final AtomicInteger observers = new AtomicInteger();
    private final AtomicReference<MailSendOutcome> observed = new AtomicReference<>();
    private MailSendExecutor executor;
    private ThreadFactory threads;
    private MailSubmission send;

    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetryWorkerJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid configuration");
        final String actions = String.join(" ", scenario.inputs);
        require(actions.matches("park block ((decline|throw|cancel|late|race) reserve send finish|start reserve send check) probe")
                        || actions.equals("park idle startup reserve send finish probe"),
                scenario.id + " unsupported retry worker schedule");
        scenario.checkConfiguration(Map.of("workers", 1, "queue", 1),
                Map.of("Guard", "All", "StopOverridesAcceptance", false, "ReleaseBeforeReporting", false, "Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        run(scenario.inputs.get(2));
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void run(final String mode) throws Exception {
        try (var relay = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> uploads.incrementAndGet() == 1 ? "451 try again" : "250 accepted");
             });
             var owner = sender(relay.port(), AsyncExecutionConfig.builder().withThreadPoolSize(1)
                     .withQueueCapacity(1).rejectWhenFull().build(), MailSendHandlers.builder().build())) {
            executor = (MailSendExecutor) owner.getOperationalConfig().getExecutorService();
            threads = executor.getThreadFactory();
            executor.allowCoreThreadTimeOut(false);
            executor.setThreadFactory(task -> {
                final var thread = threads.newThread(() -> {
                    try {
                        task.run();
                    } finally {
                        exited.countDown();
                    }
                });
                thread.setUncaughtExceptionHandler((dead, expected) -> { });
                return thread;
            });
            try (var borrower = sender(relay.port(), borrowedQueue(),
                    MailSendHandlers.builder().withResultObserver(this::onResult).build())) {
                try {
                    contend(owner, borrower, mode);
                    verifySubmissions(relay);
                } finally {
                    executor.setThreadFactory(threads);
                    admitRetry.countDown();
                    crash.countDown();
                    unblock.countDown();
                    if (send != null) {
                        send.requestCancellation();
                    }
                    if (!executor.getQueue().isEmpty()) {
                        executor.prestartCoreThread();
                    }
                }
            }
        }
    }

    // Stop the retry dispatcher just before re-entry. No worker or admission place
    // should be held while the original 451 is waiting for its next turn.
    private AsyncExecutionConfig borrowedQueue() {
        final var facade = mock(MailSendExecutor.class, delegatesTo(executor));
        final var calls = new AtomicInteger();
        doAnswer(call -> {
            final boolean retry = calls.incrementAndGet() == 2;
            if (retry) {
                retryDue.countDown();
                await(admitRetry, "allow retry admission");
            }
            try {
                executor.execute(call.getArgument(0));
                if (retry) {
                    queued.countDown();
                }
                return null;
            } finally {
                if (retry) {
                    retryHandoffEnded.countDown();
                }
            }
        }).when(facade).execute(any(Runnable.class));
        doAnswer(call -> {
            final MailSendOperation.Turn turn = call.getArgument(0);
            final boolean removed = executor.remove(turn);
            if (turn.isResuming()) {
                reportingRequested.countDown();
            }
            return removed;
        }).when(facade).remove(any(MailSendOperation.Turn.class));
        return AsyncExecutionConfig.builder().withExecutorService(facade).build();
    }

    private void onResult(final MailSendOutcome result) {
        if (observers.incrementAndGet() == 1) {
            reporting.countDown();
            await(unblock, "let the first cancellation observer return");
        } else {
            observed.set(result);
        }
    }

    private void contend(final Mailer owner, final Mailer borrower, final String mode) throws Exception {
        send = borrower.async().sendMail(email("original"));
        await(retryDue, "451 released the original worker");
        replay.observe("parked", probeEveryPlace(owner));
        executor.execute(() -> {
            workerBusy.countDown();
            await(crash, "terminate unrelated work");
            if (!"startup".equals(mode)) {
                throw new AssertionError("unrelated task terminated the worker");
            }
        });
        await(workerBusy, "busy worker");
        final var cancelled = borrower.async().sendMail(email("cancelled"));
        cancelled.requestCancellation();
        await(reporting, "cancelled send occupies completion worker");
        if ("startup".equals(mode)) {
            refuseAtWorkerStartup(owner);
        } else {
            loseQueuedWorker(owner, mode);
        }
        competeAfterExit(owner);
        assertThat(await(cancelled.getOutcome(), "first cancellation").getFailure().orElseThrow())
                .isInstanceOf(MailSendCancelledException.class);
        finish();
        if ("startup".equals(mode)) {
            assertThat(observed.get().getFailure().orElseThrow().getSuppressed())
                    .anySatisfy(cause -> assertThat(cause.getSuppressed()).containsExactly(startupFailure));
        }
        replay.observe("restored", probeEveryPlace(owner));
    }

    private void refuseAtWorkerStartup(final Mailer owner) {
        // Wait for physical exit. No assumption about how promptly an idle worker expires.
        executor.setKeepAliveTime(1, TimeUnit.MILLISECONDS);
        executor.allowCoreThreadTimeOut(true);
        crash.countDown();
        await(exited, "idle worker left");
        final var admission = new AtomicReference<String>();
        executor.setThreadFactory(task -> {
            // In a two-place Mailer exactly one place must remain after admission.
            try (var first = owner.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                admission.set(room(owner).equals("busy") ? "charged" : "free");
            }
            throw startupFailure;
        });
        admitRetry.countDown();
        await(retryHandoffEnded, "worker creation threw");
        await(reportingRequested, "retired retry handed to reporting");
        executor.setThreadFactory(threads);
        assertThat(send.getCompletion()).isNotDone();
        assertThat(uploads).hasValue(1);
        replay.observe("startup", admission.get());
    }

    private void loseQueuedWorker(final Mailer owner, final String mode) throws Exception {
        admitRetry.countDown();
        await(queued, "retry took the last place");
        final var refused = owner.async().sendMail(email("overflow"));
        final var reason = await(refused.getOutcome(), "ordinary competitor").getAdmissionRejectionReason();
        replay.observe("queue", reason == AsyncQueueRejectionReason.QUEUE_FULL ? "full" : "open");
        assertThat(uploads).hasValue(1);

        if ("cancel".equals(mode)) {
            send.requestCancellation();
        }
        replace(mode);
        if ("late".equals(mode)) {
            send.requestCancellation();
        }
        if ("start".equals(mode)) {
            await(send.getCompletion(), "replacement ran the retry");
            assertThat(probeEveryPlace(owner)).isEqualTo("two");
        }
    }

    private Email email(final String id) {
        return mail.emailBuilder().startingBlank().fixingMessageId("<" + id + "@example.org>")
                .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
    }

    private void verifySubmissions(final RecordingSmtpServer relay) {
        final var data = relay.messages();
        assertThat(data).hasSize(uploads.get());
        assertThat(new String(data.get(0), ISO_8859_1)).contains("<original@example.org>");
        assertThat(new String(data.get(data.size() - 1), ISO_8859_1)).contains("<competitor@example.org>");
        if (data.size() == 3) {
            assertThat(data.get(1)).isEqualTo(data.get(0));
        }
    }

    private void replace(final String mode) {
        final var replacing = new CountDownLatch(1);
        final var decide = new CountDownLatch(1);
        executor.setThreadFactory(task -> {
            if ("race".equals(mode)) {
                replacing.countDown();
                await(decide, "start cancellation and worker retirement together");
            }
            if ("throw".equals(mode)) {
                throw new IllegalStateException("replacement unavailable");
            }
            return "start".equals(mode) ? threads.newThread(task) : null;
        });
        crash.countDown();
        if ("race".equals(mode)) {
            await(replacing, "worker replacement entered before cancellation");
            decide.countDown();
            send.requestCancellation();
        }
        await(exited, "JDK and Mailer replacement attempts");
        executor.setThreadFactory(threads);
    }

    private void competeAfterExit(final Mailer owner) throws Exception {
        // Keep the worker's old place. If the second place is also free while the
        // reporter is blocked, the abandoned retry released its admission too soon.
        try (var place = owner.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final var snapshot = owner.getAsyncQueueSnapshot().orElseThrow();
            assertThat(snapshot.getQueuedCount()).isZero();
            final int pending = snapshot.getPendingCompletionCount();
            assertThat(pending).isBetween(0, 1);
            replay.observe("competitor", (pending == 1 ? "pending/" : "none/") + room(owner));
            final var competitor = place.sendMail(email("competitor"));
            await(competitor.getCompletion(), "competitor sends before reporting resumes");
            unblock.countDown();
        }
    }

    private void finish() throws Exception {
        final var result = await(send.getOutcome(), "retry outcome");
        assertThat(result.getInitialMessageId()).isEqualTo("<original@example.org>");
        final var completed = send.getCompletion().handle((receipt, error) -> error == null ? receipt : error);
        final var completion = await(completed, "receipt or failure");
        assertThat(result).isSameAs(observed.get());
        assertThat(observers).hasValue(2);
        final var receipt = result.getSubmissionReceipt().orElseThrow();
        final String status;
        if (result.isSuccessfulAndFullyAccepted()) {
            assertThat(completion).isSameAs(receipt);
            status = "accepted";
        } else {
            assertThat(completion).isSameAs(result.getFailure().orElseThrow());
            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            if (completion instanceof MailSendCancelledException) {
                assertThat(((MailSendCancelledException) completion).getSubmissionReceipt()).containsSame(receipt);
                status = "cancelled-451";
            } else {
                assertThat(((MailSubmissionException) completion).getSubmissionReceipt()).containsSame(receipt);
                assertThat(((Throwable) completion).getSuppressed()).anyMatch(this::capacityFailure);
                status = "451";
            }
        }
        replay.observe("terminal", status + "/" + uploads.get());
    }

    private Mailer sender(final int port, final AsyncExecutionConfig execution, final MailSendHandlers handlers) {
        return mail.mailerBuilder()
                .withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(execution)
                .withSendHandlers(handlers)
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                        .withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build())
                .buildMailer();
    }

    private boolean capacityFailure(final Throwable failure) {
        return failure instanceof MailException && ((MailException) failure).getKind() == MailFailureKind.CAPACITY;
    }

    private static String room(final Mailer owner) {
        final var reservation = owner.async().sendReservation().reserveIfAvailable();
        reservation.ifPresent(SendReservation::close);
        return reservation.isPresent() ? "free" : "busy";
    }

    private static String probeEveryPlace(final Mailer owner) throws Exception {
        final var held = new ArrayList<SendReservation>();
        try {
            for (int i = 0; i < 2; i++) {
                final var place = owner.async().sendReservation().waitUpTo(Duration.ofSeconds(5));
                if (place.isEmpty()) {
                    return "held";
                }
                held.add(place.get());
            }
            return room(owner).equals("busy") ? "two" : "extra";
        } finally {
            held.forEach(SendReservation::close);
        }
    }
}
