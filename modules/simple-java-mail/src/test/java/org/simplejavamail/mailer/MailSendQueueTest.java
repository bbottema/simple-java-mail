package org.simplejavamail.mailer;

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
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.AsyncQueueSnapshot;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.config.ConfigDiagnosticGroup;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.EmailHelper;

import java.time.Duration;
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
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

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
            final var timedOut = mailer.async().sendMail(email("timed-out"));
            assertReason(failure(timedOut.getCompletion()), AsyncQueueRejectionReason.CAPACITY_WAIT_TIMED_OUT);
            assertThat(timedOut.getOutcome().join().getAdmissionRejectionReason()).isEqualTo(AsyncQueueRejectionReason.CAPACITY_WAIT_TIMED_OUT);
            assertThat(snapshot(mailer).getQueuedCount()).isZero();
            Thread.currentThread().interrupt();
            final var interrupted = mailer.async().sendMail(email("interrupted"));
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            Thread.interrupted();
            assertReason(failure(interrupted.getCompletion()), AsyncQueueRejectionReason.CAPACITY_WAIT_INTERRUPTED);
            assertThat(interrupted.getOutcome().join().getAdmissionRejectionReason()).isEqualTo(AsyncQueueRejectionReason.CAPACITY_WAIT_INTERRUPTED);
        } finally {
            Thread.interrupted();
            transport.release.countDown();
            mailer.close();
        }
    }

    @Test
    void listenerSettingsAndDirectReservationExpiryCanBeResetIndependently() throws Exception {
        try (Mailer mailer = finite(new BlockingMailer(), 0)) {
            final var listener = mailer.capacity().listener();
            final var reservation = mailer.async().sendReservation();
            assertThat(listener.getParallelism()).isEqualTo(MailerGenericBuilder.DEFAULT_CAPACITY_LISTENER_PARALLELISM);
            assertThat(listener.getGrantExpiry()).isNull();
            assertThat(reservation.getExpiry()).isNull();

            listener.withParallelism(3).withGrantExpiry(Duration.ofSeconds(30));
            reservation.withExpiry(Duration.ofSeconds(5));
            assertThatThrownBy(() -> listener.withParallelism(0)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> listener.withGrantExpiry(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reservation.withExpiry(Duration.ofSeconds(Long.MAX_VALUE)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(listener.getParallelism()).isEqualTo(3);
            assertThat(listener.getGrantExpiry()).isEqualTo(Duration.ofSeconds(30));
            assertThat(reservation.getExpiry()).isEqualTo(Duration.ofSeconds(5));

            assertThat(listener.resetParallelism().getParallelism()).isEqualTo(MailerGenericBuilder.DEFAULT_CAPACITY_LISTENER_PARALLELISM);
            assertThat(listener.getGrantExpiry()).isEqualTo(Duration.ofSeconds(30));
            assertThat(listener.resetGrantExpiry().getGrantExpiry()).isNull();
            assertThat(reservation.resetExpiry().getExpiry()).isNull();
            assertThat(snapshot(mailer).getReservedCount()).isZero();
        }
    }

    @Test
    void poolAndOrdinaryGrantsCanBeReplacedAndClearedIndependently() throws Exception {
        try (Mailer mailer = finite(new BlockingMailer(), 0)) {
            final Function<AdmissionGrant, PullResult> early = grant -> PullResult.CONTINUE;
            final Function<AdmissionGrant, PullResult> late = grant -> PullResult.WAIT_FOR_WORK;
            final var listener = mailer.capacity().listener().onAdmissionGranted(early);
            assertThat(listener.getOnAdmissionGrantedWhenPoolHasRoom()).isNull();
            listener.onAdmissionGrantedWhenPoolHasRoom(early).onAdmissionGrantedWhenPoolHasRoom(late);
            assertThatThrownBy(() -> listener.onAdmissionGrantedWhenPoolHasRoom(null)).isInstanceOf(NullPointerException.class);
            assertThat(listener.getOnAdmissionGrantedWhenPoolHasRoom()).isSameAs(late);
            assertThat(listener.getOnAdmissionGranted()).isSameAs(early);
            assertThat(listener.clearAdmissionGranted().getOnAdmissionGrantedWhenPoolHasRoom()).isSameAs(late);
            assertThatThrownBy(listener::register).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Pool");
            assertThat(listener.onAdmissionGranted(early).clearAdmissionGrantedWhenPoolHasRoom().getOnAdmissionGranted()).isSameAs(early);
            assertThat(listener.getOnAdmissionGrantedWhenPoolHasRoom()).isNull();
            try (var paused = listener.registerPaused()) {
                assertThat(snapshot(mailer).getReservedCount()).isZero();
            }
        }
    }

    @Test
    void queuedGrantDoesNotReserveUntilTheCallbackThreadStartsAndCloseFencesIt() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = finite(new BlockingMailer(), 0);
             var registration = mailer.capacity().listener().withExecutor(tasks::add).onAdmissionGranted(grant -> {
                 calls.incrementAndGet();
                 return PullResult.CONTINUE;
             }).register()) {
            final Runnable pending = nextCallback(tasks);
            try (var occupied = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                final AtomicReference<Thread> runner = new AtomicReference<>();
                final var callback = CompletableFuture.runAsync(() -> {
                    runner.set(Thread.currentThread());
                    pending.run();
                });
                awaitAdmissionWait(runner);
                registration.close();
                callback.get(3, TimeUnit.SECONDS);
                assertThat(calls).hasValue(0);
                assertThat(snapshot(mailer).getReservedCount()).isOne();
            }
        }
    }

    @Test
    void reservationsAndSendsShareArrivalOrderAndDoNotBarge() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final ExecutorService callers = Executors.newFixedThreadPool(2);
        try (Mailer mailer = waitingMailer(transport, Duration.ofSeconds(5));
             var occupied = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final AtomicReference<Thread> waiting = new AtomicReference<>();
            final var waitingReservation = callers.submit(() -> {
                waiting.set(Thread.currentThread());
                return mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(5)).orElseThrow();
            });
            awaitAdmissionWait(waiting);
            waiting.set(null);
            final var waitingSend = callers.submit(() -> {
                waiting.set(Thread.currentThread());
                return mailer.async().sendMail(email("ordinary")).getCompletion();
            });
            awaitAdmissionWait(waiting);
            occupied.close();
            assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
            try (var place = waitingReservation.get(2, TimeUnit.SECONDS)) {
                assertThat(waitingSend.isDone()).isFalse();
                assertThat(snapshot(mailer).getReservedCount()).isOne();
            }
            transport.awaitStarted();
            transport.release.countDown();
            waitingSend.get(3, TimeUnit.SECONDS).get(3, TimeUnit.SECONDS);
        } finally {
            transport.release.countDown();
            callers.shutdownNow();
        }
    }

    @Test
    void rejectedCallbackAndThrowingHandlerRecoverOnlyOnWake() throws Exception {
        final CountDownLatch rejected = new CountDownLatch(1);
        final CountDownLatch failed = new CountDownLatch(1);
        final CountDownLatch recovered = new CountDownLatch(1);
        final AtomicInteger tasks = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = finite(new BlockingMailer(), 0);
             var registration = mailer.capacity().listener().withExecutor(action -> {
                 if (tasks.incrementAndGet() == 1) {
                     rejected.countDown();
                     throw new RejectedExecutionException();
                 }
                 action.run();
             }).onAdmissionGranted(grant -> {
                 if (calls.incrementAndGet() == 1) {
                     failed.countDown();
                     throw new IllegalStateException("signer unavailable");
                 }
                 recovered.countDown();
                 return PullResult.WAIT_FOR_WORK;
             }).register()) {
            assertThat(rejected.await(3, TimeUnit.SECONDS)).isTrue();
            registration.wakeUp();
            assertThat(failed.await(3, TimeUnit.SECONDS)).isTrue();
            try (var returned = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
                assertThat(calls).hasValue(1);
                registration.pause();
                registration.wakeUp();
            }
            assertThat(calls).hasValue(1);
            registration.resume();
            assertThat(recovered.await(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void emptyResultFromParallelPullStopsEarlierContinuations() throws Exception {
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        try (Mailer mailer = finite(new BlockingMailer(), 2);
             var registration = mailer.capacity().listener().withParallelism(2).withExecutor(callbacks::add)
                     .onAdmissionGranted(grant -> {
                         if (calls.incrementAndGet() == 1) {
                             first.countDown();
                             awaitHandler(finish);
                             return PullResult.CONTINUE;
                         }
                         return PullResult.WAIT_FOR_WORK;
                     }).register()) {
            final var running = CompletableFuture.runAsync(nextCallback(callbacks));
            assertThat(first.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(snapshot(mailer).getReservedCount()).isOne();
            nextCallback(callbacks).run();
            assertThat(snapshot(mailer).getReservedCount()).isOne();
            finish.countDown();
            running.get(3, TimeUnit.SECONDS);
            assertThat(snapshot(mailer).getReservedCount()).isZero();
            assertThat(callbacks).isEmpty();
            registration.wakeUp();
            nextCallback(callbacks).run();
            assertThat(calls).hasValue(3);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void closingWithoutAPlaceWakesReservationWaitersAndDoesNotInterruptHandlers() throws Exception {
        final Mailer mailer = finite(new BlockingMailer(), 0);
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        try (mailer; var registration = mailer.capacity().listener().onAdmissionGranted(grant -> {
            started.countDown();
            awaitHandler(release);
            finished.countDown();
            return PullResult.CONTINUE;
        }).register()) {
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            final AtomicReference<Thread> runner = new AtomicReference<>();
            final var waiting = CompletableFuture.supplyAsync(() -> {
                runner.set(Thread.currentThread());
                return catchThrowable(() -> mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(30)));
            });
            awaitAdmissionWait(runner);
            mailer.closeAsync().get(3, TimeUnit.SECONDS);
            assertReason(waiting.get(3, TimeUnit.SECONDS), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            assertThat(snapshot(mailer).getReservedCount()).isZero();
            release.countDown();
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void aGrantSurvivesExpiryOfTheLastIdleWorker() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.release.countDown();
        final AsyncExecutionConfig singleWorker = AsyncExecutionConfig.builder()
                .withThreadPoolSize(1)
                .withQueueCapacity(0)
                .withKeepAliveTime(Duration.ofMillis(1))
                .build();
        try (Mailer mailer = builder(transport).withAsyncExecutionConfig(singleWorker).buildMailer()) {
            mailer.async().sendMail(email("warm")).getCompletion().get(3, TimeUnit.SECONDS);
            try (var reserved = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
                awaitWorkerExpiry(mailer);
                reserved.sendMail(email("after expiry")).getCompletion().get(3, TimeUnit.SECONDS);
                assertThat(transport.subjects).containsExactly("warm", "after expiry");
            }
        }
    }

    @Test
    void closingRepeatedRegistrationsFencesLateTasksAndLeavesCapacityAvailable() throws Exception {
        final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = finite(new BlockingMailer(), 0)) {
            final var builder = mailer.capacity().listener().withExecutor(callbacks::add).onAdmissionGranted(grant -> {
                calls.incrementAndGet();
                return PullResult.CONTINUE;
            });
            for (int turn = 0; turn < 30; turn++) {
                final var registration = builder.register();
                final Runnable stale = nextCallback(callbacks);
                registration.close();
                stale.run();
            }
            assertThat(calls).hasValue(0);
            assertThat(snapshot(mailer).getReservedCount()).isZero();
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void independentListenersCanOverlapAndCloseFromTheirOwnHandler() throws Exception {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicReference<CapacityRegistration> self = new AtomicReference<>();
        try (Mailer mailer = finite(new BlockingMailer(), 0);
             var first = mailer.capacity().listener().onAsyncCapacity(() -> {
                 blocked.countDown();
                 awaitHandler(resume);
             }).register()) {
            assertThat(blocked.await(3, TimeUnit.SECONDS)).isTrue();
            final CountDownLatch registered = new CountDownLatch(1);
            self.set(mailer.capacity().listener().withExecutor(Runnable::run).onAsyncCapacity(() -> {
                awaitHandler(registered);
                self.get().close();
                closed.countDown();
            }).register());
            registered.countDown();
            assertThat(closed.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            resume.countDown();
        }
    }

    @Test
    void aBlockedCancellationReportBoundsAllThreeWaysToAdmitMoreWork() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final CountDownLatch reporting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch pulled = new CountDownLatch(1);
        final AtomicInteger cancellations = new AtomicInteger();
        final var handlers = MailSendHandlers.builder().withResultObserver(outcome -> {
            if (outcome.getFailure().orElse(null) instanceof org.simplejavamail.api.mailer.MailSendCancelledException
                    && cancellations.incrementAndGet() == 1) {
                reporting.countDown();
                awaitHandler(release);
            }
        }).build();
        final var config = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(1).build();
        try (Mailer mailer = builder(transport).withAsyncExecutionConfig(config).withSendHandlers(handlers).buildMailer()) {
            try {
                mailer.async().sendMail(email("active"));
                transport.awaitStarted();
                mailer.async().sendMail(email("reporting")).requestCancellation();
                assertThat(reporting.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
                assertThat(snapshot(mailer).getPendingCompletionCount()).isZero();
                final var pending = mailer.async().sendMail(email("pending"));
                pending.requestCancellation();
                assertThat(snapshot(mailer).getPendingCompletionCount()).isOne();
                assertThat(snapshot(mailer).getQueuedCount()).isZero();
                assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
                assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
                assertReason(failure(mailer.async().sendMail(email("overflow")).getCompletion()), AsyncQueueRejectionReason.QUEUE_FULL);
                try (var listener = mailer.capacity().listener().onAdmissionGranted(grant -> {
                    pulled.countDown();
                    return PullResult.WAIT_FOR_WORK;
                }).register()) {
                    assertThat(pulled.getCount()).isOne();
                    release.countDown();
                    assertThat(pulled.await(3, TimeUnit.SECONDS)).isTrue();
                    assertThat(pending.getOutcome().get(3, TimeUnit.SECONDS).isSuccessful()).isFalse();
                    assertThat(cancellations).hasValue(2);
                    assertThat(snapshot(mailer).getPendingCompletionCount()).isZero();
                }
            } finally {
                release.countDown();
                transport.release.countDown();
            }
        }
        assertThat(transport.subjects).containsExactly("active");
    }

    @Test
    void zeroBufferGrantProtectsOnePlaceAndDoesNotRunAMessage() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.release.countDown();
        try (Mailer mailer = finite(transport, 0);
             var reserved = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
            assertThat(snapshot(mailer).getReservedCount()).isOne();
            assertThat(snapshot(mailer).getQueuedCount()).isZero();
            assertThat(snapshot(mailer).getActiveCount()).isZero();
            assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
            assertReason(failure(mailer.async().sendMail(email("ordinary")).getCompletion()), AsyncQueueRejectionReason.QUEUE_FULL);
            assertThatThrownBy(() -> mailer.async().sendMail(null)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> reserved.sendMail(null)).isInstanceOf(IllegalArgumentException.class);
            assertThat(snapshot(mailer).getReservedCount()).isOne();
            reserved.sendMail(email("reserved")).getCompletion().get(5, TimeUnit.SECONDS);
            assertThatThrownBy(() -> reserved.sendMail(email("again"))).isInstanceOf(IllegalStateException.class);
            assertThat(snapshot(mailer).getReservedCount()).isZero();
            assertThat(transport.subjects).containsExactly("reserved");
        }
    }

    @Test
    void closingAReservationCannotTakeThePlaceFromASendThatAlreadyClaimedIt() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.release.countDown();
        final var settingUp = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var config = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build();
        try (Mailer mailer = builder(transport).withAsyncExecutionConfig(config)
                .withSendHandlersFactory(id -> {
                    settingUp.countDown();
                    awaitHandler(resume);
                    return MailSendHandlers.builder().build();
                }).buildMailer();
             var reservation = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final var sending = CompletableFuture.supplyAsync(() -> reservation.sendMail(email("reserved")));
            try {
                assertThat(settingUp.await(5, TimeUnit.SECONDS)).isTrue();
                // The caller has claimed the reservation, but has yet to submit it to a worker.
                reservation.close();
                assertThat(snapshot(mailer).getReservedCount()).as("place still belongs to the send").isOne();
                final var competitor = mailer.async().sendReservation().reserveIfAvailable();
                try {
                    assertThat(competitor).isEmpty();
                } finally {
                    competitor.ifPresent(place -> place.close());
                }
                assertThatThrownBy(() -> reservation.sendMail(email("repeat"))).isInstanceOf(IllegalStateException.class);
            } finally {
                resume.countDown();
            }
            assertThat(sending.get(5, TimeUnit.SECONDS).getOutcome().get(5, TimeUnit.SECONDS).isSuccessful()).isTrue();
            try (var next = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(5)).orElseThrow()) {
                reservation.close();
                assertThat(snapshot(mailer).getReservedCount()).isOne();
                assertThat(transport.subjects).containsExactly("reserved");
            }
        }
    }

    @Test
    void closingTheMailerRefusesEntryBeforeInspectingAnAlreadyExpiredPlace() throws Exception {
        final var transport = new BlockingMailer();
        try (var mailer = finite(transport, 0);
             var expired = mailer.async().sendReservation().withExpiry(Duration.ofMillis(30)).reserveIfAvailable().orElseThrow();
             var successor = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
            // With a zero queue the successor proves that expiry has already returned the only place.
            mailer.closeAsync().get(3, TimeUnit.SECONDS);
            final var send = expired.sendMail(email("late"));
            assertReason(failure(send.getCompletion()), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            assertThat(send.getOutcome().join().getAdmissionRejectionReason()).isEqualTo(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            assertThat(transport.subjects).isEmpty();
        }
    }

    @Test
    void expiryReleasesAPlaceAndShutdownRevokesItsSuccessor() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer = finite(transport, 0);
        try (mailer;
             var expired = mailer.async().sendReservation().withExpiry(Duration.ofMillis(30)).reserveIfAvailable().orElseThrow();
             var successor = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
            final var late = expired.sendMail(email("late"));
            assertReason(failure(late.getCompletion()), AsyncQueueRejectionReason.RESERVATION_EXPIRED);
            assertThat(late.getOutcome().join().getAdmissionRejectionReason()).isEqualTo(AsyncQueueRejectionReason.RESERVATION_EXPIRED);
            assertThat(snapshot(mailer).getReservedCount()).isOne();
            mailer.closeAsync().get(3, TimeUnit.SECONDS);
            assertReason(failure(successor.sendMail(email("closed")).getCompletion()), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            assertThat(transport.subjects).isEmpty();
        }
    }

    @Test
    void singleJobDemandSurvivesAWakeDuringAnEmptyRead() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final CountDownLatch next = new CountDownLatch(1);
        final AtomicReference<AdmissionGrant> escaped = new AtomicReference<>();
        try (Mailer mailer = finite(new BlockingMailer(), 0);
             var registration = mailer.capacity().listener().onAdmissionGranted(grant -> {
                 if (escaped.compareAndSet(null, grant)) {
                     started.countDown();
                     awaitHandler(finish);
                 } else {
                     next.countDown();
                 }
                 return PullResult.WAIT_FOR_WORK;
             }).register()) {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> escaped.get().sendMail(email("wrong thread"))).isInstanceOf(IllegalStateException.class);
            registration.wakeUp();
            finish.countDown();
            assertThat(next.await(5, TimeUnit.SECONDS)).isTrue();
            try (var free = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(2)).orElseThrow()) {
                assertThatThrownBy(() -> escaped.get().sendMail(email("too late"))).isInstanceOf(IllegalStateException.class);
            }
        } finally {
            finish.countDown();
        }
    }

    @Test
    void registrationCloseAllowsAnActiveGrantToFinish() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.release.countDown();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch submit = new CountDownLatch(1);
        final CompletableFuture<MailSubmissionReceipt> sent = new CompletableFuture<>();
        try (Mailer mailer = finite(transport, 0)) {
            final var registration = mailer.capacity().listener().onAdmissionGranted(grant -> {
                entered.countDown();
                awaitHandler(submit);
                grant.sendMail(email("in flight")).getCompletion().whenComplete((receipt, failure) -> {
                    if (failure != null) {
                        sent.completeExceptionally(failure);
                    } else {
                        sent.complete(receipt);
                    }
                });
                return PullResult.CONTINUE;
            }).register();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            registration.close();
            final var drained = registration.closeAsync();
            assertThat(drained).isNotDone();
            submit.countDown();
            drained.get(3, TimeUnit.SECONDS);
            sent.get(5, TimeUnit.SECONDS);
            assertThat(transport.subjects).containsExactly("in flight");
        } finally {
            submit.countDown();
        }
    }

    @Test
    void anUnboundedQueueAllowsNotificationsButRejectsEitherGrant() throws Exception {
        try (Mailer mailer = builder(new BlockingMailer()).buildMailer()) {
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            assertThatThrownBy(mailer.capacity()::hasPoolCapacity).isInstanceOf(IllegalStateException.class);
            final var tasks = new LinkedBlockingQueue<Runnable>();
            final var listener = mailer.capacity().listener().withExecutor(tasks::add)
                    .onAdmissionGranted(grant -> PullResult.WAIT_FOR_WORK);
            assertThatThrownBy(listener::register)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("withQueueCapacity");
            listener.clearAdmissionGranted().onAdmissionGrantedWhenPoolHasRoom(grant -> PullResult.WAIT_FOR_WORK);
            assertThatThrownBy(listener::registerPaused)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("withQueueCapacity");
            final AtomicInteger signals = new AtomicInteger();
            listener.clearAdmissionGrantedWhenPoolHasRoom().onAsyncCapacity(signals::incrementAndGet);
            assertThatThrownBy(() -> listener.withGrantExpiry(Duration.ofSeconds(1)).register())
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(tasks).isEmpty();
            try (var registration = listener.resetGrantExpiry().register()) {
                nextCallback(tasks).run();
                assertThat(signals).hasValue(1);
                assertThat(snapshot(mailer).getReservedCount()).isZero();
            }
        }
    }

    private static Mailer finite(final BlockingMailer transport, final int capacity) {
        final AsyncExecutionConfig config = AsyncExecutionConfig.builder()
                .withThreadPoolSize(1)
                .withQueueCapacity(capacity)
                .build();
        return builder(transport).withAsyncExecutionConfig(config).buildMailer();
    }

    private static Mailer waitingMailer(final BlockingMailer transport, final Duration wait) {
        final AsyncExecutionConfig config = AsyncExecutionConfig.builder()
                .withThreadPoolSize(1)
                .withQueueCapacity(0)
                .waitForCapacity(wait)
                .build();
        return builder(transport).withAsyncExecutionConfig(config).buildMailer();
    }

    private static Runnable nextCallback(final LinkedBlockingQueue<Runnable> callbacks) throws InterruptedException {
        final Runnable callback = callbacks.poll(3, TimeUnit.SECONDS);
        assertThat(callback).as("callback handed to the application executor").isNotNull();
        return callback;
    }

    private static void awaitWorkerExpiry(final Mailer mailer) throws InterruptedException {
        final ThreadPoolExecutor executor = (ThreadPoolExecutor) mailer.getOperationalConfig().getExecutorService();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (executor.getPoolSize() != 0 && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        assertThat(executor.getPoolSize()).isZero();
    }

    private static void awaitHandler(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void startingShutdownDoesNotRunApplicationThreadLocalHooksInsideTheMailerMonitor() throws Exception {
        try (Mailer mailer = finite(new BlockingMailer(), 0)) {
            final var inherited = new InheritableThreadLocal<String>() {
                @Override protected String childValue(final String parent) {
                    if (Thread.holdsLock(mailer)) {
                        throw new AssertionError("Application inheritance hook invoked under the Mailer monitor");
                    }
                    return parent;
                }
            };
            final CompletableFuture<Void> closing;
            inherited.set("application context");
            try {
                closing = mailer.closeAsync();
            } finally {
                inherited.remove();
            }
            closing.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void aBusyConnectionTestDoesNotBlockAnotherTestsImmediateAdmissionDecision() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.onTest = () -> {
            transport.started.countDown();
            awaitHandler(transport.release);
        };
        try (Mailer mailer = finite(transport, 0)) {
            final var running = mailer.async().testConnection();
            try {
                transport.awaitStarted();
                final var second = CompletableFuture.supplyAsync(mailer.async()::testConnection).get(2, TimeUnit.SECONDS);
                assertReason(failure(second), AsyncQueueRejectionReason.QUEUE_FULL);
            } finally {
                transport.release.countDown();
            }
            running.get(3, TimeUnit.SECONDS);
            assertThat(transport.tests).isOne();
        }
    }

    @Test
    void aRunningSynchronousCheckKeepsItsResourcesButCannotDelayClosingAdmission() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        transport.onTest = () -> {
            transport.started.countDown();
            awaitHandler(transport.release);
        };
        final var callers = Executors.newFixedThreadPool(2);
        try (Mailer mailer = finite(transport, 0);
             var held = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final var running = callers.submit(mailer.sync()::testConnection);
            final CompletableFuture<Void> closing;
            try {
                transport.awaitStarted();
                closing = callers.submit(mailer::closeAsync).get(2, TimeUnit.SECONDS);
                assertThat(closing).isNotDone();
                assertThat(snapshot(mailer).getReservedCount()).isZero();
                assertReason(failure(held.sendMail(email("revoked")).getCompletion()), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
                assertThatThrownBy(mailer.sync()::testConnection).isInstanceOf(IllegalStateException.class);
                assertThatThrownBy(mailer.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
            } finally {
                transport.release.countDown();
            }
            running.get(3, TimeUnit.SECONDS);
            closing.get(3, TimeUnit.SECONDS);
            assertThat(transport.tests).isOne();
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void aSynchronousConnectionCheckCannotWaitForItsOwnClose() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        try (Mailer mailer = finite(transport, 0)) {
            transport.onTest = () -> assertThatThrownBy(mailer::close).isInstanceOf(IllegalStateException.class);
            mailer.sync().testConnection();
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void closingRejectsAWaitingSendBeforeTheBusyWorkerReturns() throws Exception {
        final BlockingMailer transport = new BlockingMailer();
        final Mailer mailer = waitingMailer(transport, Duration.ofSeconds(10));
        final ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            mailer.async().sendMail(email("accepted"));
            transport.awaitStarted();
            final AtomicReference<Thread> thread = new AtomicReference<>();
            final var pending = caller.submit(() -> {
                thread.set(Thread.currentThread());
                return mailer.async().sendMail(email("waiting")).getCompletion();
            });
            awaitAdmissionWait(thread);
            final var closing = mailer.closeAsync();
            assertReason(failure(pending.get(2, TimeUnit.SECONDS)), AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
            assertThat(closing).isNotDone();
            assertThat(transport.subjects).containsExactly("accepted");
        } finally {
            transport.release.countDown();
            caller.shutdownNow();
            mailer.close();
        }
    }

    private static void awaitAdmissionWait(final AtomicReference<Thread> thread) throws InterruptedException {
        final long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while ((thread.get() == null || thread.get().getState() != Thread.State.TIMED_WAITING) && System.nanoTime() < end) {
            Thread.sleep(1);
        }
        assertThat(thread.get()).as("caller waiting for admission").isNotNull();
        assertThat(thread.get().getState()).isEqualTo(Thread.State.TIMED_WAITING);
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
        private Runnable onTest = () -> { };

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
            onTest.run();
        }

        void awaitStarted() throws InterruptedException {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
