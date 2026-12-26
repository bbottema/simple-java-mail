package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Retained callbacks from an earlier handoff must be inert even while an accepted send is draining. */
@Timeout(40)
@SuppressWarnings("try")
class RetryTurnTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<retry@example.test>")
            .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
    private final AtomicInteger submissions = new AtomicInteger();
    private final List<MailSendOutcome> reports = new CopyOnWriteArrayList<>();

    private MailerRegularBuilder<?> builder(final int port) {
        return mail.mailerBuilder()
                .withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                        .withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1)).withWaitingCapacity(1).build());
    }

    private RecordingSmtpServer relay(final int refusals) throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, ignored -> submissions.incrementAndGet() <= refusals
                    ? "451 try again" : "250 accepted");
        });
    }

    private static final Map<String, String> SCHEDULES = Map.ofEntries(
            Map.entry("late-alarm", "start repeat old-alarm fire late-throw old-task accept finish"),
            Map.entry("late-task", "start repeat fire late-throw old-task accept finish"),
            Map.entry("drain", "start reserve drain repeat accept finish"),
            Map.entry("competition", "start reserve reject finish"),
            Map.entry("stop-first", "start reserve cancel fire finish"),
            Map.entry("reject-first", "start reserve reject cancel finish"));

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetryTurnTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none"), scenario.id + " expects a finite retry");
        final String mode = scenario.variant;
        final String requested = String.join(" ", scenario.inputs);
        if (scenario.driver == ExecutionDriver.RETRY_GUARD) {
            require(OWNERS.containsKey(mode), scenario.id + " unsupported owner");
            final String expected = mode.equals("rejected") ? "start attempt-close reject finish"
                    : "start attempt-close accept after-close reject finish";
            require(requested.equals(expected), scenario.id + " unsupported close sequence");
            scenario.checkConfiguration(Map.of("attempts", 3),
                    Map.of("Guard", "All", "StopOverridesAcceptance", false, "ReleaseBeforeReporting", false), constants);
        } else {
            require(requested.equals(SCHEDULES.get(mode)), scenario.id + " unsupported retry schedule");
            scenario.checkConfiguration(Map.of("attempts", 3, "waiting", 1),
                    Map.of("Guard", "All", "StopOverridesAcceptance", false, "ReleaseBeforeReporting", false,
                            "Fault", "none"), constants);
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        if (scenario.driver == ExecutionDriver.RETRY_GUARD) {
            exerciseGuard(scenario.variant, replay::observe);
        } else {
            retry(scenario.variant, replay::observe);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void retry(final String mode, final BiConsumer<String, String> observe) throws Exception {
        final boolean stale = mode.startsWith("late-");
        final var timers = new CapturedAlarms(mode.equals("late-alarm"));
        final var executor = new RetryExecutor();
        final var execution = stale ? AsyncExecutionConfig.builder().withExecutorService(executor).build()
                : AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).rejectWhenFull().build();
        final var caller = Executors.newSingleThreadExecutor();
        try (var smtp = relay(2); var sender = builder(smtp.port()).withAsyncExecutionConfig(execution).buildMailer()) {
            final var mailer = (MailerImpl) sender;
            final var owner = new MailSendOperations(mailer.getOperationalConfig(), timers);
            final var notified = new CountDownLatch(1);
            final var releaseNotification = new CountDownLatch(1);
            final var attempt = new MailSendObserverNotifier(outcome -> {
                reports.add(outcome);
                if (mode.equals("reject-first")) {
                    notified.countDown();
                    await(releaseNotification, "allow the rejection observer to return");
                }
            }, false).beginAttempt(email);
            final var operation = owner.beginEmail(attempt);
            attempt.readyForAdmission();
            final var scheduled = caller.submit(() -> operation.schedule(() -> submit(mailer, attempt, operation)));
            try {
                await(timers.first, "first refusal parked");
                observe.accept("first", parked(operation, owner));
                if (stale) {
                    timers.original.run();
                    await(timers.second, "second refusal parked");
                    observe.accept("second", parked(operation, owner));
                    if (mode.equals("late-alarm")) {
                        // Repeat the first alarm, then let its original schedule() call fail.
                        timers.original.run();
                        timers.release.countDown();
                        await(scheduled, "first timer threw after firing");
                        observe.accept("stale-alarm", parked(operation, owner));
                    }
                    // Make the last ticket due before the previous executor call throws.
                    timers.next.run();
                    executor.allowThrow.countDown();
                    await(CompletableFuture.anyOf(executor.replayed, operation.handle().getCompletion().handle((v, e) -> e)),
                            "retained work ran or send completed");
                    observe.accept("stale-task", parked(operation, owner));
                    executor.allowFinal.countDown();
                    timers.release.countDown();
                    await(scheduled, "initial handoff returned");
                } else {
                    await(scheduled, "first turn handed over");
                    resumeOrStop(mode, observe, timers, owner, operation, sender, notified, releaseNotification);
                }
                finish(operation, smtp, observe);
            } finally {
                timers.release.countDown();
                executor.allowThrow.countDown();
                executor.allowFinal.countDown();
                releaseNotification.countDown();
                operation.handle().requestCancellation();
                await(owner.shutdown(), "drain send owner");
            }
        } finally {
            caller.shutdownNow();
            executor.shutdownNow();
            timers.shutdownNow();
            ReplayBarrier.awaitTermination(caller);
            ReplayBarrier.awaitTermination(executor);
            ReplayBarrier.awaitTermination(timers);
        }
    }

    // Supply only a controllable retry timer. Route, envelope, SMTP and cleanup all run through real SJM owners.
    private MailSubmissionReceipt submit(final MailerImpl sender, final MailSendAttempt attempt,
                                        final MailSendOperation<MailSubmissionReceipt> operation) {
        attempt.started();
        final var control = operation.control();
        final var ready = new MailConnectionRoute<>(sender, attempt, control, (destination, selected, stages) ->
                ReadyMailSend.prepare(sender, destination, selected, stages, email, attempt, control)).execute();
        return operation.executeRetrying(ready.retryingSubmission(sender.replayBudget()));
    }

    private String parked(final MailSendOperation<?> operation, final MailSendOperations owner) {
        if (operation.handle().getCompletion().isDone() || !waitingPermitHeld(operation, owner)) {
            return submissions + "/lost";
        }
        return submissions + "/parked";
    }

    private static boolean waitingPermitHeld(final MailSendOperation<?> operation, final MailSendOperations owner) {
        try (var ignored = owner.reserveRetry(operation, Duration.ofHours(1))) {
            return false;
        } catch (MailerException full) {
            assertThat(full).hasMessageContaining("waiting capacity");
            return true;
        }
    }

    private void resumeOrStop(final String mode, final BiConsumer<String, String> observe, final CapturedAlarms timers,
                              final MailSendOperations owner, final MailSendOperation<MailSubmissionReceipt> operation,
                              final Mailer sender, final CountDownLatch notified, final CountDownLatch releaseNotification) throws Exception {
        if (mode.equals("drain")) {
            try (var place = sender.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                observe.accept("claim", sender.async().sendReservation().reserveIfAvailable().isEmpty() ? "only" : "extra");
            }
            final var closing = owner.shutdown();
            observe.accept("draining", closing.isDone() ? "closed" : "pending");
            timers.original.run();
            await(timers.second, "second retry during drain");
            observe.accept("second", parked(operation, owner));
            timers.next.run();
            await(closing, "finish draining");
            return;
        }

        try (var competitor = sender.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            observe.accept("claim", sender.async().sendReservation().reserveIfAvailable().isEmpty() ? "only" : "extra");
            if (mode.equals("stop-first")) {
                operation.handle().requestCancellation();
            }
            timers.original.run();
            if (mode.equals("reject-first")) {
                await(notified, "rejection decided before cancellation");
                assertThat(operation.handle().getCompletion()).isNotDone();
                operation.handle().requestCancellation();
                releaseNotification.countDown();
            }
            await(operation.handle().getCompletion().handle((v, failure) -> failure), "retry terminal");
        }
    }

    private void finish(final MailSendOperation<MailSubmissionReceipt> operation, final RecordingSmtpServer smtp,
                        final BiConsumer<String, String> observe) throws Exception {
        final var result = await(operation.handle().getCompletion().handle((v, error) -> error == null ? v : error), "terminal send");
        assertThat(reports).hasSize(1);
        final var receipt = reports.get(0).getSubmissionReceipt().orElseThrow();
        if (result instanceof MailSubmissionReceipt) {
            assertThat(result).isSameAs(receipt);
            assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
            observe.accept("terminal", submissions + "/accepted");
        } else {
            assertThat(reports.get(0).getFailure()).containsSame((Throwable) result);
            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            if (result instanceof MailSendCancelledException) {
                assertThat(((MailSendCancelledException) result).getSubmissionReceipt()).containsSame(receipt);
                observe.accept("terminal", submissions + "/cancelled-451");
            } else {
                assertThat(result).isInstanceOf(MailSubmissionException.class);
                assertThat(((MailSubmissionException) result).getSubmissionReceipt()).containsSame(receipt);
                observe.accept("terminal", submissions + "/rejected-451");
            }
        }
        assertThat(smtp.messages()).hasSize(submissions.get()).allSatisfy(bytes -> assertThat(bytes).isEqualTo(smtp.messages().get(0)));
    }


    private static final Map<String, Integer> OWNERS = Map.of(
            "initiator", 0, "middle", 1, "destination", 2, "unrelated", 3, "rejected", 1);

    private void exerciseGuard(final String mode, final BiConsumer<String, String> observe) throws Exception {
        final var selected = new AtomicReference<Mailer>();
        final var users = new AtomicReference<List<Mailer>>();
        final var started = new CompletableFuture<Thread>();
        final var before = new CompletableFuture<String>();
        final var after = new CompletableFuture<String>();
        final boolean reject = mode.equals("rejected");
        final var executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, new LinkedBlockingQueue<>()) {
            private int count;

            @Override
            public void execute(final Runnable task) {
                if (++count == 1) {
                    super.execute(task);
                    return;
                }
                started.complete(Thread.currentThread());
                before.complete(closeResult(selected.get()));
                if (!reject) {
                    task.run();
                    after.complete(users.get().stream().map(RetryTurnTest::closeResult)
                            .allMatch("closed"::equals) ? "closed" : "guarded");
                }
                throw new RejectedExecutionException("retry handoff failed");
            }
        };
        final var policy = FailoverPolicy.builder().build();
        try (var a = new RecordingSmtpServer((peer, connection) -> peer.close());
             var b = new RecordingSmtpServer((peer, connection) -> peer.close());
             var c = relay(1);
             var destination = builder(c.port()).buildMailer();
             var middle = builder(b.port()).withFailoverMailer(destination, policy).buildMailer();
             var source = builder(a.port()).withFailoverMailer(middle, policy)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(reports::add).build()).buildMailer();
             var unrelated = builder(a.port()).withTransportModeLoggingOnly(true).buildMailer()) {
            users.set(List.of(source, middle, destination, unrelated));
            selected.set(users.get().get(OWNERS.get(mode)));
            final var send = source.async().sendMail(email);
            final var dispatcher = await(started, "retry handoff");
            try {
                observe.accept("handoff", await(before, "blocking close during retry"));
                if (!reject) {
                    observe.accept("after", await(after, "close on same handoff thread after release"));
                }
            } catch (AssertionError failure) {
                dispatcher.interrupt();
                throw failure;
            }
            final var outcome = await(send.getOutcome(), "send completed");
            assertThat(reports).containsExactly(outcome);
            final var receipt = outcome.getSubmissionReceipt().orElseThrow();
            if (outcome.isSuccessful()) {
                assertThat(receipt).isSameAs(send.getCompletion().join());
                observe.accept("result", "accepted");
            } else {
                assertThat(outcome.getFailure().orElseThrow()).isInstanceOf(MailSubmissionException.class);
                assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
                observe.accept("result", "rejected-451");
            }
            assertThat(c.messages()).hasSize(reject ? 1 : 2);
            assertThat(a.messages()).isEmpty();
            assertThat(b.messages()).isEmpty();
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    private static String closeResult(final Mailer participant) {
        final Throwable failure = catchThrowable(participant::close);
        if (failure == null) {
            return "closed";
        }
        if (failure instanceof IllegalStateException && failure.getMessage().contains("own shutdown")) {
            return "guarded";
        }
        return "unexpected " + failure.getClass().getName();
    }

    private static final class CapturedAlarms extends ScheduledThreadPoolExecutor {
        private final CountDownLatch first = new CountDownLatch(1);
        private final CountDownLatch second = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final boolean holdFirst;
        private volatile Runnable original;
        private volatile Runnable next;

        CapturedAlarms(final boolean holdFirst) {
            super(1);
            this.holdFirst = holdFirst;
        }

        @Override public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
            if (original == null) {
                original = alarm;
                first.countDown();
                if (holdFirst) {
                    await(release, "return obsolete timer rejection");
                    throw new RejectedExecutionException("late timer rejection");
                }
            } else {
                next = alarm;
                second.countDown();
            }
            return super.schedule(alarm, 1, TimeUnit.HOURS);
        }
    }

    private static final class RetryExecutor extends ThreadPoolExecutor {
        private final CompletableFuture<Void> replayed = new CompletableFuture<>();
        private final CountDownLatch allowThrow = new CountDownLatch(1);
        private final CountDownLatch allowFinal = new CountDownLatch(1);
        private final AtomicInteger handoffs = new AtomicInteger();
        private Runnable previous;

        RetryExecutor() {
            super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        @Override public void execute(final Runnable task) {
            switch (handoffs.incrementAndGet()) {
                case 1:
                    task.run();
                    break;
                case 2:
                    previous = task;
                    task.run();
                    await(allowThrow, "late executor throw");
                    throw new RejectedExecutionException("late executor rejection");
                case 3:
                    previous.run();
                    replayed.complete(null);
                    await(allowFinal, "enter third turn");
                    task.run();
                    break;
                default:
                    throw new AssertionError("Unexpected handoff");
            }
        }
    }
}
