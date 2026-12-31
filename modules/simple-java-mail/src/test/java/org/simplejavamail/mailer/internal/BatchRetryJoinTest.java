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
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Closing the middle route must drain the batch, including a retry on its existing worker. */
@Timeout(40)
@SuppressWarnings("try")
class BatchRetryJoinTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build();
    private final CountDownLatch gap = new CountDownLatch(1);
    private final CountDownLatch readNext = new CountDownLatch(1);
    private final CountDownLatch waiting = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CountDownLatch reporting = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final List<MailSendOutcome> reports = new CopyOnWriteArrayList<>();
    private final List<Thread> threads = new CopyOnWriteArrayList<>();
    private final AtomicInteger iterations = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger tasks = new AtomicInteger();
    private final AtomicInteger uploads = new AtomicInteger();
    private final AtomicReference<String> guard = new AtomicReference<>();
    private final AtomicReference<String> reportGuard = new AtomicReference<>();
    private final AtomicReference<Duration> requestedDelay = new AtomicReference<>();
    private MailerImpl middle;

    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(BatchRetryJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid configuration");
        require(List.of("first drain wait accept report finish", "first wait close accept report finish",
                "first wait accept report close finish", "first wait close cancel report finish",
                "first wait close refuse report finish").contains(String.join(" ", scenario.inputs)),
                scenario.id + " unsupported retained retry schedule");
        scenario.checkConfiguration(Map.of("emails", 2, "attempts", 2),
                Map.of("Variant", "correct", "Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        run(scenario.inputs);
        replay.finish();
        scenario.report();
    }

    private void run(final List<String> inputs) throws Exception {
        final var executor = Executors.newSingleThreadExecutor();
        final var retry = MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build();
        try (var a = new RecordingSmtpServer((peer, connection) -> peer.close());
             var b = new RecordingSmtpServer((peer, connection) -> peer.close());
             var c = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> reply(inputs));
             });
             var selected = builder(c.port()).withMailSendRetryPolicy(retry).buildMailer();
             var participant = builder(b.port()).withFailoverMailer(selected, policy).buildMailer();
             var owner = builder(a.port()).withFailoverMailer(participant, policy)
                     .withAsyncExecutionConfig(execution(executor))
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(this::observe).build()).buildMailer()) {
            middle = (MailerImpl) participant;
            try {
                batch(owner, inputs);
                // Reuse the physical worker after the batch. Its old guard must have gone.
                final var after = executor.submit(() -> {
                    assertThat(Thread.currentThread()).isSameAs(threads.get(0));
                    return catchThrowable(middle::close);
                });
                assertThat(await(after, "worker left all delegated scopes")).isNull();
                assertThat(a.messages()).isEmpty();
                assertThat(b.messages()).isEmpty();
                assertThat(c.connectionCount()).isOne();
                assertThat(c.messages()).hasSize(uploads.get());
                assertThat(c.messages().get(0)).isNotEqualTo(c.messages().get(1));
                if (uploads.get() == 3) {
                    assertThat(c.messages().get(2)).isEqualTo(c.messages().get(1));
                }
            } finally {
                readNext.countDown();
                resume.countDown();
                finish.countDown();
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    private String reply(final List<String> inputs) {
        final int index = uploads.incrementAndGet();
        if (index == 2) {
            return "451 try again";
        }
        return index == 3 && inputs.contains("refuse") ? "550 refused" : "250 accepted";
    }

    // Only the batch worker sees this barrier. The real retry wait still handles stop requests.
    private AsyncExecutionConfig execution(final ExecutorService executor) {
        final var facade = mock(ExecutorService.class, delegatesTo(executor));
        doAnswer(call -> {
            tasks.incrementAndGet();
            final Runnable work = call.getArgument(0);
            executor.execute(() -> {
                try (var wait = mockStatic(MailSendRetryWait.class)) {
                    wait.when(() -> MailSendRetryWait.await(any(Duration.class), any(MailSendControl.class)))
                            .thenAnswer(invocation -> {
                                threads.add(Thread.currentThread());
                                requestedDelay.set(invocation.getArgument(0));
                                guard.set(closeFromWorker());
                                waiting.countDown();
                                await(resume, "complete the retry wait");
                                return invocation.callRealMethod();
                            });
                    work.run();
                }
            });
            return null;
        }).when(facade).execute(any(Runnable.class));
        return AsyncExecutionConfig.builder().withExecutorService(facade).build();
    }

    private String closeFromWorker() {
        // A missing participant would block the very worker needed to drain the batch.
        if (!middle.operations().isCurrentOperation()) {
            return "unguarded";
        }
        final var failure = catchThrowable(middle::close);
        return failure instanceof IllegalStateException && failure.getMessage().contains("own shutdown")
                ? "guarded" : "unguarded";
    }

    private Iterator<Email> source() {
        iterations.incrementAndGet();
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                if (reads.get() == 1) {
                    gap.countDown();
                    await(readNext, "allow the second email");
                }
                return reads.get() < 2;
            }

            @Override
            public Email next() {
                final int number = reads.incrementAndGet();
                return mail.emailBuilder().startingBlank().fixingMessageId("<message" + number + "@example.org>")
                        .from("sender@example.org").to("reader@example.org").withPlainText("invoice " + number).buildEmail();
            }
        };
    }

    private void observe(final MailSendOutcome result) {
        threads.add(Thread.currentThread());
        reports.add(result);
        if (reports.size() == 2) {
            reportGuard.set(closeFromWorker());
            reporting.countDown();
            await(finish, "release the second outcome");
        }
    }

    private void batch(final Mailer owner, final List<String> inputs) throws Exception {
        final var send = owner.async().sendMailsInSimpleBatch(this::source);
        await(gap, "between lazy emails");
        replay.observe("gap", reports.size() == 1 && reads.get() == 1 ? "first" : "wrong");
        assertThat(reports.get(0).isSuccessfulAndFullyAccepted()).isTrue();
        CompletableFuture<Void> closing = inputs.contains("drain") ? middle.closeAsync() : null;
        readNext.countDown();
        await(waiting, "second email temporarily refused");
        replay.observe("worker", guard.get());
        assertThat(requestedDelay.get()).isEqualTo(Duration.ofNanos(1));
        assertThat(uploads).hasValue(2);
        assertThat(reports).hasSize(1);
        if (closing == null && inputs.get(2).equals("close")) {
            closing = middle.closeAsync();
        }
        if (inputs.contains("cancel")) {
            send.requestCancellation();
        }
        resume.countDown();
        await(reporting, "second outcome still holds B");
        assertThat(reportGuard.get()).isEqualTo("guarded");
        if (closing == null) {
            closing = middle.closeAsync();
        }
        replay.observe("draining", closing.isDone() ? "closed" : "waiting");
        assertThat(send.getCompletion()).isNotDone();
        finish.countDown();
        final var failure = await(send.getCompletion().handle((v, error) -> error), "batch result");
        await(closing, "middle participant drained");
        assertThat(iterations).hasValue(1);
        assertThat(reads).hasValue(2);
        assertThat(tasks).hasValue(1);
        assertThat(reports).hasSize(2);
        assertThat(threads).hasSize(3).containsOnly(threads.get(0));
        replay.observe("result", verifyOutcome(failure) + "/" + uploads.get());
    }

    private String verifyOutcome(final Throwable failure) {
        final var result = reports.get(1);
        final var receipt = result.getSubmissionReceipt().orElseThrow();
        assertThat(result.getInitialMessageId()).isEqualTo("<message2@example.org>");
        assertThat(result.getFailure().orElse(null)).isSameAs(failure);
        if (failure == null) {
            assertThat(result.isSuccessfulAndFullyAccepted()).isTrue();
            return "success/ACCEPTED";
        }
        final String status;
        if (failure instanceof MailSendCancelledException) {
            status = "cancelled";
            assertThat(((MailSendCancelledException) failure).getSubmissionReceipt()).containsSame(receipt);
        } else {
            status = "failure";
            assertThat(((MailSubmissionException) failure).getSubmissionReceipt()).containsSame(receipt);
        }
        return status + "/" + receipt.getSmtpResponse().orElseThrow().getReturnCode();
    }

    private MailerRegularBuilderImpl builder(final int port) {
        return (MailerRegularBuilderImpl) mail.mailerBuilder()
                .withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build());
    }
}
