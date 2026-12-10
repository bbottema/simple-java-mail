package org.simplejavamail.mailer;

import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import java.time.Duration;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.AsyncQueueSnapshot;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.config.ConfigDiagnosticGroup;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.EmailHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static testutil.MailerTestConfig.updateMailer;
import static jakarta.mail.Message.RecipientType.TO;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mockStatic;

@Timeout(20)
class MailSendQueueTest {
    @Test
    void queueDiagnosticsRequireAnExplicitMailerImplementation() throws NoSuchMethodException {
        assertThat(Mailer.class.getMethod("getAsyncQueueSnapshot").isDefault()).isFalse();
    }

    @Test
    void anExecutorBorrowedFromAnotherMailerRemainsCallerOwned() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        try (Mailer owner = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(1).build())).buildMailer()) {
            final ExecutorService executor = owner.getOperationalConfig().getExecutorService();
            try (Mailer borrower = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withExecutorService(executor).build())).buildMailer()) {
                assertThat(borrower.getAsyncQueueSnapshot()).isEmpty();
                assertThat(borrower.getOperationalConfig().isExecutorServiceIsUserProvided()).isTrue();
                assertThat(owner.getAsyncQueueSnapshot()).isPresent();
            }
            assertThat(executor.isShutdown()).isFalse();
        }
    }

    @Test
    void queueBoundWorksWithoutTheBatchModuleAndKeepsTheSingleWorkerDefault() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer;
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, Mockito.CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            mailer = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder()
                    .withProperty("mail.from", "sender@example.org").withCustomMailer(transport)
                    .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(1).build()).buildMailer();
        }
        try {
            final CompletableFuture<MailSubmissionReceipt> first = mailer.async().sendMail(email("first")).getCompletion();
            transport.awaitStarted();
            final CompletableFuture<MailSubmissionReceipt> queued = mailer.async().sendMail(email("queued")).getCompletion();
            assertThat(snapshot(mailer).getWorkerLimit()).isEqualTo(1);
            assertReason(failure(mailer.async().sendMail(email("rejected")).getCompletion()), AsyncQueueRejectionReason.QUEUE_FULL);
            transport.release.countDown();
            CompletableFuture.allOf(first, queued).get(5, TimeUnit.SECONDS);
        } finally {
            transport.release.countDown();
            mailer.close();
        }
    }

    @Test
    void closeFromAnObserverCannotDeadlockItsOwnWorker() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.release.countDown();
        final AtomicReference<Mailer> owner = new AtomicReference<>();
        final AtomicReference<Throwable> closeFailure = new AtomicReference<>();
        final AtomicBoolean shutdownBeforeAsyncClose = new AtomicBoolean(true);
        final AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
        final AtomicBoolean pendingInObserver = new AtomicBoolean();
        final AtomicReference<Throwable> waitFailure = new AtomicReference<>();
        try (Mailer mailer = builder(transport).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
            final Mailer invoking = owner.get();
            closeFailure.set(catchThrowable(invoking::close));
            shutdownBeforeAsyncClose.set(snapshot(invoking).isShutdown());
            final CompletableFuture<Void> cleanup = invoking.closeAsync();
            closing.set(cleanup);
            pendingInObserver.set(!cleanup.isDone());
            waitFailure.set(catchThrowable(invoking::close));
        }).build()).buildMailer()) {
            owner.set(mailer);
            mailer.async().sendMail(email("observed")).getCompletion().get(5, TimeUnit.SECONDS);
            assertThat(closeFailure.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
            assertThat(shutdownBeforeAsyncClose).isFalse();
            assertThat(pendingInObserver).isTrue();
            assertThat(waitFailure.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
            closing.get().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void defaultRemainsUnboundedAndDoesNotLimitTheApplicationToTheWorkerCount() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer = builder(transport).buildMailer();
        try {
            final List<CompletableFuture<MailSubmissionReceipt>> sends = new ArrayList<>();
            sends.add(mailer.async().sendMail(email("first")).getCompletion());
            transport.awaitStarted();
            final EmailPopulatingBuilder queued = emailBuilder();
            for (int index = 0; index < 25; index++) {
                sends.add(mailer.async().sendMail(queued.withSubject("queued-" + index).buildEmail()).getCompletion());
            }
            assertThat(snapshot(mailer).getConfiguration().getCapacity()).isEqualTo(-1);
            assertThat(snapshot(mailer).getQueuedCount()).isEqualTo(25);
            transport.release.countDown();
            CompletableFuture.allOf(sends.toArray(new CompletableFuture<?>[0])).get(5, TimeUnit.SECONDS);
        } finally {
            transport.release.countDown();
            mailer.close();
        }
    }

    @Test
    void rejectionIsObservedOnCallerAndDoesNotOpenBatchOrConnectionTestResources() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final AtomicReference<Thread> observerThread = new AtomicReference<>();
        final Mailer mailer = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(1).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
            outcomes.add(outcome);
            observerThread.set(Thread.currentThread());
        }).build()).buildMailer();
        try {
            mailer.async().sendMail(email("first"));
            transport.awaitStarted();
            mailer.async().sendMail(email("second")).getCompletion();
            final Throwable failure = failure(mailer.async().sendMail(email("rejected")).getCompletion());
            assertReason(failure, AsyncQueueRejectionReason.QUEUE_FULL);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getFailure()).containsSame(failure);
            assertThat(outcomes.get(0).getReadyAt()).isNotNull();
            assertThat(outcomes.get(0).getStartedAt()).isNull();
            assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
            assertThat(observerThread).hasValue(Thread.currentThread());
            final AtomicBoolean iterated = new AtomicBoolean();
            assertReason(failure(mailer.async().sendMailsInSimpleBatch(() -> {
                iterated.set(true);
                throw new AssertionError("Rejected batch must not open its iterator");
            }).getCompletion()), AsyncQueueRejectionReason.QUEUE_FULL);
            assertReason(failure(mailer.async().testConnection()), AsyncQueueRejectionReason.QUEUE_FULL);
            assertThat(iterated).isFalse();
            assertThat(transport.tests).isEqualTo(0);
            final AsyncQueueSnapshot snapshot = snapshot(mailer);
            assertThat(snapshot.getActiveCount()).isEqualTo(1);
            assertThat(snapshot.getQueuedCount()).isEqualTo(1);
            assertThat(snapshot.getRejectionCounts()).containsEntry(AsyncQueueRejectionReason.QUEUE_FULL, 3L);
            assertThatThrownBy(() -> snapshot.getRejectionCounts().clear()).isInstanceOf(UnsupportedOperationException.class);
            transport.release.countDown();
            mailer.close();
            assertThat(transport.subjects).containsExactly("first", "second");
            assertThat(snapshot.getQueuedCount()).as("previous snapshots stay detached").isEqualTo(1);
        } finally {
            transport.release.countDown();
            mailer.close();
        }
    }

    @Test
    void boundedWaitAdmitsAfterCapacityIsFreedWithoutRunningOnTheSubmittingThread() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final ExecutorService caller = Executors.newSingleThreadExecutor();
        final Mailer mailer = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(1).waitForCapacity(Duration.ofMillis(3000)).build()))
                .buildMailer();
        try {
            mailer.async().sendMail(email("first"));
            transport.awaitStarted();
            mailer.async().sendMail(email("second"));
            final CountDownLatch entering = new CountDownLatch(1);
            final AtomicReference<Thread> submittingThread = new AtomicReference<>();
            final Future<CompletableFuture<MailSubmissionReceipt>> third = caller.submit(() -> {
                submittingThread.set(Thread.currentThread());
                entering.countDown();
                return mailer.async().sendMail(email("third")).getCompletion();
            });
            assertThat(entering.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(third.isDone()).isFalse();
            transport.release.countDown();
            third.get(5, TimeUnit.SECONDS).get(5, TimeUnit.SECONDS);
            assertThat(transport.subjects).containsExactly("first", "second", "third");
            assertThat(transport.threads).doesNotContain(submittingThread.get());
        } finally {
            transport.release.countDown();
            caller.shutdownNow();
            mailer.close();
        }
    }

    @Test
    void zeroCapacityRejectsWhileBusyAndBoundedWaitingCanTimeOutOrBeInterrupted() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(0).waitForCapacity(Duration.ofMillis(60)).build()))
                .buildMailer();
        try {
            mailer.async().sendMail(email("first"));
            transport.awaitStarted();
            assertReason(failure(mailer.async().sendMail(email("timed-out")).getCompletion()), AsyncQueueRejectionReason.CAPACITY_WAIT_TIMED_OUT);
            assertThat(snapshot(mailer).getQueuedCount()).isZero();
            Thread.currentThread().interrupt();
            final CompletableFuture<MailSubmissionReceipt> interrupted = mailer.async().sendMail(email("interrupted")).getCompletion();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            Thread.interrupted();
            assertReason(failure(interrupted), AsyncQueueRejectionReason.CAPACITY_WAIT_INTERRUPTED);
        } finally {
            Thread.interrupted();
            transport.release.countDown();
            mailer.close();
        }
    }

    @Test
    void shutdownStopsAdmissionAndDrainsAcceptedWorkBeforeClosingPools() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer = updateMailer(builder(transport), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(1).build())).buildMailer();
        try {
            final CompletableFuture<MailSubmissionReceipt> first = mailer.async().sendMail(email("first")).getCompletion();
            transport.awaitStarted();
            final CompletableFuture<MailSubmissionReceipt> queued = mailer.async().sendMail(email("second")).getCompletion();
            final CompletableFuture<Void> closing = mailer.closeAsync();
            assertThat(closing.isDone()).isFalse();
            final CompletableFuture<Void> sameCleanup = mailer.closeAsync();
            assertThat(sameCleanup).isNotSameAs(closing).isNotDone();

            final CompletableFuture<Void> cancelled = mailer.closeAsync();
            final CompletableFuture<Void> completed = mailer.closeAsync();
            final CompletableFuture<Void> failed = mailer.closeAsync();
            assertThat(cancelled.cancel(true)).isTrue();
            assertThat(completed.complete(null)).isTrue();
            assertThat(failed.completeExceptionally(new IllegalStateException("application changed its own view"))).isTrue();
            assertThat(closing).isNotDone();
            assertThat(sameCleanup).isNotDone();
            assertThat(first).isNotDone();

            assertReason(failure(mailer.async().sendMail(email("after-close")).getCompletion()), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            transport.release.countDown();
            closing.get(5, TimeUnit.SECONDS);
            sameCleanup.get(5, TimeUnit.SECONDS);
            assertThat(first).isCompleted();
            assertThat(queued).isCompleted();
            assertThat(transport.subjects).containsExactly("first", "second");
            mailer.close();
            assertThat(mailer.getOperationalConfig().getExecutorService().isTerminated()).isTrue();
        } finally {
            transport.release.countDown();
            mailer.close();
        }
    }

    @ParameterizedTest
    @CsvSource({
            "DEFAULT_ASYNC_QUEUE_CAPACITY, 7, 7, REJECT, 1000",
            "DEFAULT_ASYNC_QUEUE_OVERFLOW_POLICY, WAIT_FOR_CAPACITY, -1, WAIT_FOR_CAPACITY, 1000",
            "DEFAULT_ASYNC_QUEUE_WAIT_TIMEOUT_MILLIS, 250, -1, REJECT, 250"
    })
    void partialQueuePropertiesKeepTheRemainingBuilderDefaults(final ConfigLoader.Property property, final String value,
                                                               final int capacity, final AsyncQueueOverflowPolicy overflowPolicy,
                                                               final int waitTimeoutMillis) throws Exception {
        final SimpleJavaMailConfig config = ConfigLoader.builder().withMap("application", Map.of(property.key(), value)).load();
        final MailerRegularBuilder<?> configured = SimpleJavaMail.withConfig(config).mailerBuilder();
        assertThat(resolvedQueueConfig(configured)).isEqualTo(new AsyncQueueConfig(capacity, overflowPolicy, Duration.ofMillis(waitTimeoutMillis)));
    }

    @Test
    void configurationIsTypedDetachedOverridableAndCannotSilentlyConfigureACallerExecutor() throws Exception {
        final SimpleJavaMailConfig config = ConfigLoader.builder().withMap("application", Map.of(
                "simplejavamail.defaults.async.queue.capacity", "7",
                "simplejavamail.defaults.async.queue.overflowpolicy", "WAIT_FOR_CAPACITY",
                "simplejavamail.defaults.async.queue.waittimeoutmillis", "200")).load();
        final MailerRegularBuilder<?> configured = SimpleJavaMail.withConfig(config).mailerBuilder().withSMTPServer("localhost", 25);
        assertThat(resolvedQueueConfig(configured)).isEqualTo(new AsyncQueueConfig(7, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofMillis(200)));
        configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().withQueueCapacity(3).build());
        assertThat(resolvedQueueConfig(SimpleJavaMail.withConfig(config).mailerBuilder()).getCapacity()).isEqualTo(7);
        assertThat(resolvedQueueConfig(builder(new BlockingMailer()))).isEqualTo(new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
        assertThat(config.getDiagnostics().getProperties(ConfigDiagnosticGroup.EXECUTION_AND_POOLING)).hasSize(3);
        assertThatThrownBy(() -> configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().withQueueCapacity(-2).build())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().waitForCapacity(Duration.ofMillis(0)).build())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().waitForCapacity(null).build())).isInstanceOf(NullPointerException.class);
        final ExecutorService callerOwned = Executors.newSingleThreadExecutor();
        try {
            assertThatThrownBy(() -> configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().withExecutorService(callerOwned).build()).buildMailer()).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("caller-owned executor");
            try (Mailer mailer = configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().resetQueue().build()).buildMailer()) {
                assertThat(mailer.getOperationalConfig().getExecutorService()).isSameAs(callerOwned);
                assertThat(mailer.getAsyncQueueSnapshot()).isEmpty();
                assertThat(mailer.getOperationalConfig().getAsyncQueueConfig())
                        .isEqualTo(new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
            }
            assertThat(callerOwned.isShutdown()).isFalse();
        } finally {
            callerOwned.shutdownNow();
        }
    }

    @Test
    void operationalConfigReceivesTheResolvedQueueSettingsAndRetainsItsSnapshot() throws Exception {
        assertThat(OperationalConfig.class.getMethod("getAsyncQueueConfig").isDefault()).isFalse();
        final MailerRegularBuilder<?> configured = updateMailer(builder(new BlockingMailer()), fixture -> fixture
                .withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(1).withQueueCapacity(3).waitForCapacity(Duration.ofMillis(250)).build()));
        final AsyncQueueConfig supplied = new AsyncQueueConfig(3, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofMillis(250));
        try (Mailer mailer = configured.buildMailer()) {
            final AsyncQueueConfig captured = mailer.getOperationalConfig().getAsyncQueueConfig();
            assertThat(captured).isEqualTo(supplied);
            configured.withAsyncExecutionConfig(configured.getAsyncExecutionConfig().toBuilder().resetQueue().build());
            assertThat(resolvedQueueConfig(configured)).isEqualTo(new AsyncQueueConfig(-1, AsyncQueueOverflowPolicy.REJECT, Duration.ofMillis(1000)));
            assertThat(mailer.getOperationalConfig().getAsyncQueueConfig()).isSameAs(captured);
            assertThat(supplied).isEqualTo(new AsyncQueueConfig(3, AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY, Duration.ofMillis(250)));
        }
    }

    private static AsyncQueueConfig resolvedQueueConfig(final MailerRegularBuilder<?> builder) throws Exception {
        try (Mailer mailer = builder.withSMTPServerHost("localhost").buildMailer()) {
            return mailer.getOperationalConfig().getAsyncQueueConfig();
        }
    }

    private static MailerRegularBuilder<?> builder(final CustomMailer transport) {
        // Keep Message-ID hostname lookup outside queue admission and completion timing.
        return SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder()
                .withProperty("mail.from", "sender@example.org").withCustomMailer(transport).withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).build());
    }

    private static Email email(final String subject) {
        return emailBuilder().withSubject(subject).buildEmail();
    }

    private static EmailPopulatingBuilder emailBuilder() {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank()
                .from("sender@example.org").withRecipients(EmailHelper.parsedRecipients(null, false, TO, "receiver@example.org"))
                .withPlainText("Queue test");
    }

    private static AsyncQueueSnapshot snapshot(final Mailer mailer) {
        return mailer.getAsyncQueueSnapshot().orElseThrow();
    }

    private static Throwable failure(final CompletableFuture<?> future) throws Exception {
        try {
            future.get(5, TimeUnit.SECONDS);
            throw new AssertionError("Expected failure");
        } catch (ExecutionException failure) {
            return failure.getCause();
        }
    }

    private static void assertReason(final Throwable failure, final AsyncQueueRejectionReason reason) {
        assertThat(failure).isInstanceOf(org.simplejavamail.MailException.class);
        final org.simplejavamail.MailException common = (org.simplejavamail.MailException) failure;
        assertThat(common.getKind()).isEqualTo(org.simplejavamail.api.mailer.MailFailureKind.CAPACITY);
        assertThat(common.getSubmissionReceipt()).isEmpty();
        assertThat(failure).isInstanceOf(MailSendRejectedException.class);
        assertThat(((MailSendRejectedException) failure).getReason()).isEqualTo(reason);
    }

    private static final class BlockingMailer implements CustomMailer {
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final List<String> subjects = new CopyOnWriteArrayList<>();
        private final List<Thread> threads = new CopyOnWriteArrayList<>();
        private int tests;

        @Override
        public void sendMessage(final OperationalConfig config, final Session session, final Email email, final MimeMessage message) {
            subjects.add(email.getSubject());
            threads.add(Thread.currentThread());
            started.countDown();
            try {
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }

        @Override
        public void testConnection(final OperationalConfig config, final Session session) {
            tests++;
        }

        void awaitStarted() throws InterruptedException {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
