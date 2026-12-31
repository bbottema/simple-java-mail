package org.simplejavamail.mailer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.EXECUTOR_REJECTED;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.QUEUE_FULL;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.RESERVATION_EXPIRED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.PARTIALLY_ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.UNKNOWN;

@Timeout(20)
class MailSubmissionOutcomeTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void aThreadFactoryThatDeclinesEveryWorkerCannotStrandAnAcceptedSend(final int queueCapacity) throws Exception {
        try (Mailer mailer = offline().withAsyncExecutionConfig(AsyncExecutionConfig.builder()
                .withThreadPoolSize(1).withQueueCapacity(queueCapacity).build()).buildMailer()) {
            final ThreadPoolExecutor executor = (ThreadPoolExecutor) mailer.getOperationalConfig().getExecutorService();
            final var threads = executor.getThreadFactory();
            executor.setThreadFactory(task -> null);
            try {
                final MailSubmission send = mailer.async().sendMail(message());
                final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
                assertThat(outcome.isSuccessful()).isFalse();
                assertThat(outcome.getFailure()).containsSame(failure(send.getCompletion()));
                assertThat(outcome.getStartedAt()).isNull();
                assertThat(executor.getQueue()).isEmpty();
                mailer.closeAsync().get(5, SECONDS);
            } finally {
                executor.setThreadFactory(threads);
                executor.prestartCoreThread();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reservationCanExpireWhileTheCallerCreatesItsObservation(final boolean generatingId) throws Exception {
        final var inside = new CountDownLatch(1);
        final var proceed = new CompletableFuture<Void>();
        final Runnable wait = () -> {
            inside.countDown();
            proceed.join();
        };
        final var builder = offline();
        if (generatingId) {
            builder.withSendIdGenerator(() -> {
                wait.run();
                return UUID.randomUUID();
            });
        } else {
            builder.withSendHandlersFactory(id -> {
                wait.run();
                return MailSendHandlers.builder().build();
            });
        }
        try (Mailer mailer = builder.buildMailer();
             var place = mailer.async().sendReservation().withExpiry(Duration.ofMillis(100)).reserveIfAvailable().orElseThrow()) {
            final var pending = CompletableFuture.supplyAsync(() -> place.sendMail(message()));
            try {
                assertThat(inside.await(5, SECONDS)).isTrue();
                // The next caller taking the same place is our clock barrier.
                try (var next = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(5)).orElseThrow()) {
                    proceed.complete(null);
                    final var outcome = pending.get(5, SECONDS).getOutcome().get(5, SECONDS);
                    assertThat(outcome.getAdmissionRejectionReason()).isEqualTo(RESERVATION_EXPIRED);
                    assertThat(outcome.getStartedAt()).isNull();
                    assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                }
            } finally {
                proceed.complete(null);
            }
        }
    }

    @Test
    void inlineObserverFinishesBeforeEitherViewAndViewsCannotChangeEachOther() throws Exception {
        final CountDownLatch observed = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<MailSendOutcome> original = new AtomicReference<>();
        final MailSendHandlers handlers = MailSendHandlers.builder().withResultObserver(outcome -> {
            original.set(outcome);
            observed.countDown();
            try {
                assertThat(release.await(5, SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }).build();
        try (Mailer mailer = offline().withSendHandlers(handlers).buildMailer()) {
            final MailSubmission send = mailer.async().sendMail(message());
            try {
                assertThat(observed.await(5, SECONDS)).isTrue();
                assertThat(send.getOutcome().cancel(false)).isTrue();
                assertThat(send.getOutcome().complete(null)).isTrue();
                assertThat(send.getCompletion().cancel(true)).isTrue();
                assertThat(send.getOutcome()).isNotDone();
                assertThat(send.getCompletion()).isNotDone();
                final var fromOutcome = send.getOutcome().thenApply(outcome -> send.getCompletion().join());
                final var fromCompletion = send.getCompletion().thenApply(receipt -> send.getOutcome().join());
                final var receiptView = send.getCompletion();
                final var outcomeView = send.getOutcome();
                final var combined = outcomeView.thenCombine(receiptView, (outcome, receipt) ->
                        outcome.getSubmissionReceipt().orElseThrow() == receipt);
                release.countDown();
                assertThat(fromCompletion.get(5, SECONDS)).isSameAs(original.get());
                assertThat(original.get().getSubmissionReceipt()).containsSame(fromOutcome.get(5, SECONDS));
                assertThat(combined.get(5, SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(send.getOutcome().join()).isSameAs(original.get());
            assertThat(original.get().getDiagnostics()).isPresent();
        }
    }

    @Test
    void aGrantReturnsTheSameSnapshotEvenWhenOneObserverCannotRun() throws Exception {
        final LinkedBlockingQueue<Runnable> delayed = new LinkedBlockingQueue<>();
        final AtomicReference<MailSendOutcome> observed = new AtomicReference<>();
        final CompletableFuture<MailSubmission> submitted = new CompletableFuture<>();
        final var reject = MailSendHandlers.builder().withResultObserver(outcome -> {
            throw new AssertionError("Rejected notification must not run inline");
        }, task -> { throw new RejectedExecutionException("Storage queue full"); }).build();
        final var deferred = MailSendHandlers.builder().withResultObserver(observed::set, delayed::add).build();
        try (Mailer mailer = offline().withSendHandlers(reject).withSendHandlersFactory(id -> deferred).buildMailer();
             var registration = mailer.capacity().listener().onAdmissionGranted(grant -> {
                 submitted.complete(grant.sendMail(message()));
                 return PullResult.WAIT_FOR_WORK;
             }).register()) {
            final MailSubmission send = submitted.get(5, SECONDS);
            final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
            assertThat(observed).hasValue(null);
            assertThat(outcome.isSuccessful()).isTrue();
            assertThat(outcome.isLoggingOnly()).isTrue();
            assertThat(outcome.isSuccessfulAndFullyAccepted()).isFalse();
            assertThat(outcome.getSubmissionReceipt()).containsSame(send.getCompletion().join());
            assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(UNKNOWN);
            delayed.remove().run();
            assertThat(observed.get()).isSameAs(outcome);
        }
    }

    @Test
    void storeFailuresRemainSeparateFromAnUnobservedSubmissionAndItsReceipt() throws Exception {
        try (RecordingSmtpServer relay = new RecordingSmtpServer();
             Mailer mailer = smtp(relay).buildMailer();
             var place = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final MailSubmission send = place.sendMail(message());
            final IllegalStateException writeFailed = new IllegalStateException("Recording failed");
            final var stored = send.getOutcome().thenAccept(outcome -> { throw writeFailed; });
            assertThat(failure(stored)).hasCause(writeFailed);
            final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
            final MailSubmissionReceipt receipt = send.getCompletion().get(5, SECONDS);
            assertThat(outcome.getSubmissionReceipt()).containsSame(receipt);
            assertThat(receipt.getStatus()).isEqualTo(ACCEPTED);
            assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue();
            assertThat(outcome.isSuccessful()).isTrue();
            assertThat(outcome.getObservationId()).isNotNull();
            assertThat(outcome.getReadyAt()).isNotNull();
            assertThat(outcome.getStartedAt()).isNotNull();
            assertThat(outcome.getEffectiveMessageId()).isEqualTo(receipt.getEmailId());
            assertThat(outcome.getDiagnostics()).isEmpty();
            assertThat(relay.messages()).hasSize(1);
        }
    }

    @Test
    void partialAcceptanceIsAvailableWithTheOriginalExceptionWithoutAnObserver() throws Exception {
        try (RecordingSmtpServer relay = new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            assertThat(connection.readCommand(peer)).startsWith("MAIL FROM:");
            peer.reply("250 ok");
            connection.expect(peer, "RCPT TO:<reader@example.test>");
            peer.reply("250 ok");
            connection.expect(peer, "RCPT TO:<missing@example.test>");
            peer.reply("550 missing");
            connection.acceptMessages(peer);
        }); Mailer mailer = smtp(relay).buildMailer()) {
            final Email email = mail.emailBuilder().copying(message()).to("missing@example.test")
                    .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(true).build()).buildEmail();
            final MailSubmission send = mailer.async().sendMail(email);
            final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
            final Throwable failure = failure(send.getCompletion());
            assertThat(failure).isInstanceOf(MailSubmissionException.class);
            assertThat(outcome.getFailure()).containsSame(failure);
            assertThat(outcome.getSubmissionReceipt()).containsSame(((MailSubmissionException) failure).getSubmissionReceipt().orElseThrow());
            assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(PARTIALLY_ACCEPTED);
            assertThat(outcome.isSuccessfulAndFullyAccepted()).isFalse();
            assertThat(outcome.getDiagnostics()).isEmpty();
            assertThat(relay.messages()).hasSize(1);
        }
    }

    @Test
    void admissionRejectionAndClosureExposeNoReceipt() throws Exception {
        final Mailer mailer = offline().buildMailer();
        try (mailer; var held = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final MailSubmission send = mailer.async().sendMail(message());
            final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
            assertThat(outcome.getFailure()).containsSame(failure(send.getCompletion()));
            assertThat(((MailSendRejectedException) outcome.getFailure().orElseThrow()).getReason()).isEqualTo(QUEUE_FULL);
            assertThat(outcome.getAdmissionRejectionReason()).isEqualTo(QUEUE_FULL);
            assertThat(outcome.getReadyAt()).isNotNull();
            assertThat(outcome.isSuccessfulAndFullyAccepted()).isFalse();
            assertThat(outcome.getStartedAt()).isNull();
            assertThat(outcome.getSubmissionReceipt()).isEmpty();
        }
        final MailSubmission closed = mailer.async().sendMail(message());
        final MailSendOutcome outcome = closed.getOutcome().get(5, SECONDS);
        assertThat(outcome.getFailure()).containsSame(failure(closed.getCompletion()));
        assertThat(outcome.getAdmissionRejectionReason()).isEqualTo(EXECUTOR_SHUT_DOWN);
        assertThat(outcome.getReadyAt()).isNull();
        assertThat(outcome.getSubmissionReceipt()).isEmpty();
    }

    @Test
    void aBorrowedMailerExecutorReportsItsOwnAdmissionDecision() throws Exception {
        try (Mailer owner = offline().buildMailer();
             var held = owner.async().sendReservation().reserveIfAvailable().orElseThrow();
             Mailer borrower = offline().withAsyncExecutionConfig(AsyncExecutionConfig.builder()
                     .withExecutorService(owner.getOperationalConfig().getExecutorService()).build()).buildMailer()) {
            final var outcome = borrower.async().sendMail(message()).getOutcome().get(5, SECONDS);
            assertThat(outcome.getFailure()).get().isInstanceOfSatisfying(MailSendRejectedException.class,
                    failure -> assertThat(failure.getReason()).isEqualTo(QUEUE_FULL));
            assertThat(outcome.getAdmissionRejectionReason()).isEqualTo(QUEUE_FULL);
            assertThat(owner.getAsyncQueueSnapshot().orElseThrow().getRejectionCounts().get(QUEUE_FULL)).isOne();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedWorkerStartCannotStrandAnAlreadyAcceptedSend(final boolean replacementStarts) throws Exception {
        final var executorSettings = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(3).build();
        final var starting = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var startupFailure = new IllegalStateException("First worker could not start");
        try (Mailer mailer = offline().withAsyncExecutionConfig(executorSettings).buildMailer()) {
            final ThreadPoolExecutor executor = (ThreadPoolExecutor) mailer.getOperationalConfig().getExecutorService();
            final var threads = executor.getThreadFactory();
            final var starts = new AtomicInteger();
            executor.setThreadFactory(task -> {
                if (starts.incrementAndGet() == 1) {
                    starting.countDown();
                    try {
                        assertThat(release.await(5, SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(interrupted);
                    }
                    throw startupFailure;
                }
                if (!replacementStarts) {
                    throw new IllegalStateException("Replacement could not start");
                }
                return threads.newThread(task);
            });
            final var first = CompletableFuture.supplyAsync(() -> mailer.async().sendMail(message()));
            final MailSubmission second;
            final CompletableFuture<?> test;
            final CompletableFuture<?> probe;
            try {
                assertThat(starting.await(5, SECONDS)).isTrue();
                second = mailer.async().sendMail(message());
                test = replacementStarts ? null : mailer.async().testConnection();
                probe = replacementStarts ? null : mailer.async().probe().connection();
                assertThat(executor.getQueue()).hasSize(replacementStarts ? 1 : 3);
            } finally {
                release.countDown();
            }
            try {
                assertThat(failure(first.get(5, SECONDS).getCompletion())).isSameAs(startupFailure);
                final MailSendOutcome outcome = second.getOutcome().get(3, SECONDS);
                assertThat(outcome.isSuccessful()).isEqualTo(replacementStarts);
                assertThat(outcome.getAdmissionRejectionReason()).isNull();
                if (!replacementStarts) {
                    assertThat(outcome.getFailure()).containsSame(failure(second.getCompletion()));
                    assertThat(outcome.getSubmissionReceipt()).isEmpty();
                    assertThat(test).isCompletedExceptionally();
                    assertThat(probe).isCompletedExceptionally();
                    assertThat(executor.getQueue()).isEmpty();
                }
                mailer.closeAsync().get(3, SECONDS);
            } finally {
                second.requestCancellation();
                // A failed assertion must not leave the test waiting for the broken factory at shutdown.
                executor.setThreadFactory(threads);
                if (!executor.getQueue().isEmpty()) {
                    executor.prestartCoreThread();
                }
            }
        }
    }

    @Test
    void rejectionHandlerCannotWaitForItsOwnHandoffToDrain() throws Exception {
        final var executor = new ThreadPoolExecutor(1, 1, 0, SECONDS, new SynchronousQueue<>());
        executor.shutdown();
        try (Mailer mailer = offline().withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final var closeFailure = new AtomicReference<Throwable>();
            executor.setRejectedExecutionHandler((task, pool) -> {
                closeFailure.set(catchThrowable(mailer::close));
                throw new RejectedExecutionException("retired");
            });
            final var send = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                    java.time.Duration.ofSeconds(3), () -> mailer.async().sendMail(message()));
            assertThat(closeFailure.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
            assertThat(send.getOutcome().get(3, SECONDS).getAdmissionRejectionReason()).isEqualTo(EXECUTOR_REJECTED);
        }
    }

    @Test
    void ownedWorkerStartsWithoutInheritingTheSubmittingApplicationsState() throws Exception {
        final var inherited = new AtomicInteger();
        final var context = new InheritableThreadLocal<String>() {
            @Override protected String childValue(final String parent) {
                inherited.incrementAndGet();
                throw new IllegalStateException("Application context cannot be shared");
            }
        };
        try (Mailer mailer = offline().buildMailer()) {
            final Email email = message();
            final MailSubmission submission;
            context.set("application context");
            try {
                submission = mailer.async().sendMail(email);
            } finally {
                context.remove();
            }
            assertThat(inherited).hasValue(0);
            assertThat(submission.getOutcome().get(5, SECONDS).isSuccessful()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void workerCreationCanFailWithAnotherSendsRejectionAfterAdmission(final boolean reserved) throws Exception {
        final var unrelated = new MailSendRejectedException(QUEUE_FULL);
        final var closeFailure = new AtomicReference<Throwable>();
        try (Mailer mailer = offline().buildMailer()) {
            final ThreadPoolExecutor executor = (ThreadPoolExecutor) mailer.getOperationalConfig().getExecutorService();
            executor.setThreadFactory(task -> {
                closeFailure.set(catchThrowable(mailer::close));
                throw unrelated;
            });
            final var submission = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(java.time.Duration.ofSeconds(3), () -> {
                if (!reserved) {
                    return mailer.async().sendMail(message());
                }
                try (var place = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                    return place.sendMail(message());
                }
            });
            assertThat(closeFailure.get()).isInstanceOf(IllegalStateException.class);
            final var outcome = submission.getOutcome().get(5, SECONDS);
            assertThat(outcome.getFailure()).containsSame(unrelated);
            assertThat(outcome.getAdmissionRejectionReason()).isNull();
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getRejectionCounts().values()).containsOnly(0L);
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void aBorrowedExecutorCanRefuseTheInitialHandoff() throws Exception {
        final var executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        try (Mailer mailer = offline().withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final MailSubmission send = mailer.async().sendMail(message());
            final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
            assertThat(outcome.getAdmissionRejectionReason()).isEqualTo(EXECUTOR_REJECTED);
            assertThat(outcome.getFailure()).containsSame(failure(send.getCompletion()));
            assertThat(outcome.getFailure().orElseThrow()).hasCauseInstanceOf(RejectedExecutionException.class);
        }
    }

    @Test
    void aRejectionFromAnotherOperationInsideTheHandlerFactoryIsNotThisSendsAdmissionDecision() throws Exception {
        final var unrelated = new MailSendRejectedException(QUEUE_FULL);
        try (Mailer mailer = offline().withSendHandlersFactory(id -> { throw unrelated; }).buildMailer()) {
            final MailSendOutcome outcome = mailer.async().sendMail(message()).getOutcome().get(5, SECONDS);
            assertThat(outcome.getFailure()).containsSame(unrelated);
            assertThat(outcome.getStartedAt()).isNull();
            assertThat(outcome.getAdmissionRejectionReason()).isNull();
        }
    }

    @Test
    void queuedCancellationReleasesThePlaceAndPreservesTheOriginalFailure() throws Exception {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (RecordingSmtpServer relay = new RecordingSmtpServer((peer, connection) -> {
            blocked.countDown();
            assertThat(release.await(8, SECONDS)).isTrue();
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer);
        }); Mailer mailer = smtp(relay).withAsyncExecutionConfig(AsyncExecutionConfig.builder()
                .withThreadPoolSize(1).withQueueCapacity(1).build()).buildMailer()) {
            final MailSubmission first = mailer.async().sendMail(message());
            try {
                assertThat(blocked.await(5, SECONDS)).isTrue();
                final MailSubmission waiting = mailer.async().sendMail(message());
                waiting.requestCancellation();
                final MailSendOutcome stopped = waiting.getOutcome().get(5, SECONDS);
                assertThat(stopped.getFailure()).containsSame(failure(waiting.getCompletion()));
                assertThat(stopped.getFailure().orElseThrow()).isInstanceOf(MailSendCancelledException.class);
                assertThat(stopped.getAdmissionRejectionReason()).isNull();
                assertThat(stopped.getStartedAt()).isNull();
                assertThat(stopped.getSubmissionReceipt()).isEmpty();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(first.getOutcome().get(5, SECONDS).isSuccessful()).isTrue();
            assertThat(relay.messages()).hasSize(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedIdGeneratorCannotProduceAnOutcomeButAHandlerFactoryFailureCan(final boolean idFails) throws Exception {
        final IllegalStateException problem = new IllegalStateException("setup failed");
        final AtomicReference<MailSendOutcome> observer = new AtomicReference<>();
        final var builder = offline().withSendHandlers(MailSendHandlers.builder().withResultObserver(observer::set).build());
        if (idFails) {
            builder.withSendIdGenerator(() -> { throw problem; });
        } else {
            builder.withSendHandlersFactory(id -> { throw problem; });
        }
        try (Mailer mailer = builder.buildMailer()) {
            final MailSubmission send = mailer.async().sendMail(message());
            assertThat(failure(send.getCompletion())).isSameAs(problem);
            if (idFails) {
                assertThat(failure(send.getOutcome())).isSameAs(problem);
                assertThat(observer.get()).isNull();
            } else {
                final MailSendOutcome outcome = send.getOutcome().get(5, SECONDS);
                assertThat(observer.get()).isSameAs(outcome);
                assertThat(outcome.getFailure()).containsSame(problem);
                assertThat(outcome.getReadyAt()).isNull();
                assertThat(outcome.getSubmissionReceipt()).isEmpty();
            }
        }
    }

    private static Throwable failure(final CompletableFuture<?> stage) throws Exception {
        return stage.handle((value, error) -> error).get(5, SECONDS);
    }

    private MailerRegularBuilder<?> offline() {
        return mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withProperty("mail.host", "localhost")
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build());
    }

    private MailerRegularBuilder<?> smtp(final RecordingSmtpServer relay) {
        return mail.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                .withProperty("mail.host", "localhost")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build());
    }

    private Email message() {
        return mail.emailBuilder().startingBlank().from("sender@example.test").to("reader@example.test")
                .withSubject("Support reply").withPlainText("The reply").buildEmail();
    }
}
