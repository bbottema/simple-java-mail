package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailFailureKind;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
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

/** Hold the only worker while another sender entrusts real mail to the executor. */
@Timeout(35)
@SuppressWarnings("try")
class WorkerReplacementTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<replacement@example.org>")
            .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
    private final CountDownLatch occupied = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch exited = new CountDownLatch(1);
    private final CountDownLatch queued = new CountDownLatch(1);
    private final CountDownLatch received = new CountDownLatch(1);
    private final CountDownLatch allowReply = new CountDownLatch(1);
    private final AtomicInteger submissions = new AtomicInteger();
    private final AtomicInteger reports = new AtomicInteger();
    private final AtomicReference<MailSendOutcome> outcome = new AtomicReference<>();
    private final IllegalStateException startup = new IllegalStateException("Worker startup failed");
    private final AtomicReference<Runnable> lateTask = new AtomicReference<>();
    private MailSendExecutor executor;
    private ThreadFactory threads;
    private MailSubmission send;
    private CompletableFuture<Throwable> failedStart;
    private CompletableFuture<Void> closing;
    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(WorkerReplacementTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid worker configuration");
        final int queue = scenario.bound("queue");
        final var schedule = String.join(" ", scenario.inputs);
        final var direct = Set.of("pickup late-throw finish", "fail-direct finish", "decline-direct run-late finish", "restart finish");
        final var buffered = Set.of("occupy queue crash decline finish", "occupy queue drain crash throw finish",
                "occupy queue crash start finish", "occupy queue crash rescue finish", "occupy queue startup-failed throw finish",
                "occupy queue startup-failed start finish", "occupy retry crash decline finish", "occupy retry crash throw finish",
                "occupy retry drain crash start finish");
        require(queue == 0 ? direct.contains(schedule) : queue == 1 && buffered.contains(schedule),
                scenario.id + " unsupported worker schedule");
        scenario.checkConfiguration(Map.of("workers", 1, "queue", queue), Map.of("QueueSize", queue, "Variant", "correct"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        execute(scenario.inputs, scenario.bound("queue"));
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void execute(final List<String> inputs, final int queue) throws Exception {
        final boolean retry = inputs.contains("retry");
        try (var relay = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> reply(retry, inputs.contains("pickup")));
             });
             var owner = sender(relay.port(), AsyncExecutionConfig.builder().withThreadPoolSize(1)
                     .withQueueCapacity(queue).rejectWhenFull().build())) {
            executor = (MailSendExecutor) owner.getOperationalConfig().getExecutorService();
            threads = executor.getThreadFactory();
            try (var borrower = retry ? sender(relay.port(), borrowedQueue()) : null) {
                try {
                    run(inputs, owner, borrower == null ? owner : borrower);
                } finally {
                    release.countDown();
                    allowReply.countDown();
                    executor.setThreadFactory(threads);
                    if (send != null) {
                        send.requestCancellation();
                    }
                    // A broken worker-replacement decision must fail at the queue
                    // checkpoint without leaving close() waiting for an orphaned turn.
                    if (!executor.getQueue().isEmpty()) {
                        executor.prestartCoreThread();
                    }
                }
            }
        }
    }

    private String reply(final boolean retry, final boolean hold) {
        final int index = submissions.incrementAndGet();
        received.countDown();
        if (hold) {
            await(allowReply, "allow SMTP reply");
        }
        return retry && index == 1 ? "451 try again" : "250 accepted";
    }

    private Mailer sender(final int port, final AsyncExecutionConfig execution) {
        final var handlers = MailSendHandlers.builder().withResultObserver(result -> {
            reports.incrementAndGet();
            outcome.set(result);
        }).build();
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

    // Let the first send finish and receive its 451. On the retry handoff
    // put an unrelated task onto that same worker before queuing the retry.
    private AsyncExecutionConfig borrowedQueue() {
        final var facade = mock(ExecutorService.class, delegatesTo(executor));
        final var handoffs = new AtomicInteger();
        doAnswer(call -> {
            final boolean retry = handoffs.incrementAndGet() == 2;
            if (retry) {
                occupy();
            }
            executor.execute(call.getArgument(0));
            if (retry) {
                queued.countDown();
            }
            return null;
        }).when(facade).execute(any(Runnable.class));
        return AsyncExecutionConfig.builder().withExecutorService(facade).build();
    }

    private void run(final List<String> inputs, final Mailer owner, final Mailer sender) throws Exception {
        for (String input : inputs) {
            switch (input) {
                case "occupy":
                    prepareIncumbent(inputs);
                    break;
                case "queue":
                case "retry":
                    send = sender.async().sendMail(email);
                    if (input.equals("retry")) {
                        await(queued, "retry queued behind busy worker");
                    }
                    replay.observe("queued", executor.getQueue().size() + "/" + room(owner));
                    break;
                case "drain":
                    closing = sender.closeAsync();
                    replay.observe("draining", closing.isDone() ? "closed" : "waiting");
                    break;
                case "crash":
                case "startup-failed":
                    replaceWorker(inputs);
                    break;
                case "decline":
                case "throw":
                    replay.observe("replacement", executor.getQueue().isEmpty() ? "retired" : "stranded");
                    break;
                case "rescue":
                case "start":
                    await(received, "successful replacement");
                    break;
                case "pickup":
                    lateHandoff(sender);
                    break;
                case "late-throw":
                    replay.observe("handoff", room(owner));
                    allowReply.countDown();
                    break;
                case "fail-direct":
                    executor.setThreadFactory(task -> { throw startup; });
                    send = sender.async().sendMail(email);
                    break;
                case "decline-direct":
                    declineDirect(sender);
                    break;
                case "run-late":
                    try (var reservation = owner.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                        lateTask.get().run();
                        replay.observe("late", submissions.get() + "/" + room(owner));
                    }
                    break;
                case "restart":
                    restart(owner);
                    break;
                case "finish":
                    finish(owner, inputs);
                    break;
                default:
                    throw new AssertionError(input);
            }
        }
    }

    private void prepareIncumbent(final List<String> inputs) {
        if (inputs.contains("startup-failed")) {
            executor.setThreadFactory(task -> {
                occupied.countDown();
                await(release, "let first worker creation fail");
                throw startup;
            });
            failedStart = CompletableFuture.supplyAsync(() -> {
                try {
                    executor.execute(() -> { throw new AssertionError("first worker should not start"); });
                    return null;
                } catch (RuntimeException failure) {
                    return failure;
                }
            });
            await(occupied, "first worker creation");
        } else {
            executor.setThreadFactory(task -> {
                final var thread = threads.newThread(task);
                thread.setUncaughtExceptionHandler((dead, failure) -> exited.countDown());
                return thread;
            });
            if (!inputs.contains("retry")) {
                occupy();
            }
        }
    }

    private void occupy() {
        executor.execute(() -> {
            occupied.countDown();
            await(release, "release the dying worker");
            throw new AssertionError("unrelated task terminated the worker");
        });
        await(occupied, "unrelated task running");
    }

    private void replaceWorker(final List<String> inputs) throws Exception {
        final var replacements = new AtomicInteger();
        executor.setThreadFactory(task -> {
            // Rescue lets the JDK decline once, then accepts the Mailer’s own recovery request.
            if (inputs.contains("decline") || (inputs.contains("rescue") && replacements.getAndIncrement() == 0)) {
                return null;
            }
            if (inputs.contains("throw")) {
                throw new IllegalStateException("replacement unavailable");
            }
            return threads.newThread(task);
        });
        release.countDown();
        if (failedStart == null) {
            await(exited, "JDK and Mailer replacement attempts");
        } else {
            assertThat(await(failedStart, "startup failure")).isSameAs(startup);
        }
    }

    // Force the direct handoff through rejection and then supply a real worker.
    // The rejection handler throws only after the relay has received DATA.
    private void lateHandoff(final Mailer sender) {
        final var handoff = executor.getRejectedExecutionHandler();
        executor.setThreadFactory(task -> null);
        executor.setRejectedExecutionHandler((task, pool) -> {
            executor.setThreadFactory(threads);
            handoff.rejectedExecution(task, pool);
            await(received, "SMTP submission began before handoff threw");
            throw startup;
        });
        send = sender.async().sendMail(email);
    }

    private void declineDirect(final Mailer sender) {
        final var handoff = executor.getRejectedExecutionHandler();
        executor.setThreadFactory(task -> null);
        executor.setRejectedExecutionHandler((task, pool) -> {
            lateTask.set(task);
            handoff.rejectedExecution(task, pool);
        });
        send = sender.async().sendMail(email);
    }

    private void restart(final Mailer sender) throws Exception {
        final var expired = new CountDownLatch(1);
        executor.setKeepAliveTime(1, TimeUnit.MILLISECONDS);
        executor.allowCoreThreadTimeOut(true);
        executor.setThreadFactory(task -> {
            final var thread = new Thread(() -> {
                task.run();
                expired.countDown();
            }, "expiring-worker");
            thread.setDaemon(true);
            return thread;
        });
        executor.prestartCoreThread();
        await(expired, "last idle worker exit");
        executor.setThreadFactory(threads);
        send = sender.async().sendMail(email);
    }

    private void finish(final Mailer owner, final List<String> inputs) throws Exception {
        final var result = await(send.getOutcome(), "terminal outcome");
        final var failure = result.getFailure().orElse(null);
        final var completion = await(send.getCompletion().handle((receipt, error) -> error == null ? receipt : error), "receipt or failure");
        assertThat(result).isSameAs(outcome.get());
        assertThat(reports).hasValue(1);
        assertThat(result.getAdmissionRejectionReason()).isNull();
        final String status = terminalStatus(result, failure, completion, inputs.contains("fail-direct"));
        replay.observe("result", status + "/" + submissions.get());
        if (closing != null) {
            await(closing, "graceful drain");
        }
        if (closing == null || inputs.contains("retry")) {
            probeEveryPlace(owner, inputs.contains("queue") || inputs.contains("retry") ? 2 : 1);
        }
    }

    private String terminalStatus(final MailSendOutcome result, final Throwable failure, final Object completion, final boolean failedDirect) {
        if (result.isSuccessfulAndFullyAccepted()) {
            assertThat(completion).isSameAs(result.getSubmissionReceipt().orElseThrow());
            return "accepted";
        }
        assertThat(failure).isSameAs(completion);
        if (failure instanceof MailSubmissionException) {
            final var receipt = result.getSubmissionReceipt().orElseThrow();
            assertThat(((MailSubmissionException) failure).getSubmissionReceipt()).containsSame(receipt);
            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            assertThat(failure.getSuppressed()).anyMatch(this::capacityFailure);
            return "451";
        }
        assertThat(result.getSubmissionReceipt()).isEmpty();
        if (failedDirect) {
            assertThat(failure).isSameAs(startup);
        } else {
            assertThat(capacityFailure(failure)).isTrue();
        }
        return "unavailable";
    }

    private boolean capacityFailure(final Throwable failure) {
        return failure instanceof MailException && ((MailException) failure).getKind() == MailFailureKind.CAPACITY;
    }

    private static String room(final Mailer owner) {
        final var reservation = owner.async().sendReservation().reserveIfAvailable();
        reservation.ifPresent(SendReservation::close);
        return reservation.isPresent() ? "free" : "busy";
    }

    private static void probeEveryPlace(final Mailer owner, final int count) throws Exception {
        final var held = new ArrayList<SendReservation>();
        try {
            for (int i = 0; i < count; i++) {
                held.add(owner.async().sendReservation().waitUpTo(Duration.ofSeconds(5)).orElseThrow());
            }
            assertThat(owner.async().sendReservation().reserveIfAvailable()).isEmpty();
        } finally {
            held.forEach(SendReservation::close);
        }
    }
}
