package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.execution.PickupExecutor;
import testutil.smtp.RecordingSmtpServer;

import java.util.Arrays;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

@Timeout(25)
class MailerPickupContractTest {
    private enum Operation { TEST_CONNECTION, CONNECTION, ALL_CONNECTIONS, RECIPIENTS, ALL_RECIPIENTS, SEND }

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email draft = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();

    static Stream<Arguments> handoffs() {
        return Arrays.stream(Operation.values()).flatMap(operation ->
                PickupExecutor.schedules().map(executor -> Arguments.of(operation, executor)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("handoffs")
    void onlyTheWinningWorkerMayAct(final Operation operation, final PickupExecutor executor) throws Exception {
        final Mailer mailer = buildMailer(operation, executor, executor::effect);
        try {
            final var result = submit(operation, mailer, executor);
            executor.checkAtReturn();
            if (result != null && !executor.pickedUp()) {
                assertSchedulingFailure(result, executor.problem());
            }
            if (result != null && executor.inProgress()) {
                assertThat(result).isNotDone();
            }
            // Leave admission open for unclaimed checks so shutdown cannot mask a stale callback.
            final var closing = executor.inProgress() ? mailer.closeAsync() : null;
            if (closing != null) {
                assertThat(closing).isNotDone();
            }
            executor.drainCopies();
            if (result != null && executor.pickedUp()) {
                assertWorkerResult(operation, await(result, "winning result"));
            }
            await(closing == null ? mailer.closeAsync() : closing, "check or send drained");
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            executor.close();
            await(mailer.closeAsync(), "Mailer cleanup");
        }
    }

    @Test
    void rejectionAfterPickupBeforeTokenLookupCannotReplaceTheWorker() throws Exception {
        final var pickedUp = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var readers = ConcurrentHashMap.<Thread>newKeySet();
        final var suppliers = new CopyOnWriteArrayList<Thread>();
        final var executor = new ThreadPoolExecutor(2, 2, 0, SECONDS, new LinkedBlockingQueue<>()) {
            private Runnable retained;
            private int rejections;

            @Override public void execute(final Runnable command) {
                assertThat(retained).as("only one submission").isNull();
                retained = command;
                super.execute(command);
                await(pickedUp, "worker inside route capture");
                rejections++;
                throw new RejectedExecutionException("late failure");
            }

            FutureTask<Thread> runRetainedCopy() {
                final var copy = new FutureTask<>(() -> {
                    retained.run();
                    return Thread.currentThread();
                });
                super.execute(copy);
                return copy;
            }
        };
        // Stop in the first settings read, before taking the diagnostic lock or asking for a token.
        final Thread submitter = Thread.currentThread();
        final var settings = new Properties() {
            @Override public String getProperty(final String key) {
                if ("mail.transport.protocol".equals(key) && Thread.currentThread() != submitter
                        && readers.add(Thread.currentThread()) && pickedUp.getCount() > 0) {
                    pickedUp.countDown();
                    await(resume, "executor rejected after pickup");
                }
                return super.getProperty(key);
            }
        };
        settings.setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
        settings.setProperty("mail.smtp.user", "operator");
        try (var relay = new RecordingSmtpServer((peer, ledger) -> {
                 ledger.greet(peer, "250-localhost\r\n250 AUTH XOAUTH2");
                 assertThat(peer.readLine().startsWith("AUTH XOAUTH2 ")).isTrue();
                 peer.reply("235 authenticated");
                 peer.quit();
             });
             var mailer = mail.mailerBuilder(ProbeSessionTest.session(relay, settings))
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                     .withOAuth2AccessTokenProvider(() -> {
                         suppliers.add(Thread.currentThread());
                         return "synthetic";
                     }).buildMailer()) {
            final CompletableFuture<MailRouteReport<SmtpConnectionReport>> result;
            final Thread winner;
            try {
                result = mailer.async().probe().withAuthentication().allRoutes().connection();
                assertThat(executor.rejections).isOne();
                assertThat(readers).hasSize(1);
                winner = readers.iterator().next();
                assertThat(result).as("worker still owns the inspection").isNotDone();
                assertThat(await(executor.runRetainedCopy(), "second worker returned")).isNotSameAs(winner);
                assertThat(readers).as("only the owner can enter the check").containsExactly(winner);
                assertThat(suppliers).as("no token requested before release").isEmpty();
                assertThat(relay.connectionCount()).isZero();
            } finally {
                resume.countDown();
            }
            final var report = await(result, "winning probe");
            await(executor.runRetainedCopy(), "stale worker returned");
            assertThat(readers).containsExactly(winner);
            assertThat(suppliers).as("winning worker requested the token once").containsExactly(winner);
            assertThat(report.isSuccessful()).isTrue();
            assertThat(relay.connectionCount()).isOne();
        } finally {
            resume.countDown();
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    static Stream<Arguments> bufferedChecks() {
        return Arrays.stream(Operation.values()).filter(operation -> operation != Operation.SEND)
                .flatMap(operation -> Stream.of(false, true).map(fail -> Arguments.of(operation, fail)));
    }

    @ParameterizedTest(name = "{0} failed startup={1}")
    @MethodSource("bufferedChecks")
    void onlyAnAcceptedCheckMayRunAfterTheFactoryDeclinesItsFirstWorker(
            final Operation operation, final boolean failAfterOffer) throws Exception {
        final var executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        final var attempts = new AtomicInteger();
        final var effects = new AtomicInteger();
        final var allowPickup = new CountDownLatch(1);
        final var startupFailure = new AssertionError("worker creation after queueing");
        executor.setThreadFactory(worker -> {
            final int attempt = attempts.incrementAndGet();
            if (attempt == 1) {
                return null;
            }
            if (attempt == 2 && failAfterOffer) {
                throw startupFailure;
            }
            return new Thread(() -> {
                await(allowPickup, "allow the queued check to run");
                worker.run();
            }, "check worker");
        });
        try (Mailer mailer = buildMailer(operation, executor, effects::incrementAndGet)) {
            final CompletableFuture<?> result;
            if (failAfterOffer) {
                assertThat(catchThrowable(() -> start(operation, mailer))).isSameAs(startupFailure);
                result = null;
            } else {
                result = start(operation, mailer);
                assertThat(result).isNotDone();
            }
            assertThat(attempts).hasValue(2);
            assertThat(executor.getQueue()).hasSize(1);
            assertThat(effects).hasValue(0);
            if (failAfterOffer) {
                assertThat(executor.prestartCoreThread()).isTrue();
            }
            allowPickup.countDown();
            await(executor.submit(() -> { }), "worker passed the queued check");
            assertThat(effects).hasValue(failAfterOffer ? 0 : 1);
            if (result != null) {
                assertWorkerResult(operation, await(result, "accepted buffered result"));
            }
        } finally {
            allowPickup.countDown();
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    @ParameterizedTest(name = "offer failed after insertion={0}")
    @ValueSource(booleans = {true, false})
    void onlyAnAcceptedProbeMayRequestCredentialsWhenTheBusyWorkerReturns(final boolean failAfterStore) throws Exception {
        final var offerFailure = new AssertionError("offer failed after insertion");
        final var insertions = new AtomicInteger();
        final var queue = new LinkedBlockingQueue<Runnable>() {
            @Override public boolean offer(final Runnable command) {
                final boolean stored = super.offer(command);
                if (stored && insertions.incrementAndGet() == 1 && failAfterStore) {
                    throw offerFailure;
                }
                return stored;
            }
        };
        final var executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, queue);
        final var busy = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var tokenRequests = new AtomicInteger();
        try {
            // The first task goes directly to the core worker. The probe makes the first queue offer.
            final var worker = executor.submit(() -> {
                busy.countDown();
                await(release, "release the busy worker");
                return Thread.currentThread();
            });
            await(busy, "sole worker occupied");
            try (Mailer mailer = buildMailer(Operation.ALL_CONNECTIONS, executor, tokenRequests::incrementAndGet)) {
                final var probe = mailer.async().probe().withAuthentication().allRoutes();
                final CompletableFuture<MailRouteReport<SmtpConnectionReport>> result;
                if (failAfterStore) {
                    assertThat(catchThrowable(probe::connection)).isSameAs(offerFailure);
                    result = null;
                } else {
                    result = probe.connection();
                    assertThat(result).isNotDone();
                }
                assertThat(insertions).hasValue(1);
                assertThat(queue).hasSize(1);
                assertThat(tokenRequests).hasValue(0);
                release.countDown();
                final var afterProbe = await(executor.submit(Thread::currentThread), "worker passed the stored probe");
                assertThat(afterProbe).isSameAs(await(worker, "original worker"));
                assertThat(tokenRequests).hasValue(failAfterStore ? 0 : 1);
                if (result != null) {
                    final var report = await(result, "accepted probe");
                    assertThat(report.isSuccessful()).isFalse();
                    assertWorkerResult(Operation.ALL_CONNECTIONS, report);
                }
            }
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            release.countDown();
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    private Mailer buildMailer(final Operation operation, final ExecutorService executor, final Runnable effect) {
        final var builder = mail.mailerBuilder().withProperty("mail.from", "orders@example.org")
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
        if (operation == Operation.TEST_CONNECTION || operation == Operation.SEND) {
            return builder.withCustomMailer(new CustomMailer() {
                @Override public void testConnection(final OperationalConfig config, final Session session) {
                    effect.run();
                }

                @Override public void sendMessage(final OperationalConfig config, final Session session, final Email email,
                                                  final MimeMessage message) {
                    effect.run();
                }
            }).buildMailer();
        }
        return builder.withSMTPServer("localhost", 1, "operator").withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                .withOAuth2AccessTokenProvider(() -> {
                    effect.run();
                    throw new IllegalStateException("stop before opening a socket");
                }).buildMailer();
    }

    private CompletableFuture<?> submit(final Operation operation, final Mailer mailer, final PickupExecutor executor) {
        if (executor.problem() instanceof Error) {
            assertThat(catchThrowable(() -> start(operation, mailer))).isSameAs(executor.problem());
            return null;
        }
        return start(operation, mailer);
    }

    private CompletableFuture<?> start(final Operation operation, final Mailer mailer) {
        switch (operation) {
            case TEST_CONNECTION: return mailer.async().testConnection();
            case SEND: return mailer.async().sendMail(draft).getCompletion();
            case CONNECTION: return mailer.async().probe().withAuthentication().connection();
            case RECIPIENTS: return mailer.async().probe().withAuthentication().recipients(draft);
            case ALL_CONNECTIONS: return mailer.async().probe().withAuthentication().allRoutes().connection();
            case ALL_RECIPIENTS: return mailer.async().probe().withAuthentication().allRoutes().recipients(draft);
            default: throw new AssertionError(operation);
        }
    }

    private static void assertSchedulingFailure(final CompletableFuture<?> result, final Throwable expected) {
        assertThat(result).isCompletedExceptionally();
        final Throwable failure = catchThrowable(result::join).getCause();
        if (expected instanceof RejectedExecutionException) {
            assertThat(failure).isInstanceOf(MailSendRejectedException.class).hasCause(expected);
            assertThat(((MailSendRejectedException) failure).getReason()).isEqualTo(AsyncQueueRejectionReason.EXECUTOR_REJECTED);
        } else {
            assertThat(failure).isSameAs(expected);
        }
    }

    private static void assertWorkerResult(final Operation operation, final Object result) {
        if (operation == Operation.TEST_CONNECTION) {
            assertThat(result).isNull();
        } else if (operation == Operation.SEND) {
            assertThat(result).isInstanceOf(MailSubmissionReceipt.class);
        } else {
            final Object report;
            if (operation == Operation.ALL_CONNECTIONS || operation == Operation.ALL_RECIPIENTS) {
                final var routes = ((MailRouteReport<?>) result).getRoutes();
                assertThat(routes).hasSize(1);
                report = routes.get(0).getResult().orElseThrow();
            } else {
                report = result;
            }
            final var connection = operation == Operation.RECIPIENTS || operation == Operation.ALL_RECIPIENTS
                    ? ((SmtpRecipientProbeReport) report).getConnectionReport() : (SmtpConnectionReport) report;
            assertThat(connection.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
        }
    }
}
