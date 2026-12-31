package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.execution.PickupExecutor;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

@Timeout(25)
class PickupControlContractTest {
    static Stream<PickupExecutor> handoffs() {
        return PickupExecutor.schedules();
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handoffs")
    @SuppressWarnings("unchecked")
    void retryKeepsTheOriginalRefusalUnlessTheNextAttemptWins(final PickupExecutor executor) throws Exception {
        executor.runFirstSubmissionInline();
        final var config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(executor);
        when(config.isExecutorServiceIsUserProvided()).thenReturn(true);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        final var owner = new MailSendOperations(config);
        final var refusal = new IllegalStateException("temporary refusal");
        final var reports = new AtomicInteger();
        final var attempts = new AtomicInteger();
        final MailSendOperation.RetryingWork<String> work = mock(MailSendOperation.RetryingWork.class);
        when(work.lastFailure()).thenReturn(refusal);
        when(work.execute()).thenAnswer(call -> {
            if (attempts.incrementAndGet() == 1) {
                return MailSendOperation.RetryResult.retry(Duration.ZERO);
            }
            executor.effect();
            return MailSendOperation.RetryResult.completed("sent");
        });
        try {
            final var operation = owner.<String>beginAsync(value -> reports.incrementAndGet(), failure -> reports.incrementAndGet());
            final var completion = operation.handle().getCompletion();
            operation.schedule(() -> operation.executeRetrying(work));
            executor.checkAtReturn();
            if (!executor.pickedUp()) {
                final Throwable reported = await(completion.handle((value, error) -> error), "retry refusal");
                assertThat(reported).isSameAs(refusal);
                assertThat(refusal.getSuppressed()).hasSize(1);
                assertThat(refusal.getSuppressed()[0].getSuppressed()).containsExactly(executor.problem());
            } else if (executor.inProgress()) {
                assertThat(completion).isNotDone();
                assertThat(owner.shutdown()).isNotDone();
            }
            executor.drainCopies();
            if (executor.pickedUp()) {
                assertThat(await(completion, "retry result")).isEqualTo("sent");
            }
            await(owner.shutdown(), "retry drained");
            assertThat(executor.isShutdown()).isFalse();
            assertThat(reports).hasValue(1);
            assertThat(attempts).hasValue(executor.pickedUp() ? 2 : 1);
            verify(work).close();
        } finally {
            executor.close();
            await(owner.shutdown(), "retry cleanup");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("handoffs")
    void onlyAClaimedGrantCanHoldTheLastPlace(final PickupExecutor executor) throws Exception {
        final var mailer = (MailerImpl) SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
                .withProperty("mail.from", "orders@example.org")
                .withSMTPServer("localhost", 1)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .buildMailer();
        try (var dispatcher = new CapacityDispatcher(mailer);
             var registration = (CapacityRegistrationImpl) dispatcher.builder().withExecutor(executor)
                     .onAdmissionGranted(grant -> {
                         executor.effect();
                         return PullResult.WAIT_FOR_WORK;
                     }).registerPaused()) {
            // Take the first offer under the same gate as the inspector. Run its dispatch on this
            // thread so a propagated Error can be observed without relying on an uncaught handler.
            final Runnable offer;
            synchronized (dispatcher.decisions) {
                registration.resume();
                offer = registration.nextOffer(dispatcher.admission.openingSequence(), 0, 1);
            }
            assertThat(offer).isNotNull();
            final Throwable failure = catchThrowable(offer::run);
            assertThat(failure).isSameAs(executor.problem() instanceof Error ? executor.problem() : null);
            executor.checkAtReturn();
            assertThat(mailer.capacity().hasAsyncCapacity()).isEqualTo(!executor.inProgress());
            if (executor.inProgress()) {
                assertThat(registration.closeAsync()).isNotDone();
            }
            executor.drainCopies();
            await(registration.closeAsync(), "grant returned");
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            executor.close();
            await(mailer.closeAsync(), "grant owner cleanup");
        }
    }
}
