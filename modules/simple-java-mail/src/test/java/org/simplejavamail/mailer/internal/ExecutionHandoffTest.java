package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A real caller competes for the last place while submission, reporting and worker exit happen in different orders. */
@Timeout(35)
@SuppressWarnings("try")
class ExecutionHandoffTest {
    private static final Map<String, String> SCHEDULES = Map.of(
            "reject", "reject complete exit",
            "borrow", "borrow complete exit",
            "batch", "batch complete exit",
            "overlap", "queue remove report finish",
            "removal", "queue remove report finish",
            "pickup", "queue cancel pickup finish",
            "late-pickup", "queue cancel finish pickup",
            "retry", "retry cancel pickup finish",
            "late-retry", "retry cancel finish pickup");

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<turn@example.test>")
            .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
    private final CountDownLatch reporting = new CountDownLatch(1);
    private final CountDownLatch releaseReport = new CountDownLatch(1);
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger reports = new AtomicInteger();
    private final AtomicReference<MailSendOutcome> observed = new AtomicReference<>();

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ExecutionHandoffTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none"), scenario.id + " expects a finite handoff");
        require(String.join(" ", scenario.inputs).equals(SCHEDULES.get(scenario.variant)), scenario.id + " invalid handoff");
        final int workers = scenario.inputs.contains("retry") ? 2 : 1;
        final int queue = scenario.inputs.contains("remove") ? 1 : 0;
        scenario.checkConfiguration(Map.of("workers", workers, "queue", queue),
                Map.of("Workers", workers, "QueueCapacity", queue, "OtherPlaces", workers + queue - 1,
                        "Guard", "All", "StopOverridesAcceptance", false, "ReleaseBeforeReporting", false), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        if (scenario.inputs.contains("complete")) {
            successfulSend(scenario, replay);
        } else if (scenario.variant.equals("overlap")) {
            pickupDuringRemoval(scenario, replay);
        } else if (scenario.inputs.contains("remove")) {
            removalBeforeReporting(scenario, replay);
        } else {
            reportingBeforePickup(scenario, replay);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void successfulSend(final ExecutionScenario scenario, final ExecutionScenario.Replay replay) throws Exception {
        final String mode = scenario.variant;
        final var handlers = successHandlers(mode);
        try (var relay = new RecordingSmtpServer();
             var owner = sender(relay.port(), execution(scenario), handlers);
             var borrower = mode.equals("borrow") ? sender(relay.port(), borrowed(owner), handlers) : null) {
            final var sender = borrower == null ? owner : borrower;
            final var continuation = new CountDownLatch(1);
            final var returnFromContinuation = new CountDownLatch(1);
            try {
                // A retained batch exposes one completion-only handle. Its per-email observer has the receipt.
                final MailSubmission send = mode.equals("batch") ? null : sender.async().sendMail(email);
                final var completion = send == null
                        ? sender.async().sendMailsInSimpleBatch(List.of(email)).getCompletion()
                        : send.getCompletion();
                await(reporting, "outcome or attempted handoff");
                replay.observe("reporting", successStatus(completion, owner));
                assertThat(completion).isNotDone();
                final var continued = completion.thenRun(() -> {
                    continuation.countDown();
                    await(returnFromContinuation, "let completion return");
                });
                releaseReport.countDown();
                await(continuation, "synchronous continuation");
                replay.observe("continuation", successStatus(completion, owner));
                returnFromContinuation.countDown();
                await(continued, "completion returned");
                awaitPlaces(owner, 1);
                replay.observe("exited", successStatus(completion, owner));
                final var outcome = send == null ? observed.get() : await(send.getOutcome(), "outcome");
                assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue();
                if (send != null) {
                    assertThat(outcome.getSubmissionReceipt().orElseThrow()).isSameAs(completion.join());
                }
                assertThat(reports).hasValue(1);
                assertThat(observed.get()).isSameAs(mode.equals("reject") ? null : outcome);
                assertThat(relay.messages()).hasSize(1);
            } finally {
                releaseReport.countDown();
                returnFromContinuation.countDown();
            }
        }
    }

    private String successStatus(final CompletableFuture<?> completion, final Mailer owner) {
        if (!completion.isDone()) {
            return "pending/" + room(owner);
        }
        final Object value = completion.join();
        final var receipt = value == null ? observed.get().getSubmissionReceipt().orElseThrow() : (MailSubmissionReceipt) value;
        return (receipt.getStatus() == MailSubmissionStatus.ACCEPTED ? "accepted/" : "unexpected/") + room(owner);
    }

    private MailSendHandlers successHandlers(final String mode) {
        final var builder = MailSendHandlers.builder();
        if (mode.equals("reject")) {
            return builder.withResultObserver(observed::set, task -> {
                reports.incrementAndGet();
                reporting.countDown();
                await(releaseReport, "release rejecting executor");
                throw new RejectedExecutionException("application executor is busy");
            }).build();
        }
        return builder.withResultObserver(result -> {
            reports.incrementAndGet();
            observe(result);
        }).build();
    }

    private void removalBeforeReporting(final ExecutionScenario scenario, final ExecutionScenario.Replay replay) throws Exception {
        final var occupied = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        try (var relay = new RecordingSmtpServer();
             var mailer = sender(relay.port(), execution(scenario), cancellationHandlers())) {
            try {
                // Fill the worker and stop two queued sends in succession. The reporter cannot
                // start processing the second cancellation until the first observer returns.
                executor(mailer).execute(() -> {
                    occupied.countDown();
                    await(resume, "busy worker");
                });
                await(occupied, "worker running");
                mailer.async().sendMail(email).requestCancellation();
                await(held, "first cancellation occupies reporter");
                final var send = mailer.async().sendMail(email);
                replay.observe("queued", stopStatus(send, mailer));
                send.requestCancellation();
                replay.observe("removed", stopStatus(send, mailer));
                final var snapshot = mailer.getAsyncQueueSnapshot().orElseThrow();
                assertThat(snapshot.getQueuedCount()).isZero();
                assertThat(snapshot.getPendingCompletionCount()).isOne();
                final var overflow = mailer.async().sendMail(email);
                assertThat(await(overflow.getOutcome(), "ordinary competitor").getAdmissionRejectionReason())
                        .isEqualTo(AsyncQueueRejectionReason.QUEUE_FULL);

                release.countDown();
                await(reporting, "second cancellation");
                replay.observe("reporting", stopStatus(send, mailer));
                checkGrant(mailer);
                releaseReport.countDown();
                checkCancellation(send, 2);
                replay.observe("finished", stopStatus(send, mailer));
                resume.countDown();
                awaitPlaces(mailer, 2);
                assertThat(relay.messages()).isEmpty();
            } finally {
                resume.countDown();
                release.countDown();
                releaseReport.countDown();
            }
        }
    }

    // The borrowed facade only delays remove(). The owner still runs every task and decides admission.
    private void pickupDuringRemoval(final ExecutionScenario scenario, final ExecutionScenario.Replay replay) throws Exception {
        final var secondReport = new CountDownLatch(1);
        final var releaseSecond = new CountDownLatch(1);
        final var queued = new AtomicReference<MailSubmission>();
        final var beforeReporting = new CompletableFuture<String>();
        final var competing = new AtomicReference<MailSubmission>();
        final var ownerHandlers = MailSendHandlers.builder().withResultObserver(result -> {
            secondReport.countDown();
            await(releaseSecond, "allow competing send to return");
        }).build();
        try (var relay = new RecordingSmtpServer();
             var owner = sender(relay.port(), execution(scenario), ownerHandlers)) {
            final var worker = executor(owner);
            final var facade = mock(MailSendExecutor.class, delegatesTo(worker));
            doAnswer(call -> {
                // Let the same worker run the cancelled wrapper, then a different send. The second
                // observer proves that the worker has passed afterExecute for the cancelled wrapper.
                release.countDown();
                try {
                    try (var place = owner.async().sendReservation().waitUpTo(Duration.ofSeconds(5)).orElseThrow()) {
                        competing.set(place.sendMail(email));
                    }
                    await(secondReport, "competitor reached reporting");
                    final boolean removed = worker.remove(call.getArgument(0));
                    beforeReporting.complete(removed ? "unexpected removal" : stopStatus(queued.get(), owner));
                    return removed;
                } catch (Exception | AssertionError failure) {
                    // Let cancellation finish even when a test barrier fails. Throwing here would
                    // prevent submission of the report and leave close() waiting for this send.
                    beforeReporting.completeExceptionally(failure);
                    return false;
                }
            }).when(facade).remove(any(MailSendOperation.Turn.class));
            final var handlers = MailSendHandlers.builder().withResultObserver(result -> {
                reports.incrementAndGet();
                observe(result);
            }).build();
            final var execution = AsyncExecutionConfig.builder().withExecutorService(facade).build();
            try (var borrower = sender(relay.port(), execution, handlers)) {
                try {
                    worker.execute(this::hold);
                    await(held, "occupied worker");
                    final var send = borrower.async().sendMail(email);
                    queued.set(send);
                    replay.observe("queued", stopStatus(send, owner));
                    send.requestCancellation();
                    replay.observe("removed", await(beforeReporting, "removal decision"));
                    await(reporting, "reporter after failed removal");
                    replay.observe("reporting", stopStatus(send, owner));
                    releaseReport.countDown();
                    checkCancellation(send, 1);
                    replay.observe("finished", stopStatus(send, owner));
                    releaseSecond.countDown();
                    assertThat(await(competing.get().getOutcome(), "competitor").isSuccessfulAndFullyAccepted()).isTrue();
                    awaitPlaces(owner, 2);
                    assertThat(relay.messages()).hasSize(1);
                } finally {
                    release.countDown();
                    releaseSecond.countDown();
                    releaseReport.countDown();
                }
            }
        }
    }

    private MailSendHandlers cancellationHandlers() {
        return MailSendHandlers.builder().withResultObserver(result -> {
            if (result.getFailure().orElse(null) instanceof MailSendCancelledException) {
                if (reports.incrementAndGet() == 1) {
                    hold();
                } else {
                    observe(result);
                }
            }
        }).build();
    }

    private void reportingBeforePickup(final ExecutionScenario scenario, final ExecutionScenario.Replay replay) throws Exception {
        final boolean retry = scenario.inputs.contains("retry");
        final var handlers = MailSendHandlers.builder().withResultObserver(outcome -> {
            reports.incrementAndGet();
            observe(outcome);
        }).build();
        try (var relay = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> "451 try again");
             });
             var mailer = sender(relay.port(), execution(scenario), handlers);
             var reserve = retry ? mailer.async().sendReservation().reserveIfAvailable().orElseThrow() : null) {
            try {
                holdHandoff(executor(mailer), retry);
                final var send = mailer.async().sendMail(email);
                await(held, "worker handoff");
                replay.observe(retry ? "resuming" : "assigned", stopStatus(send, mailer));
                send.requestCancellation();
                await(reporting, "reporter before worker");
                replay.observe("reporting", stopStatus(send, mailer));
                for (String step : scenario.inputs.subList(2, 4)) {
                    if (step.equals("finish")) {
                        releaseReport.countDown();
                        checkCancellation(send, 1);
                        replay.observe("finished", stopStatus(send, mailer));
                    } else {
                        release.countDown();
                        awaitPlaces(mailer, 1);
                        replay.observe("exited", stopStatus(send, mailer));
                    }
                }
                assertThat(relay.messages()).hasSize(retry ? 1 : 0);
            } finally {
                release.countDown();
                releaseReport.countDown();
            }
        }
    }

    private void holdHandoff(final MailSendExecutor executor, final boolean retry) {
        final var factory = executor.getThreadFactory();
        final var starts = new AtomicInteger();
        executor.setThreadFactory(task -> {
            if (retry && starts.incrementAndGet() == 1) {
                // Let the first worker receive the real 451. The competing reservation
                // keeps the second worker's place scarce without creating a thread.
                return factory.newThread(task);
            }
            if (retry) {
                // The retry already owns admission, but its wrapper is not visible for removal.
                hold();
                return factory.newThread(task);
            }
            // The first task has been assigned to a worker but has not entered run().
            return factory.newThread(() -> {
                hold();
                task.run();
            });
        });
    }

    private static String stopStatus(final MailSubmission send, final Mailer mailer) {
        if (!send.getCompletion().isDone()) {
            return "pending/" + room(mailer);
        }
        final var receipt = send.getOutcome().join().getSubmissionReceipt();
        final String reply = receipt.map(r -> Integer.toString(r.getSmtpResponse().orElseThrow().getReturnCode())).orElse("none");
        return "cancelled-" + reply + "/" + room(mailer);
    }

    private void checkCancellation(final MailSubmission send, final int count) throws Exception {
        final var result = await(send.getOutcome(), "cancelled outcome");
        assertThat(reports).hasValue(count);
        assertThat(observed.get()).isSameAs(result);
        final var failure = await(send.getCompletion().handle((v, error) -> error), "cancelled result");
        assertThat(failure).isInstanceOf(MailSendCancelledException.class);
        assertThat(result.getFailure()).containsSame(failure);
        final var cancelled = (MailSendCancelledException) failure;
        if (result.getSubmissionReceipt().isPresent()) {
            final var receipt = result.getSubmissionReceipt().orElseThrow();
            assertThat(receipt.getStatus()).isEqualTo(MailSubmissionStatus.REJECTED);
            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            assertThat(cancelled.getSubmissionReceipt()).containsSame(receipt);
        } else {
            assertThat(cancelled.getSubmissionReceipt()).isEmpty();
        }
    }

    private void hold() {
        held.countDown();
        await(release, "continue");
    }

    private void observe(final MailSendOutcome result) {
        observed.set(result);
        reporting.countDown();
        await(releaseReport, "release reporter");
    }

    private static void checkGrant(final Mailer mailer) throws Exception {
        final var granted = new CountDownLatch(1);
        try (var listener = mailer.capacity().listener().onAdmissionGranted(grant -> {
            granted.countDown();
            return PullResult.WAIT_FOR_WORK;
        }).register()) {
            await(granted, "a listener can also claim the opening");
            // The grant still belongs to this callback until it returns.
            await(listener.closeAsync(), "listener returned its unused grant");
        }
    }

    private static AsyncExecutionConfig execution(final ExecutionScenario scenario) {
        return AsyncExecutionConfig.builder()
                .withThreadPoolSize(scenario.bound("workers"))
                .withQueueCapacity(scenario.bound("queue"))
                .rejectWhenFull()
                .build();
    }

    private static AsyncExecutionConfig borrowed(final Mailer owner) {
        return AsyncExecutionConfig.builder().withExecutorService(executor(owner)).build();
    }

    private Mailer sender(final int port, final AsyncExecutionConfig config, final MailSendHandlers handlers) {
        return mail.mailerBuilder().withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                        .withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build())
                .withAsyncExecutionConfig(config)
                .withSendHandlers(handlers)
                .buildMailer();
    }

    private static MailSendExecutor executor(final Mailer mailer) {
        return (MailSendExecutor) mailer.getOperationalConfig().getExecutorService();
    }

    private static String room(final Mailer mailer) {
        final var reservation = mailer.async().sendReservation().reserveIfAvailable();
        reservation.ifPresent(SendReservation::close);
        return reservation.isPresent() ? "free" : "busy";
    }

    private static void awaitPlaces(final Mailer mailer, final int count) throws InterruptedException {
        final var places = new ArrayList<SendReservation>();
        try {
            for (int i = 0; i < count; i++) {
                places.add(mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(5))
                        .orElseThrow(() -> ReplayBarrier.timeout("all competitor places")));
            }
            assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
        } finally {
            places.forEach(SendReservation::close);
        }
    }
}
