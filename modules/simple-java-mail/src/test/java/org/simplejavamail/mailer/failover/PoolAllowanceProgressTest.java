package org.simplejavamail.mailer.failover;

import com.sanctionco.jmail.EmailValidator;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.*;

/** A borrower must be able to finish even if another sender got to the same account limit first. */
@Timeout(35)
class PoolAllowanceProgressTest {
    private static ConnectionPoolConfig singlePlace() {
        return ConnectionPoolConfig.builder().withMaxSize(1).withCoreSize(0).withClusterKey(UUID.randomUUID())
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).withClaimTimeout(Duration.ofSeconds(4)).build();
    }

    private static SendingLimitsConfig account() {
        return SendingLimitsConfig.builder().withRateLimitGroup(UUID.randomUUID().toString())
                .withMessageRateLimit(100, Duration.ofMinutes(1)).build();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainedSenderCanFinishAfterAnotherSendSelectedItsConnection(final boolean batch) throws Exception {
        final var selected = new CountDownLatch(1);
        final var proceed = new CountDownLatch(1);
        final var waiting = new CountDownLatch(1);
        final var validation = pauseFirstValidation(selected, proceed);
        try (var primary = new RecordingSmtpServer();
             var other = new RecordingSmtpServer();
             var fallback = builder(other.port()).buildMailer();
             var sender = builder(primary.port()).withConnectionPoolConfig(singlePlace()).withSendingLimitsConfig(account())
                     .withFailoverMailer(fallback, policy()).withValidationConfig(validation)
                     .withSendHandlers(waitForBorrower(waiting, 0)).buildMailer()) {
            final var pending = sender.async().sendMail(email());
            try {
                await(selected);
                if (batch) {
                    sender.sync().sendMailsInSimpleBatch(() -> new Iterator<Email>() {
                        private final Iterator<Email> source = List.of(email()).iterator();

                        @Override public boolean hasNext() { return source.hasNext(); }

                        @Override public Email next() {
                            // Only next() is guaranteed to run after the batch takes the connection.
                            proceed.countDown();
                            awaitUnchecked(waiting);
                            return source.next();
                        }
                    });
                } else {
                    sender.withOpenConnection(scope -> {
                        proceed.countDown();
                        await(waiting);
                        scope.sendMail(email());
                    });
                }
                assertThat(pending.getCompletion().get(6, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                assertThat(primary.messages()).hasSize(2);
                assertThat(primary.connectionCount()).isOne();
                assertThat(other.messages()).isEmpty();
            } finally {
                proceed.countDown();
                pending.requestCancellation();
            }
        }
    }

    private static ValidationConfig pauseFirstValidation(final CountDownLatch selected, final CountDownLatch proceed) {
        final var validator = mock(EmailValidator.class);
        final var first = new AtomicBoolean(true);
        when(validator.isValid(anyString())).thenAnswer(call -> {
            if (first.getAndSet(false)) {
                selected.countDown();
                await(proceed);
            }
            return true;
        });
        return ValidationConfig.builder().withEmailValidator(validator).build();
    }

    private enum RetryExit { SUCCESS, CANCEL, POOL_TIMEOUT }

    @ParameterizedTest
    @EnumSource(RetryExit.class)
    void aWaitingRetryLetsTheSharedAccountProceed(final RetryExit exit) throws Exception {
        final boolean succeeds = exit == RetryExit.SUCCESS;
        final var seen = new AtomicReference<MailSendOutcome>();
        final var factory = factory();
        final var limits = account();
        final var calls = new AtomicInteger();
        final var retry = new PausedRetry();
        final var waiting = new CountDownLatch(1);
        try (var primary = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> calls.incrementAndGet() == 1 ? "451 try again" : "250 accepted");
             });
             var other = new RecordingSmtpServer();
             var sibling = builder(factory, other.port()).withSendingLimitsConfig(limits).buildMailer();
             var sender = builder(factory, primary.port()).withConnectionPoolConfig(singlePlace())
                     .withFailoverMailer(sibling, policy()).withSendingLimitsConfig(limits)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(retry).build())
                     .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(1)).build())
                     .withSendHandlers(MailSendHandlers.builder()
                             .withResultObserver(seen::set)
                             .withProgressObserver(progress -> {
                                 if (progress.getSubmissionAttempt() == 1 && progress.getStage() == MailSendProgressStage.ACQUIRING_CONNECTION) {
                                     waiting.countDown();
                                 }
                             }).build()).buildMailer()) {
            final var pending = sender.async().sendMail(email());
            try {
                await(retry.ready);
                sender.withOpenConnection(scope -> {
                    retry.proceed.countDown();
                    await(waiting);
                    assertThat(sibling.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
                    assertThat(pending.getCompletion()).isNotDone();
                    if (!succeeds) {
                        // Keep the place until the retry has stopped. No fallback or extra submission can consume it.
                        if (exit == RetryExit.CANCEL) {
                            pending.requestCancellation();
                        }
                        assertStoppedWithRefusal(pending, exit, seen);
                        assertThat(calls).hasValue(1);
                        assertThat(other.messages()).hasSize(1);
                    }
                    scope.sendMail(email());
                    if (succeeds) {
                        // Close only after the scoped email is admitted. The callback still
                        // holds the connection that the previously admitted retry needs.
                        assertThat(sender.closeAsync()).isNotDone();
                    }
                });
                if (succeeds) {
                    assertThat(pending.getCompletion().get(6, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                }
                assertThat(calls.get()).isEqualTo(succeeds ? 3 : 2);
                if (succeeds) {
                    // The retained sender's message is between the refused and retried uploads.
                    assertThat(primary.messages().get(2)).isEqualTo(primary.messages().get(0));
                    sender.closeAsync().get(6, SECONDS);
                } else {
                    assertThat(sender.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
                    assertThat(calls).hasValue(3);
                }
                // The sibling shares only the account. Its second grant must survive the other Mailer's shutdown.
                assertThat(sibling.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
                assertThat(other.messages()).hasSize(2);
            } finally {
                retry.proceed.countDown();
                pending.requestCancellation();
            }
        } finally {
            retry.shutdownNow();
        }
    }

    private static void assertStoppedWithRefusal(final MailSubmission pending, final RetryExit exit,
                                                  final AtomicReference<MailSendOutcome> seen) throws Exception {
        final Throwable completion = catchThrowable(() -> pending.getCompletion().get(10, SECONDS));
        assertThat(completion).isInstanceOf(ExecutionException.class).hasCauseInstanceOf(MailException.class);
        final var failure = (MailException) completion.getCause();
        if (exit == RetryExit.CANCEL) {
            assertThat(failure).isInstanceOf(MailSendCancelledException.class);
        } else {
            assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY);
        }
        final var outcome = pending.getOutcome().get(6, SECONDS);
        assertThat(seen.get()).isSameAs(outcome);
        assertThat(outcome.getFailure()).containsSame(failure);
        final var receipt = failure.getSubmissionReceipt().orElseThrow();
        assertThat(outcome.getSubmissionReceipt()).containsSame(receipt);
        assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
        assertThat(outcome.getDiagnostics().orElseThrow().getConnectionAcquisition().isFailureObservedHere()).isTrue();
    }

    private static MailSendHandlers waitForBorrower(final CountDownLatch waiting, final int attempts) {
        return MailSendHandlers.builder().withProgressObserver(progress -> {
            if (progress.getSubmissionAttempt() == attempts && progress.getStage() == MailSendProgressStage.ACQUIRING_CONNECTION) {
                waiting.countDown();
            }
        }).build();
    }

    private static final class PausedRetry extends ThreadPoolExecutor {
        private final CountDownLatch ready = new CountDownLatch(1);
        private final CountDownLatch proceed = new CountDownLatch(1);
        private int runs;

        private PausedRetry() {
            super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        protected void beforeExecute(final Thread worker, final Runnable job) {
            if (++runs == 2) {
                ready.countDown();
                awaitUnchecked(proceed);
            }
        }
    }

    private static void awaitUnchecked(final CountDownLatch latch) {
        try {
            await(latch);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
