package org.simplejavamail.mailer.internal;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.smtp.RecordingSmtpServer;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;

@Timeout(15)
class CapacityDispatchTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void everyRegistrationUsesTheDispatchersOriginalDecisionLock(final boolean ownsExecutor) throws Exception {
        try (var actual = mailer(1)) {
            final var mailer = spy((MailerImpl) actual);
            doReturn(ownsExecutor).when(mailer).ownsMailSendExecutor();
            try (var dispatcher = new CapacityDispatcher(mailer)) {
                doThrow(new AssertionError("A registration must not choose another gate")).when(mailer).ownsMailSendExecutor();
                final var ready = new CountDownLatch(1);
                final var options = dispatcher.builder();
                if (ownsExecutor) {
                    options.onAsyncCapacity(ready::countDown);
                } else {
                    options.onPoolCapacity(ready::countDown);
                }
                try (var registration = (CapacityRegistrationImpl) options.registerPaused()) {
                    assertThat(registration.decisions()).isSameAs(ownsExecutor ? ((MailerImpl) actual).requireAdmission() : dispatcher);
                    registration.resume();
                    await(ready);
                }
            }
        }
    }

    @Test
    void aLateExecutorRejectionCannotWithdrawACallbackThatAlreadyRanInline() throws Exception {
        final var calls = new AtomicInteger();
        final var second = new CountDownLatch(1);
        try (var mailer = mailer(1);
             var registration = mailer.capacity().listener().withExecutor(action -> {
                 action.run();
                 throw new RejectedExecutionException("late refusal");
             }).onAdmissionGranted(grant -> {
                 if (calls.incrementAndGet() == 1) {
                     return PullResult.CONTINUE;
                 }
                 second.countDown();
                 return WAIT_FOR_WORK;
             }).register()) {
            await(second);
            registration.closeAsync().get(3, SECONDS);
            assertThat(calls).hasValue(2);
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void resumingOneNotificationRechecksOnlyThatRegistration() throws Exception {
        final var calls = new AtomicInteger();
        final var offers = new LinkedBlockingQueue<Runnable>();
        final var other = new LinkedBlockingQueue<Runnable>();
        try (var mailer = mailer(1);
             var first = mailer.capacity().listener().withExecutor(offers::add).onAsyncCapacity(calls::incrementAndGet).register();
             var second = mailer.capacity().listener().withExecutor(other::add).onAsyncCapacity(() -> { }).register()) {
            take(offers).run();
            take(other).run();
            first.pause();
            first.resume();
            take(offers).run();
            assertThat(calls).hasValue(2);
            // A wake for the second source gives the inspector another complete pass.
            second.wakeUp();
            take(other).run();
            assertThat(other).isEmpty();
            assertThat(offers).isEmpty();
        }
    }

    @Test
    void pausedRegistrationWaitsForPublicationAndChecksRememberedWorkOnResume() throws Exception {
        final var calls = new AtomicInteger();
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var published = new AtomicReference<CapacityRegistration>();
        try (Mailer mailer = mailer(1);
             var registration = mailer.capacity().listener().withExecutor(tasks::add)
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         published.get().pause();
                         calls.incrementAndGet();
                         return WAIT_FOR_WORK;
                     }).registerPaused()) {
            published.set(registration);
            registration.wakeUp();
            try (var signal = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                assertThat(tasks).isEmpty();
            }
            // A second registration can see both openings while this one is still paused.
            final var other = new CountDownLatch(1);
            try (var active = mailer.capacity().listener().onPoolCapacity(other::countDown).register()) {
                await(other);
                assertThat(tasks).isEmpty();
            }
            registration.resume();
            take(tasks).run();
            assertThat(calls).hasValue(1);
            registration.wakeUp();
            registration.resume();
            take(tasks).run();
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void pausedRegistrationChecksInitialDemandWithoutAWakeAndCannotResumeAfterClosure() throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        try (Mailer mailer = mailer(1)) {
            final var builder = mailer.capacity().listener().withExecutor(tasks::add).onAsyncCapacity(() -> { });
            try (var paused = builder.registerPaused()) {
                paused.resume();
                take(tasks).run();
            }
            final var closed = builder.registerPaused();
            assertThat(closed.closeAsync()).isCompleted();
            closed.wakeUp();
            closed.resume();
            try (var active = builder.register()) {
                take(tasks).run();
                assertThat(tasks).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void steadyArrivalsDuringEverySuccessfulPoolCheckCannotStarveTheOutbox(final boolean poolSignal) throws Exception {
        final var published = new CountDownLatch(1);
        final var onLookup = new AtomicReference<Runnable>();
        final var lookups = new AtomicInteger();
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var sent = new CountDownLatch(1);
        try (var mailer = observingSnapshots(() -> {
            await(published);
            // Stop after a bounded number even if every notification discards the previous answer.
            if (lookups.incrementAndGet() <= 8) {
                onLookup.get().run();
            }
        }); var registration = mailer.capacity().listener().withExecutor(tasks::add)
                .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                    sent.countDown();
                    return WAIT_FOR_WORK;
                }).register()) {
            onLookup.set(poolSignal ? ((MailerImpl) mailer).definition().recovery::signalCapacityChange : registration::wakeUp);
            published.countDown();
            take(tasks).run();
            assertThat(sent.getCount()).isZero();
            assertThat(lookups.get()).as("offer before arrivals stop").isLessThanOrEqualTo(8);
        } finally {
            published.countDown();
        }
    }

    @Test
    void failedHandlerLosesItsGrantAndWithdrawsItsSiblingBeforeLogging() throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var saved = new AtomicReference<AdmissionGrant>();
        final var calls = new AtomicInteger();
        final var failure = new IllegalStateException("signer failed");
        final var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        final var email = mail.emailBuilder().startingBlank().from("sender@example.test").to("reader@example.test")
                .withPlainText("test").buildEmail();
        try (var mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(2).withQueueCapacity(0).build())
                .buildMailer();
             var registration = mailer.capacity().listener().withParallelism(2).withExecutor(tasks::add)
                     .onAdmissionGranted(grant -> {
                         if (calls.incrementAndGet() == 1) {
                             saved.set(grant);
                             throw failure;
                         }
                         return WAIT_FOR_WORK;
                     }).register()) {
            final Runnable first = take(tasks);
            final Runnable sibling = take(tasks);
            final var afterFailure = new AtomicReference<Throwable>();
            final var retired = new AtomicBoolean();
            final Logger logger = (Logger) LogManager.getLogger(CapacityInvocation.class);
            final var observer = new AbstractAppender("capacity-failure", null, null, false, Property.EMPTY_ARRAY) {
                @Override public void append(final LogEvent event) {
                    if (event.getThrown() == failure) {
                        afterFailure.set(catchThrowable(() -> saved.get().sendMail(email)));
                        sibling.run();
                        retired.set(registration.closeAsync().isDone());
                    }
                }
            };
            observer.start();
            logger.addAppender(observer);
            try {
                first.run();
            } finally {
                logger.removeAppender(observer);
                observer.stop();
            }
            assertThat(afterFailure.get()).isInstanceOf(IllegalStateException.class);
            assertThat(calls).hasValue(1);
            assertThat(retired).as("logging cannot hold up retirement").isTrue();
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
        }
    }

    @Test
    void aFailedFinalCheckReturnsTheGrantBeforeWarningTheApplication() throws Exception {
        final var reference = new AtomicReference<Mailer>();
        final var failure = new IllegalStateException("Unable to read pool state");
        final var freeDuringWarning = new CompletableFuture<Boolean>();
        final var calls = new AtomicInteger();
        try (var mailer = observingSnapshots(() -> {
            if (reference.get().getAsyncQueueSnapshot().orElseThrow().getReservedCount() == 1) {
                throw failure;
            }
        })) {
            reference.set(mailer);
            final Logger logger = (Logger) LogManager.getLogger(CapacityInvocation.class);
            final var observer = new AbstractAppender("pool-check-failure", null, null, false, Property.EMPTY_ARRAY) {
                @Override public void append(final LogEvent event) {
                    if (event.getThrown() == failure) {
                        freeDuringWarning.complete(mailer.capacity().hasAsyncCapacity());
                    }
                }
            };
            observer.start();
            logger.addAppender(observer);
            try (var registration = mailer.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(grant -> {
                calls.incrementAndGet();
                return WAIT_FOR_WORK;
            }).register()) {
                assertThat(freeDuringWarning.get(4, SECONDS)).isTrue();
                assertThat(calls).hasValue(0);
            } finally {
                logger.removeAppender(observer);
                observer.stop();
            }
        }
    }

    @Test
    void mixedCallbacksAreRejectedBeforeAnythingStarts() throws Exception {
        try (Mailer mailer = mailer(1)) {
            final var tasks = new LinkedBlockingQueue<Runnable>();
            final var listener = mailer.capacity().listener().withExecutor(tasks::add)
                    .onAsyncCapacity(() -> { })
                    .onAdmissionGranted(grant -> WAIT_FOR_WORK);
            assertThat(catchThrowable(listener::registerPaused)).isInstanceOf(IllegalArgumentException.class);
            assertThat(catchThrowable(listener::register)).isInstanceOf(IllegalArgumentException.class);
            assertThat(tasks).isEmpty();
        }
    }

    @Test
    void retirementAccountsForAnAcquiredGrantBeforeCallbackEntry() throws Exception {
        final var installing = new CountDownLatch(1);
        final var proceed = new CountDownLatch(1);
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var calls = new AtomicInteger();
        // Delay a real post-grant effect. Retirement must not need the granting thread to acknowledge ownership.
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
                installing.countDown();
                await(proceed);
                return super.schedule(action, delay, unit);
            }
        };
        timers.setRemoveOnCancelPolicy(true);
        try (Mailer actual = mailer(1)) {
            final var mailer = spy((MailerImpl) actual);
            final var operations = spy(mailer.operations());
            doReturn(timers).when(operations).timers();
            doReturn(operations).when(mailer).operations();
            try (var dispatcher = new CapacityDispatcher(mailer);
                 var registration = dispatcher.builder().withGrantExpiry(Duration.ofMinutes(1)).withExecutor(tasks::add)
                         .onAdmissionGranted(grant -> {
                             calls.incrementAndGet();
                             return WAIT_FOR_WORK;
                         }).register()) {
                final var running = CompletableFuture.runAsync(take(tasks));
                await(installing);
                assertThat(actual.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                registration.closeAsync().get(2, SECONDS);
                try (var now = actual.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                    proceed.countDown();
                    running.get(3, SECONDS);
                    assertThat(calls).hasValue(0);
                    assertThat(timers.getQueue()).isEmpty();
                    assertThat(actual.capacity().hasAsyncCapacity()).isFalse();
                }
            }
        } finally {
            proceed.countDown();
            timers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reportingAFailedOfferCannotDelayTheNextOne(final boolean expired) throws Exception {
        final var warning = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var offered = new LinkedBlockingQueue<Runnable>();
        final var unavailable = new IllegalStateException("First pool read failed");
        final var reads = new AtomicInteger();
        final Logger logger = (Logger) LogManager.getLogger(expired ? CapacityInvocation.class : CapacityDispatcher.class);
        final var observer = new AbstractAppender("capacity-reporting", null, null, false, Property.EMPTY_ARRAY) {
            @Override public void append(final LogEvent event) {
                if (event.getThrown() == unavailable || event.getMessage().getFormattedMessage().startsWith("A grant expired")) {
                    warning.countDown();
                    await(release);
                }
            }
        };
        try (var mailer = observingSnapshots(() -> {
            if (!expired && reads.getAndIncrement() == 0) {
                throw unavailable;
            }
        })) {
            observer.start();
            logger.addAppender(observer);
            final var builder = mailer.capacity().listener().withExecutor(offered::add);
            if (expired) {
                builder.onAdmissionGranted(grant -> WAIT_FOR_WORK).withGrantExpiry(Duration.ofNanos(1));
            } else {
                builder.onPoolCapacity(() -> { });
            }
            try (var registration = builder.register()) {
                final var running = expired ? CompletableFuture.runAsync(take(offered)) : CompletableFuture.completedFuture(null);
                try {
                    await(warning);
                    registration.wakeUp();
                    assertThat(offered.poll(2, SECONDS)).as("new offer while logging is blocked").isNotNull();
                } finally {
                    release.countDown();
                }
                running.get(3, SECONDS);
            } finally {
                release.countDown();
                logger.removeAppender(observer);
                observer.stop();
            }
        }
    }

    @Test
    void quietMailersReuseTheirIdleCallbackWorkers() throws Exception {
        final var mailers = new ArrayList<Mailer>();
        final var workers = new ArrayList<Integer>();
        try {
            for (int i = 0; i < 6; i++) {
                final Mailer mailer = mailer(1);
                mailers.add(mailer);
                workers.add(workersAfterFourEmptyReads(mailer));
            }
            assertThat(workers).as("live callback workers per idle Mailer").allMatch(count -> count <= 2);
        } finally {
            for (Mailer mailer : mailers) {
                mailer.close();
            }
        }
    }

    private static int workersAfterFourEmptyReads(final Mailer mailer) throws Exception {
        final var reads = new LinkedBlockingQueue<Thread>();
        final var registration = mailer.capacity().listener().onAdmissionGranted(grant -> {
            reads.add(Thread.currentThread());
            return WAIT_FOR_WORK;
        }).register();
        final var dispatcher = MailerImpl.class.getDeclaredField("capacityDispatcher");
        dispatcher.setAccessible(true);
        final var workers = CapacityDispatcher.class.getDeclaredField("workers");
        workers.setAccessible(true);
        final var pool = (ThreadPoolExecutor) workers.get(dispatcher.get(mailer));
        final var state = CapacityDispatcher.class.getDeclaredField("inspection");
        state.setAccessible(true);
        final var inspection = (AtomicReference<?>) state.get(dispatcher.get(mailer));
        for (int i = 0; i < 4; i++) {
            if (i > 0) {
                registration.wakeUp();
            }
            assertThat(reads.poll(3, SECONDS)).isNotNull();
            final long until = System.nanoTime() + SECONDS.toNanos(3);
            // The final inspection can move from the queue to a worker between two active-count
            // samples. Check the completed count first so the handoff cannot look like an idle pool.
            while (inspection.get() != CapacityDispatcher.Inspection.IDLE || pool.getCompletedTaskCount() < pool.getTaskCount()) {
                assertThat(System.nanoTime() - until).as("callback workers drained").isNegative();
                Thread.sleep(1);
            }
        }
        return pool.getPoolSize();
    }

    @Test
    void openingDuringRegistrationIsSeenWithoutAnotherChange() throws Exception {
        try (Mailer mailer = mailer(1);
             var held = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
            final var opening = new CountDownLatch(1);
            final var released = CompletableFuture.runAsync(held::close);
            try (var registration = mailer.capacity().listener().onAsyncCapacity(opening::countDown).register()) {
                released.get(3, SECONDS);
                await(opening);
            }
        }
    }

    @Test
    void heldGrantCountsOnceWhenAnotherPlaceBecomesFree() throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var entered = new CountDownLatch(1);
        final var finish = new CountDownLatch(1);
        try (Mailer mailer = mailer(2);
             var other = mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
             var registration = mailer.capacity().listener().withParallelism(2).withExecutor(tasks::add)
                     .onAdmissionGranted(grant -> {
                         entered.countDown();
                         await(finish);
                         return WAIT_FOR_WORK;
                     }).register()) {
            final var running = CompletableFuture.runAsync(take(tasks));
            try {
                await(entered);
                other.close();
                assertThat(take(tasks)).as("second opening while the first handler is busy").isNotNull();
            } finally {
                finish.countDown();
                running.get(3, SECONDS);
            }
        }
    }

    @Test
    void closingDoesNotWaitForTheSnapshotTakenAfterSubscribing() throws Exception {
        verifyRetirementDuringSnapshot(false);
    }

    @Test
    void retiredPoolInspectionCannotDelayAnotherRegistration() throws Exception {
        verifyRetirementDuringSnapshot(true);
    }

    private static void verifyRetirementDuringSnapshot(final boolean replace) throws Exception {
        final var rechecking = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var lookups = new AtomicInteger();
        final var entered = new CountDownLatch(1);
        try (var mailer = observingSnapshots(() -> {
            if (lookups.incrementAndGet() == 2) {
                rechecking.countDown();
                await(release);
            }
        });
             var registration = mailer.capacity().listener().onPoolCapacity(() -> { }).register()) {
            try {
                await(rechecking);
                assertThat(CompletableFuture.supplyAsync(registration::closeAsync).get(1, SECONDS)).isCompleted();
                if (replace) {
                    try (var other = mailer.capacity().listener().onAdmissionGranted(grant -> {
                        entered.countDown();
                        return WAIT_FOR_WORK;
                    }).register()) {
                        assertThat(entered.await(1, SECONDS)).as("admission while a retired pool check is blocked").isTrue();
                    }
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void poolInspectionFailureLeavesAdmissionHandlersReady() throws Exception {
        final var inspected = new CountDownLatch(1);
        final var admitted = new CountDownLatch(1);
        final var pooled = new CountDownLatch(1);
        final var checks = new AtomicInteger();
        try (var mailer = observingSnapshots(() -> {
            if (checks.incrementAndGet() == 1) {
                inspected.countDown();
                throw new IllegalStateException("failure inspecting the pool");
            }
        });
             var admission = mailer.capacity().listener().onAsyncCapacity(admitted::countDown).register();
             var registration = mailer.capacity().listener().onPoolCapacity(pooled::countDown).register()) {
            await(inspected);
            assertThat(admitted.await(1, SECONDS)).as("independent admission callback").isTrue();
            registration.wakeUp();
            await(pooled);
        }
    }

    @Test
    void admissionHandlerCanUseTheNextTurnWhileAnotherListenerChecksThePool() throws Exception {
        final var checked = new CountDownLatch(1);
        final var finishCheck = new CountDownLatch(1);
        final var checkReady = new CountDownLatch(1);
        final var calls = new AtomicInteger();
        final var returned = new AtomicInteger();
        final var tasks = new LinkedBlockingQueue<Runnable>();
        try (var mailer = observingSnapshots(() -> {
            if (calls.incrementAndGet() == 2) {
                checked.countDown();
                await(finishCheck);
            }
        });
             var registration = mailer.capacity().listener().withExecutor(tasks::add)
                     .onPoolCapacity(checkReady::countDown).register();
             var ready = mailer.capacity().listener().withExecutor(tasks::add)
                     .onAdmissionGranted(grant -> {
                         returned.incrementAndGet();
                         return PullResult.CONTINUE;
                     }).register()) {
            try {
                final Runnable early = take(tasks);
                await(checked);
                early.run();
                final Runnable next = take(tasks);
                finishCheck.countDown();
                // A separate registration determines when the dispatcher has seen the result.
                final var other = new CountDownLatch(1);
                try (var second = mailer.capacity().listener().onPoolCapacity(other::countDown).register()) {
                    await(other);
                }
                next.run();
                take(tasks).run();
                assertThat(returned).hasValue(2);
                assertThat(checkReady.getCount()).isZero();
            } finally {
                finishCheck.countDown();
            }
        }
    }

    @Test
    void newDemandDuringAFailedLookupGetsAnIndependentCheck() throws Exception {
        final var checking = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var completed = new CountDownLatch(2);
        final var checks = new AtomicInteger();
        try (var mailer = observingSnapshots(() -> {
            if (checks.incrementAndGet() == 1) {
                checking.countDown();
                await(release);
                throw new IllegalStateException("earlier lookup failed");
            }
        }); var registration = mailer.capacity().listener().onPoolCapacity(completed::countDown).register()) {
            try {
                await(checking);
                registration.wakeUp();
                try (var second = mailer.capacity().listener().onPoolCapacity(completed::countDown).register()) {
                    release.countDown();
                    await(completed);
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void emptyOutboxesSkipPoolChecksOnAdmissionReturns() throws Exception {
        final var lookups = new AtomicInteger();
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var turns = new AtomicInteger();
        try (var mailer = observingSnapshots(lookups::incrementAndGet);
             var dispatcher = new CapacityDispatcher((MailerImpl) mailer);
             var registration = dispatcher.builder().withExecutor(tasks::add).onAdmissionGrantedWhenPoolHasRoom(grant -> {
                 turns.incrementAndGet();
                 return WAIT_FOR_WORK;
             }).register()) {
            take(tasks).run();
            // An admission notification behind this listener marks the end of a dispatch pass.
            final var completions = new LinkedBlockingQueue<Runnable>();
            try (var barrier = dispatcher.builder().withExecutor(completions::add).onAsyncCapacity(() -> { }).register()) {
                take(completions).run();
                assertThat(lookups.getAndSet(0)).isPositive();
                for (int i = 0; i < 5; i++) {
                    try (var place = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                        assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
                    }
                    take(completions).run();
                }
                assertThat(lookups).hasValue(0);
                assertThat(turns).hasValue(1);
                registration.wakeUp();
                take(tasks).run();
                assertThat(turns).hasValue(2);
            }
        }
    }

    private static Mailer observingSnapshots(final Runnable observe) {
        return ObservedPool.build(() -> {
            if (Thread.currentThread().getName().startsWith("sjm-capacity-")) {
                observe.run();
            }
        }, () -> SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder().withSMTPServer("localhost", 1)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .buildMailer());
    }

    @Test
    void closingTheLastRegistrationStopsPostingInspectionsOnOrdinarySends() throws Exception {
        try (Mailer mailer = mailer(1)) {
            final var tasks = new LinkedBlockingQueue<Runnable>();
            final var registration = mailer.capacity().listener().withExecutor(tasks::add).onAsyncCapacity(() -> { }).register();
            take(tasks);
            registration.closeAsync().get(3, SECONDS);
            final var gate = ((MailerImpl) mailer).requireAdmission();
            assertThat(gate).extracting("onOpening").isNull();
            try (var held = mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
                 var next = mailer.capacity().listener().withExecutor(tasks::add).onAsyncCapacity(() -> { }).register()) {
                assertThat(gate).extracting("onOpening").isNotNull();
                held.close();
                take(tasks).run();
            }
        }
    }

    @Test
    void manyOutboxesShareABoundedSetOfWorkersAndEveryReadyOutboxGetsATurn() throws Exception {
        final int outboxes = 500;
        final var entered = new CountDownLatch(CapacityDispatcher.MAX_CALLBACK_WORKERS);
        final var release = new CountDownLatch(1);
        final var finished = new CountDownLatch(outboxes);
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        try (Mailer mailer = mailer(1)) {
            try {
                for (int index = 0; index < outboxes; index++) {
                    mailer.capacity().listener().onAsyncCapacity(() -> {
                        peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                        entered.countDown();
                        await(release);
                        active.decrementAndGet();
                        finished.countDown();
                    }).register();
                }
                assertThat(entered.await(3, SECONDS)).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(finished.await(3, SECONDS)).isTrue();
            assertThat(peak.get()).isEqualTo(CapacityDispatcher.MAX_CALLBACK_WORKERS);
        }
    }

    @Test
    void competingRegistrationsRotateBeforeAnyGetsASecondOffer() throws Exception {
        final int workerCount = CapacityDispatcher.MAX_CALLBACK_WORKERS;
        final var busy = new CountDownLatch(workerCount);
        final var oneWorker = new CountDownLatch(1);
        final var others = new CountDownLatch(1);
        final var offers = new LinkedBlockingQueue<Integer>();
        final List<CapacityRegistration> registrations = new ArrayList<>();
        try (Mailer mailer = mailer(2)) {
            try {
                for (int i = 0; i < workerCount; i++) {
                    final var release = i == 0 ? oneWorker : others;
                    mailer.capacity().listener().onAsyncCapacity(() -> {
                        busy.countDown();
                        await(release);
                    }).register();
                }
                await(busy);
                for (int id = 1; id <= 4; id++) {
                    final int outbox = id;
                    registrations.add(mailer.capacity().listener().withParallelism(2)
                            .withExecutor(task -> offers.add(outbox))
                            .onAdmissionGranted(grant -> WAIT_FOR_WORK).register());
                }
                registrations.get(1).pause();
                registrations.get(2).close();
                // One worker makes handoff order visible without assuming callback start order.
                oneWorker.countDown();
                for (int expected : List.of(1, 4, 1, 4)) {
                    assertThat(offers.poll(2, SECONDS)).isEqualTo(expected);
                }
                registrations.get(1).resume();
                assertThat(offers.poll(2, SECONDS)).isEqualTo(2);
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            } finally {
                oneWorker.countDown();
                others.countDown();
                registrations.forEach(CapacityRegistration::close);
            }
        }
    }

    @Test
    void billingGetsTheNextPlaceOnceItsTaskJoinsBehindOrders() throws Exception {
        final var billingTasks = new LinkedBlockingQueue<Runnable>();
        final var ordersTasks = new LinkedBlockingQueue<Runnable>();
        final var ordersInside = new CountDownLatch(1);
        final var releaseOrders = new CountDownLatch(1);
        final var visits = new LinkedBlockingQueue<String>();
        try (Mailer mailer = mailer(1);
             var billing = mailer.capacity().listener().withExecutor(billingTasks::add).onAdmissionGranted(grant -> {
                 visits.add("Billing");
                 return WAIT_FOR_WORK;
             }).register();
             var orders = mailer.capacity().listener().withExecutor(ordersTasks::add).onAdmissionGranted(grant -> {
                 visits.add("Orders");
                 ordersInside.countDown();
                 await(releaseOrders);
                 return PullResult.CONTINUE;
             }).register()) {
            final var delayed = new FutureTask<Void>(take(billingTasks), null);
            final var first = CompletableFuture.runAsync(take(ordersTasks));
            try {
                await(ordersInside);
                final var waiting = new Thread(delayed);
                waiting.start();
                awaitWaiting(waiting);
                assertThat(mailer.async().sendReservation().reserveIfAvailable()).isEmpty();
            } finally {
                releaseOrders.countDown();
            }
            first.get(3, SECONDS);
            delayed.get(3, SECONDS);
            take(ordersTasks).run();
            assertThat(visits).containsExactly("Orders", "Billing", "Orders");
        }
    }

    @Test
    void queuedHandoffsDoNotReserveTheOnlyOpeningOrPreventOtherRegistrationsFromUsingIt() throws Exception {
        final var delayed = new LinkedBlockingQueue<Runnable>();
        final var granted = new CountDownLatch(1);
        final var calls = new AtomicInteger();
        try (Mailer mailer = mailer(1);
             var billing = mailer.capacity().listener().withExecutor(delayed::add).onAdmissionGranted(grant -> {
                 calls.incrementAndGet();
                 return WAIT_FOR_WORK;
             }).register()) {
            final Runnable first = take(delayed);
            try (var orders = mailer.capacity().listener().onAdmissionGranted(grant -> {
                granted.countDown();
                return WAIT_FOR_WORK;
            }).register()) {
                await(granted);
                first.run();
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void closingWaitsForEnteredHandlersAndGrantCleanupButNeverForAnUnstartedHandoff() throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var entered = new CountDownLatch(2);
        final var firstExit = new CountDownLatch(1);
        final var lastExit = new CountDownLatch(1);
        final var called = new AtomicInteger();
        try (Mailer mailer = mailer(3)) {
            final var registration = mailer.capacity().listener().withParallelism(3).withExecutor(tasks::add)
                    .onAdmissionGranted(grant -> {
                        final boolean first = called.getAndIncrement() == 0;
                        entered.countDown();
                        await(first ? firstExit : lastExit);
                        throw new IllegalStateException("signer failed");
                    }).register();
            final var first = CompletableFuture.runAsync(take(tasks));
            final var second = CompletableFuture.runAsync(take(tasks));
            final var late = take(tasks);
            try {
                await(entered);
                registration.close();
                final var drained = registration.closeAsync();
                assertThat(registration.closeAsync().cancel(false)).isTrue();
                assertThat(drained).isNotDone();
                final var unused = drained.thenApply(ignored -> mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount());
                firstExit.countDown();
                CompletableFuture.anyOf(first, second).get(3, SECONDS);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                assertThat(drained).as("one entered handler still owns its grant").isNotDone();
                assertThat(registration.closeAsync()).isNotDone();
                lastExit.countDown();
                assertThat(unused.get(3, SECONDS)).isZero();
                assertThat(registration.closeAsync()).isCompleted();
                late.run();
                CompletableFuture.allOf(first, second).get(3, SECONDS);
                assertThat(called).hasValue(2);
            } finally {
                firstExit.countDown();
                lastExit.countDown();
            }
        }
    }

    @Test
    void handlerCanInitiateItsOwnRetirementAndChainMailerShutdown() throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var closing = new CompletableFuture<CompletableFuture<Void>>();
        try (Mailer mailer = mailer(1)) {
            final var reference = new AtomicReference<CapacityRegistration>();
            reference.set(mailer.capacity().listener().withExecutor(tasks::add).onAsyncCapacity(() -> {
                final var drained = reference.get().closeAsync();
                assertThat(drained).isNotDone();
                closing.complete(drained.thenCompose(ignored -> mailer.closeAsync()));
            }).register());
            take(tasks).run();
            closing.get(3, SECONDS).get(3, SECONDS);
        }
    }

    @Test
    void closingDoesNotRetireAHandlerWhenItsExecutorThrowsAfterStartingIt() throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var lateFailure = new CountDownLatch(1);
        try (Mailer mailer = mailer(1)) {
            final var registration = mailer.capacity().listener().withExecutor(task -> {
                CompletableFuture.runAsync(task);
                await(entered);
                lateFailure.countDown();
                throw new RejectedExecutionException("after starting");
            }).onAdmissionGranted(grant -> {
                entered.countDown();
                await(release);
                return WAIT_FOR_WORK;
            }).register();
            try {
                await(lateFailure);
                final var closing = registration.closeAsync();
                assertThat(closing).isNotDone();
                release.countDown();
                closing.get(3, SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void serviceThreadsUseTheMailersProviderLoaderEvenWhenAnotherThreadSignalsCapacity() throws Exception {
        final Thread caller = Thread.currentThread();
        final ClassLoader original = caller.getContextClassLoader();
        final ClassLoader application = new ClassLoader(original) { };
        caller.setContextClassLoader(application);
        try (Mailer mailer = mailer(1)) {
            // A container can signal capacity from a thread that cannot discover the application's mail providers.
            caller.setContextClassLoader(original);
            final var callback = new CompletableFuture<ClassLoader>();
            try (var registration = mailer.capacity().listener().onAsyncCapacity(() ->
                    callback.complete(Thread.currentThread().getContextClassLoader())).register()) {
                final MailSendOperations operations = ((MailerImpl) mailer).operations();
                final var timer = operations.timers().submit(() -> Thread.currentThread().getContextClassLoader());
                final var sender = mailer.getOperationalConfig().getExecutorService().submit(() -> Thread.currentThread().getContextClassLoader());
                assertThat(callback.get(3, SECONDS)).isSameAs(application);
                assertThat(timer.get(3, SECONDS)).isSameAs(application);
                assertThat(sender.get(3, SECONDS)).isSameAs(application);
            }
        } finally {
            caller.setContextClassLoader(original);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queuedWakeUpCannotEnterAfterMailerShutdownEvenBeforeDispatcherRetirement(final boolean pooled) throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1)) {
            final var builder = mailer.capacity().listener().withExecutor(tasks::add);
            if (pooled) {
                builder.onPoolCapacity(calls::incrementAndGet);
            } else {
                builder.onAsyncCapacity(calls::incrementAndGet);
            }
            try (var registration = builder.register()) {
                final Runnable queued = take(tasks);
                // Force the gap between closing admission and retiring the Mailer's registrations.
                ((MailerImpl) mailer).operations().shutdown();
                queued.run();
                assertThat(calls).hasValue(0);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPausedDelayedNotificationNeverCallsTheHandlerAfterResumeOrClose(final boolean pooled) throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1)) {
            final var builder = mailer.capacity().listener().withExecutor(tasks::add);
            if (pooled) {
                builder.onPoolCapacity(calls::incrementAndGet);
            } else {
                builder.onAsyncCapacity(calls::incrementAndGet);
            }
            try (var registration = builder.register()) {
                final Runnable queued = take(tasks);
                registration.pause();
                registration.resume();
                queued.run();
                assertThat(calls).hasValue(0);
                final Runnable second = take(tasks);
                registration.close();
                second.run();
                assertThat(calls).hasValue(0);
            }
        }
    }

    @Test
    void capacityAndExpiryWorkersDoNotRunApplicationInheritanceHooksUnderLocks() throws Exception {
        try (Mailer mailer = mailer(1)) {
            final var admission = ((MailerImpl) mailer).requireAdmission();
            final CountDownLatch signalled = new CountDownLatch(1);
            final AtomicInteger hooks = new AtomicInteger();
            final AtomicInteger inherited = new AtomicInteger();
            final InheritableThreadLocal<String> context = new InheritableThreadLocal<>() {
                @Override
                protected String childValue(final String parent) {
                    if (Thread.holdsLock(admission)) {
                        hooks.incrementAndGet();
                    }
                    return parent;
                }
            };
            context.set("customer");
            try (var registration = mailer.capacity().listener().onAsyncCapacity(() -> {
                if (context.get() != null) {
                    inherited.incrementAndGet();
                }
                signalled.countDown();
            }).register()) {
                assertThat(signalled.await(3, SECONDS)).isTrue();
                try (var place = mailer.async().sendReservation().withExpiry(Duration.ofSeconds(30)).reserveIfAvailable().orElseThrow()) {
                    assertThat(hooks).hasValue(0);
                    assertThat(inherited).hasValue(0);
                }
            } finally {
                context.remove();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastFifoWaiterAnnouncesTheRemainingOpening(final boolean reservation) throws Exception {
        try (Mailer mailer = mailer(2)) {
            final MailSendAdmission admission = ((MailerImpl) mailer).requireAdmission();
            final var timers = ((MailerImpl) mailer).operations().timers();
            final AtomicInteger openings = new AtomicInteger();
            admission.onOpening(openings::incrementAndGet);
            try (var first = mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
                 var second = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                final CountDownLatch queued = new CountDownLatch(1);
                final FutureTask<AutoCloseable> waiter = new FutureTask<>(() -> {
                    if (reservation) {
                        return admission.reserve(SECONDS.toNanos(5), 0, timers, () -> {
                            queued.countDown();
                            return true;
                        });
                    }
                    queued.countDown();
                    admission.admitTask(SECONDS.toNanos(5), false, null);
                    return () -> admission.leftExecutor(() -> { });
                });
                final Thread thread = new Thread(waiter);
                thread.start();
                assertThat(queued.await(3, SECONDS)).isTrue();
                awaitWaiting(thread);
                // Give back both places before the head waiter can claim its turn.
                synchronized (admission) {
                    first.close();
                    second.close();
                    assertThat(openings).hasValue(0);
                }
                try (var claimed = waiter.get(3, SECONDS)) {
                    assertThat(claimed).isNotNull();
                    assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
                    assertThat(openings).hasValue(1);
                }
            }
        }
    }

    @Test
    void wrappedSendExecutorCannotMakeAGrantWaitForItsOwnWorker() throws Exception {
        final AtomicInteger entries = new AtomicInteger();
        final var worker = new AtomicReference<Thread>();
        final AtomicInteger attempts = new AtomicInteger();
        final CountDownLatch returned = new CountDownLatch(1);
        try (Mailer mailer = mailer(1)) {
            final var sender = mailer.getOperationalConfig().getExecutorService();
            try (var registration = mailer.capacity().listener().withExecutor(action -> {
                attempts.incrementAndGet();
                sender.execute(() -> {
                    try {
                        worker.set(Thread.currentThread());
                        action.run();
                    } finally {
                        returned.countDown();
                    }
                });
            }).onAdmissionGranted(grant -> {
                entries.incrementAndGet();
                return WAIT_FOR_WORK;
            }).register()) {
                ReplayBarrier.awaitState(() -> returned.getCount() == 0 || worker.get() != null
                        && Arrays.stream(worker.get().getStackTrace())
                        .anyMatch(frame -> frame.getClassName().equals(MailSendAdmission.class.getName() + "$Waiter")
                                && frame.getMethodName().equals("awaitOpening")), "the wrapped handoff returned or requested its own place");
                assertThat(returned.getCount()).as("a send worker cannot enter the FIFO for its own place").isZero();
                registration.wakeUp();
                try (var held = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
                    assertThat(entries).hasValue(0);
                    assertThat(attempts).hasValue(1);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneOpeningOffersOneGrantEvenWhenFourCallbacksAreAllowed(final boolean pooled) throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1)) {
            final var builder = mailer.capacity().listener().withParallelism(4).withExecutor(tasks::add);
            final Function<AdmissionGrant, PullResult> handler = grant -> {
                calls.incrementAndGet();
                return WAIT_FOR_WORK;
            };
            if (pooled) {
                builder.onAdmissionGrantedWhenPoolHasRoom(handler);
            } else {
                builder.onAdmissionGranted(handler);
            }
            try (var registration = builder.register()) {
                final Runnable turn = take(tasks);
                registration.wakeUp();
                assertThat(tasks.poll(250, MILLISECONDS)).isNull();
                // A queued task has no place until it runs. Then it joins the same FIFO as other requests.
                final var pending = new FutureTask<Void>(turn, null);
                try (var other = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                    final var thread = new Thread(pending);
                    thread.start();
                    awaitWaiting(thread);
                    assertThat(calls).hasValue(0);
                }
                pending.get(3, SECONDS);
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void emptyReadWithdrawsASiblingAlreadyWaitingForAPlace() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final CountDownLatch preparing = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicInteger jobs = new AtomicInteger();
        try (Mailer mailer = mailer(2);
             var registration = mailer.capacity().listener().withExecutor(tasks::add).withParallelism(2)
                     .onAdmissionGranted(grant -> {
                         if (jobs.incrementAndGet() == 1) {
                             preparing.countDown();
                             await(finish);
                         }
                         return WAIT_FOR_WORK;
                     }).register()) {
            final Runnable first = take(tasks);
            final Runnable second = take(tasks);
            try (var occupied = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                final FutureTask<Void> active = new FutureTask<>(first, null);
                new Thread(active).start();
                try {
                    assertThat(preparing.await(3, SECONDS)).isTrue();
                    final var delayed = new FutureTask<Void>(second, null);
                    final var waiting = new Thread(delayed);
                    waiting.start();
                    awaitWaiting(waiting);
                    finish.countDown();
                    delayed.get(3, SECONDS);
                    assertThat(jobs).hasValue(1);
                } finally {
                    finish.countDown();
                    active.get(3, SECONDS);
                }
            }
        }
    }

    @Test
    void aWithdrawnTaskRetainsItsDispatchSlotUntilTheBorrowedExecutorDrainsIt() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1);
             var registration = mailer.capacity().listener().withExecutor(tasks::add).onAdmissionGranted(grant -> {
                 calls.incrementAndGet();
                 return WAIT_FOR_WORK;
             }).register()) {
            final Runnable queued = take(tasks);
            for (int i = 0; i < 5; i++) {
                registration.pause();
                registration.resume();
            }
            assertThat(tasks.poll(250, MILLISECONDS)).isNull();
            queued.run();
            assertThat(calls).hasValue(0);
            take(tasks).run();
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void emptyReadWithdrawsQueuedSiblingsAndKeepsThemWithinParallelism() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(2);
             var registration = mailer.capacity().listener().withParallelism(2).withExecutor(tasks::add)
                     .onAdmissionGranted(grant -> {
                         calls.incrementAndGet();
                         return WAIT_FOR_WORK;
                     }).register()) {
            final Runnable first = take(tasks);
            final Runnable sibling = take(tasks);
            first.run();
            registration.wakeUp();
            final Runnable fresh = take(tasks);
            assertThat(tasks.poll(250, MILLISECONDS)).isNull();
            sibling.run();
            assertThat(calls).hasValue(1);
            fresh.run();
            assertThat(calls).hasValue(2);
        }
    }

    @Test
    void aLateRejectionCannotRestartAHandlerThatAlreadyReportedAnEmptyOutbox() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final CountDownLatch rejecting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger offers = new AtomicInteger();
        try (Mailer mailer = mailer(2);
             var registration = mailer.capacity().listener().withParallelism(2).withExecutor(task -> {
                 if (offers.incrementAndGet() == 2) {
                     rejecting.countDown();
                     await(release);
                     throw new RejectedExecutionException();
                 }
                 tasks.add(task);
             }).onAdmissionGranted(grant -> WAIT_FOR_WORK).register()) {
            try {
                final Runnable first = take(tasks);
                assertThat(rejecting.await(3, SECONDS)).isTrue();
                first.run();
            } finally {
                release.countDown();
            }
            try (var signal = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                assertThat(offers).hasValue(2);
            }
            assertThat(tasks.poll(250, MILLISECONDS)).isNull();
            registration.wakeUp();
            take(tasks).run();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void withdrawingDuringThePoolRecheckReturnsThePlaceImmediately(final boolean close) throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1);
             var registration = mailer.capacity().listener().withExecutor(tasks::add)
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         calls.incrementAndGet();
                         return WAIT_FOR_WORK;
                     }).register()) {
            final FutureTask<Void> callback = new FutureTask<>(take(tasks), null);
            synchronized (ModuleLoader.loadBatchModule()) {
                startUntilPoolRecheck(mailer, callback);
                if (close) {
                    registration.close();
                } else {
                    registration.pause();
                }
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            }
            callback.get(3, SECONDS);
            assertThat(calls).hasValue(0);
            if (!close) {
                registration.resume();
                take(tasks).run();
                assertThat(calls).hasValue(1);
            }
        }
    }

    @Test
    void returningAnUnusedReservationSignalsCapacityButAnEmptyGrantWaitsForWork() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        try (Mailer mailer = mailer(1)) {
            try (var advisory = mailer.capacity().listener().withExecutor(tasks::add).onAsyncCapacity(() ->
                    mailer.async().sendReservation().reserveIfAvailable().orElseThrow().close()).register()) {
                take(tasks).run();
                // Stop after one repeat. An advisory callback cannot tell SJM that its outbox was empty.
                take(tasks);
            }
            try (var grants = mailer.capacity().listener().withExecutor(tasks::add)
                    .onAdmissionGranted(grant -> WAIT_FOR_WORK).register()) {
                take(tasks).run();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
                assertThat(tasks.poll(250, MILLISECONDS)).isNull();
                grants.wakeUp();
                take(tasks).run();
            }
        }
    }

    @Test
    void aFullPoolKeepsDemandEvenWhenTheGrantExpiresDuringTheFinalCheck() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final CountDownLatch busy = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger();
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) -> {
                 busy.countDown();
                 await(release);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             Mailer mailer = mailer(2, server.port());
             var registration = mailer.capacity().listener().withExecutor(tasks::add).withGrantExpiry(Duration.ofMillis(500))
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         calls.incrementAndGet();
                         return WAIT_FOR_WORK;
                     }).register()) {
            final FutureTask<Void> callback = new FutureTask<>(take(tasks), null);
            final var email = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank()
                    .from("sender@example.test").to("reader@example.test").withPlainText("test").buildEmail();
            final var competing = mailer.async().sendMail(email);
            try {
                await(busy);
                assertThat(mailer.capacity().hasPoolCapacity()).isFalse();
                synchronized (ModuleLoader.loadBatchModule()) {
                    startUntilPoolRecheck(mailer, callback);
                    // Both workers' places were taken. The timer must return the grant before this can succeed.
                    try (var next = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(2)).orElseThrow()) {
                        assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
                    }
                }
                callback.get(3, SECONDS);
                assertThat(calls).hasValue(0);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                assertThat(tasks.poll(100, MILLISECONDS)).isNull();
            } finally {
                release.countDown();
            }
            competing.getCompletion().get(10, SECONDS);
            take(tasks).run();
            assertThat(calls).hasValue(1);
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
        }
    }

    @Test
    void aNewerWakeWinsIfTheGrantExpiresDuringThePoolRecheck() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1);
             var registration = mailer.capacity().listener().withGrantExpiry(Duration.ofSeconds(1)).withExecutor(tasks::add)
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         calls.incrementAndGet();
                         return WAIT_FOR_WORK;
                     }).register()) {
            final FutureTask<Void> callback = new FutureTask<>(take(tasks), null);
            // Hold the real pool snapshot while the separate expiry timer returns the place.
            synchronized (ModuleLoader.loadBatchModule()) {
                startUntilPoolRecheck(mailer, callback);
                try (var successor = mailer.async().sendReservation().waitUpTo(Duration.ofSeconds(3)).orElseThrow()) {
                    registration.wakeUp();
                }
            }
            callback.get(3, SECONDS);
            assertThat(calls).hasValue(0);
            take(tasks).run();
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void aGrantThatAlreadyExpiredDoesNotInviteTheApplicationOrSpin() throws Exception {
        final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        final AtomicInteger calls = new AtomicInteger();
        try (Mailer mailer = mailer(1);
             var registration = mailer.capacity().listener().withGrantExpiry(Duration.ofNanos(1)).withExecutor(tasks::add)
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         calls.incrementAndGet();
                         return PullResult.CONTINUE;
                     }).register()) {
            take(tasks).run();
            assertThat(calls).hasValue(0);
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            assertThat(tasks.poll(250, MILLISECONDS)).isNull();
            registration.wakeUp();
            take(tasks).run();
            assertThat(calls).hasValue(0);
        }
    }

    private static void startUntilPoolRecheck(final Mailer mailer, final FutureTask<Void> callback) throws InterruptedException {
        final Thread thread = new Thread(callback);
        thread.start();
        final long until = System.nanoTime() + SECONDS.toNanos(3);
        while (!waitingForPoolSnapshot(thread) && System.nanoTime() < until) {
            Thread.sleep(1);
        }
        assertThat(waitingForPoolSnapshot(thread)).as("callback reached the final pool recheck").isTrue();
        assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
    }

    private static boolean waitingForPoolSnapshot(final Thread thread) {
        final ThreadInfo info = ManagementFactory.getThreadMXBean().getThreadInfo(thread.getId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == Thread.currentThread().getId()
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(ModuleLoader.loadBatchModule());
    }

    private static Mailer mailer(final int workers) {
        return mailer(workers, 1);
    }

    private static Mailer mailer(final int workers, final int port) {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder()
                .withSMTPServer("localhost", port)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(workers).withQueueCapacity(0).build())
                .buildMailer();
    }

    private static Runnable take(final LinkedBlockingQueue<Runnable> tasks) throws InterruptedException {
        final Runnable next = tasks.poll(3, SECONDS);
        assertThat(next).as("callback handed to the application executor").isNotNull();
        return next;
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(3, SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void awaitWaiting(final Thread waiter) throws InterruptedException {
        final long until = System.nanoTime() + SECONDS.toNanos(3);
        while (waiter.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until) {
            Thread.sleep(1);
        }
        assertThat(waiter.getState()).isEqualTo(Thread.State.TIMED_WAITING);
    }
}
