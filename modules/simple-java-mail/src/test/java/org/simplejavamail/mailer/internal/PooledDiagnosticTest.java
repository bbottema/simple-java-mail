package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.util.ByteArrayDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.batch.BatchTransportExecutor;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Observe both owners of each wait. If the guard regresses, release the blocked claim before asserting. */
@Timeout(30)
class PooledDiagnosticTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final Email INVOICE = MAIL.emailBuilder().startingBlank().from("orders@example.org")
            .to("buyer@example.org").withPlainText("Invoice").buildEmail();

    @Test
    void healthCheckCannotWaitForItsOwnConnection() throws Exception {
        checkWhileBorrowing(false, null);
    }

    @Test
    void recipientProbeCannotWaitForAHealthCheckThatNeedsItsConnection() throws Exception {
        checkWhileBorrowing(true, null);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void connectionSetupCannotWaitForTheHealthCheckBehindIt(final int places) throws Exception {
        PoolSetupDiagnostics.check(places, null);
    }

    @Test
    void tokenLookupCannotStartChecksEvenOnAnotherMailer() throws Exception {
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        try (var relay = new RecordingSmtpServer();
             var target = builder(relay, 2).withAsyncExecutionConfig(AsyncExecutionConfig.builder()
                     .withExecutorService(executor).build()).buildMailer()) {
            final var checked = new AtomicBoolean();
            try (var sender = MAIL.mailerBuilder().withSMTPServer("localhost", relay.port(), "probe-user")
                    .withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                    .withOAuth2AccessTokenProvider(() -> {
                        assertRefusal(catchThrowable(target.sync()::testConnection));
                        assertRefusal(catchThrowable(target.sync().probe()::connection));
                        assertRefusal(catchThrowable(() -> target.sync().probe().allRoutes().recipients(INVOICE)));
                        assertThatThrownBy(target.async().probe().connection()::join).hasCauseInstanceOf(IllegalStateException.class);
                        assertThat(target.previewDeliveryEnvelope(INVOICE).getRecipients()).hasSize(1);
                        checked.set(true);
                        throw new IllegalStateException("stop this fixture before authentication");
                    }).buildMailer()) {
                assertThatThrownBy(() -> sender.sync().sendMail(INVOICE)).isInstanceOf(RuntimeException.class);
            }
            assertThat(checked).isTrue();
            assertThat(relay.connectionCount()).isZero();
            assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
        }
    }

    static void checkWhileBorrowing(final boolean overlap, final ExecutionScenario.Replay replay) throws Exception {
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer();
             var fallback = builder(other, 1).buildMailer();
             var mailer = builder(relay, 1).withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
            final var health = new FutureTask<Void>(() -> {
                mailer.sync().testConnection();
                return null;
            });
            final var competitor = new Thread(health, "competing health check");
            final var answer = new CompletableFuture<Throwable>();
            final var work = new FutureTask<Boolean>(() -> {
                mailer.withOpenConnection(sender -> {
                    if (overlap) {
                        competitor.start();
                        awaitState(() -> waitingForPool(competitor), "health check holds the diagnostic turn");
                    }
                    final Throwable result = overlap
                            ? catchThrowable(() -> mailer.sync().probe().recipients(INVOICE))
                            : catchThrowable(mailer.sync()::testConnection);
                    answer.complete(result);
                    // A caught refusal must leave the pinned sender usable.
                    if (result instanceof IllegalStateException) {
                        sender.sendMail(INVOICE);
                    }
                });
                if (!(answer.join() instanceof IllegalStateException)) {
                    return false;
                }
                if (overlap) {
                    await(health, "health check reuses the returned connection");
                }
                mailer.sync().testConnection();
                assertThat(relay.connectionCount()).isOne();
                return mailer.sync().probe().connection().isSuccessful();
            });
            final Thread borrower = new Thread(work, "pooled callback");
            borrower.start();
            final boolean blocked;
            try {
                awaitState(() -> answer.isDone() || work.isDone() || (overlap
                        ? waitingForCheck(borrower, competitor) : waitingForPool(borrower)), "borrower's decision");
                blocked = !answer.isDone() && !work.isDone();
            } finally {
                // A monitor wait cannot be interrupted. Release its owner, which is waiting on the pool.
                if (!answer.isDone()) {
                    (overlap ? competitor : borrower).interrupt();
                }
            }
            final boolean later = await(work, "pinned callback returned");
            final Throwable failure = await(answer, "nested diagnostic");
            final String decision = observedDecision(blocked, failure);
            if (replay != null) {
                replay.observe("nested", decision);
            }
            assertThat(decision).as("borrower must refuse before either wait").isEqualTo("refused");
            assertRefusal(failure);
            assertThat(relay.messages()).hasSize(1);
            assertThat(other.connectionCount()).isZero();
            if (replay != null) {
                replay.observe("health", overlap && health.isDone() ? "finished" : "absent");
                replay.observe("later", later ? "allowed" : "failed");
            }
            assertThat(later).isTrue();
            assertThat(relay.connectionCount()).isEqualTo(2);
        }
    }

    private static String observedDecision(final boolean blocked, final Throwable failure) {
        if (blocked) {
            return "waiting";
        }
        return failure instanceof IllegalStateException ? "refused" : "other";
    }

    private static boolean waitingForPool(final Thread thread) {
        final StackTraceElement[] frames = thread.getStackTrace();
        return Arrays.stream(frames).anyMatch(frame -> frame.getMethodName().equals("withConnectionCheck"))
                && Arrays.stream(frames).anyMatch(frame -> frame.getMethodName().equals("waitForAvailability")
                        && frame.getClassName().equals("org.bbottema.genericobjectpool.GenericObjectPool"));
    }

    private static boolean waitingForCheck(final Thread borrower, final Thread competitor) {
        final var info = ManagementFactory.getThreadMXBean().getThreadInfo(borrower.getId(), 1);
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockOwnerId() == competitor.getId()
                && info.getStackTrace().length == 1 && info.getStackTrace()[0].getMethodName().equals("withConnectionCheck")
                && waitingForPool(competitor);
    }

    private static MailerRegularBuilder<?> builder(final RecordingSmtpServer relay, final int size) {
        return MAIL.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(size)
                        .withClaimTimeout(Duration.ofSeconds(12)).build());
    }

    private static void assertRefusal(final Throwable failure) {
        assertThat(failure).isInstanceOf(IllegalStateException.class).hasMessageContaining("pooled")
                .hasMessageContaining("before").hasMessageContaining("after");
    }

    @Test
    void spareCapacityDoesNotChangeTheRuleOrLeakItToAnIndependentWorker() throws Exception {
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer();
             var fallback = builder(other, 1).buildMailer();
             var mailer = builder(relay, 2).withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
            mailer.withOpenConnection(sender -> {
                assertRefusal(catchThrowable(mailer.sync()::testConnection));
                assertRefusal(catchThrowable(mailer.sync().probe()::connection));
                assertRefusal(catchThrowable(() -> mailer.sync().probe().allRoutes().recipients(INVOICE)));
                assertRefusal(catchThrowable(() -> fallback.sync().probe().allRoutes().connection()));
                assertThat(mailer.previewDeliveryEnvelope(INVOICE).getRecipients()).hasSize(1);
                assertThat(relay.connectionCount()).isOne();
                assertThat(other.connectionCount()).isZero();
                assertThat(await(mailer.async().probe().connection(), "separate probe worker").isSuccessful()).isTrue();
            });
            assertThat(relay.connectionCount()).isEqualTo(2);
            assertThat(relay.messages()).isEmpty();
        }
    }

    @Test
    void aDedicatedConnectionDoesNotBlockChecks() throws Exception {
        try (var relay = new RecordingSmtpServer(); var mailer = builder(relay, 1).buildMailer()) {
            mailer.withOpenConnection(sender -> {
                mailer.sync().testConnection();
                assertThat(mailer.sync().probe().recipients(INVOICE).isSuccessful()).isTrue();
            });
            assertThat(relay.connectionCount()).isEqualTo(3);
            assertThat(relay.messages()).isEmpty();
        }
    }

    @Test
    void inlineExecutorReportsTheRefusalAndNestedReturnKeepsTheOuterLease() throws Exception {
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer();
             var fallback = builder(other, 1).buildMailer();
             var mailer = builder(relay, 2).withFailoverMailer(fallback, FailoverPolicy.builder().build())
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final var marker = new IllegalArgumentException("leave callback");
            final var thrown = catchThrowable(() -> mailer.withOpenConnection(outer -> {
                mailer.withOpenConnection(inner -> assertRefusal(catchThrowable(fallback.sync()::testConnection)));
                assertThatThrownBy(mailer.async().probe().connection()::join).hasCauseInstanceOf(IllegalStateException.class);
                assertThatThrownBy(mailer.async().probe().allRoutes().recipients(INVOICE)::join)
                        .hasCauseInstanceOf(IllegalStateException.class);
                assertThatThrownBy(mailer.async().testConnection()::join).hasCauseInstanceOf(IllegalStateException.class);
                assertRefusal(catchThrowable(() -> mailer.sync().probe().recipients(INVOICE)));
                throw marker;
            }));
            assertThat(thrown).isSameAs(marker);
            assertThat(other.connectionCount()).isZero();
            assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
        }
    }

    @Test
    void lazyBatchSourceIsGuardedOnlyAfterBorrowing() throws Exception {
        final var inspected = new AtomicBoolean();
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer();
             var fallback = builder(other, 1).buildMailer();
             var mailer = builder(relay, 1).withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
            mailer.sync().sendMailsInSimpleBatch(() -> {
                assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
                return new Iterator<Email>() {
                    @Override
                    public boolean hasNext() {
                        return !inspected.get();
                    }

                    @Override
                    public Email next() {
                        inspected.set(true);
                        assertRefusal(catchThrowable(mailer.sync().probe()::connection));
                        return INVOICE;
                    }
                };
            });
            assertThat(inspected).isTrue();
            assertThat(relay.messages()).hasSize(1);
            mailer.sync().testConnection();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void attachmentReadCannotStartDiagnosticsWhileSubmissionOwnsTheLease(final boolean retry) throws Exception {
        final var attempt = new AtomicReference<Throwable>();
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer();
             var target = builder(other, 1).buildMailer()) {
            final var bill = MAIL.emailBuilder().copying(INVOICE)
                    .withAttachment("bill.txt", new ByteArrayDataSource(new byte[]{1}, "text/plain") {
                        @Override public InputStream getInputStream() throws IOException {
                            attempt.set(catchThrowable(target.sync().probe()::connection));
                            return super.getInputStream();
                        }
                    }).buildEmail();
            final var sending = builder(relay, 1);
            if (retry) {
                sending.withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2)
                        .withRetryDelay(Duration.ofMillis(1)).build());
            }
            try (var sender = sending.buildMailer()) {
                sender.sync().sendMail(bill);
                assertRefusal(attempt.get());
                assertThat(other.connectionCount()).isZero();
                assertThat(relay.messages()).hasSize(1);
                assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
            }
        }
    }

    @Test
    void standaloneLeaseDoesNotPermitAHiddenWaitOnAnotherMailer() throws Exception {
        final var settings = new Properties();
        try (var relay = new RecordingSmtpServer(); var target = builder(relay, 1).buildMailer();
             var batch = BatchTransportExecutor.<String>builder().withCorePoolSize(0).withMaxPoolSize(1).build()) {
            settings.setProperty("mail.transport.protocol", "smtp");
            settings.setProperty("mail.smtp.host", "localhost");
            settings.setProperty("mail.smtp.port", Integer.toString(relay.port()));
            settings.setProperty("mail.smtp.localhost", "probe.example.test");
            batch.registerSession("batch", Session.getInstance(settings));
            batch.execute("batch", (session, transport) -> {
                assertRefusal(catchThrowable(target.sync().probe()::connection));
                return null;
            });
            assertThat(target.sync().probe().connection().isSuccessful()).isTrue();
        }
    }
}
