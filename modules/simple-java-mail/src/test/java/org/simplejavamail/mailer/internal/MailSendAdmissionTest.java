package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.config.ConfigLoader;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MINUTES;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.RESERVATION_EXPIRED;

@Timeout(15)
class MailSendAdmissionTest {
    // A real alarm is parked well beyond the test. Only the admission clock moves in these traces.
    private static final long TICK = MINUTES.toNanos(1);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lastWaiterPublishesSpareRoomBeforeItsAlarmIsInstalled(final boolean refuseAlarm) throws Exception {
        final var admission = new MailSendAdmission(2, 0, MailSendRejectedException::new);
        final var joined = new CountDownLatch(1);
        final var installing = new CountDownLatch(1);
        final var proceed = new CountDownLatch(1);
        final var openings = new AtomicInteger();
        final var alarms = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                installing.countDown();
                ReplayBarrier.await(proceed, "finish alarm installation");
                if (refuseAlarm) {
                    throw new RejectedExecutionException("scheduler closed");
                }
                return super.schedule(alarm, delay, unit);
            }
        };
        final var caller = Executors.newSingleThreadExecutor();
        try (var first = admission.reserve(0, 0, alarms, () -> true);
             var second = admission.reserve(0, 0, alarms, () -> true)) {
            admission.onOpening(() -> {
                assertThat(Thread.holdsLock(admission)).isFalse();
                openings.incrementAndGet();
            });
            final var waiter = caller.submit(() -> admission.reserve(TICK, TICK, alarms, () -> {
                joined.countDown();
                return true;
            }));
            ReplayBarrier.await(joined, "one live waiter");
            // Return both places before the waiter can claim either.
            synchronized (admission) {
                first.returnUnused();
                second.returnUnused();
                assertThat(openings).hasValue(0);
            }
            ReplayBarrier.await(installing, "blocked scheduler");
            // Calling hasCapacity here could publish the missing wake on the waiter's behalf.
            assertThat(openings).as("spare place before timer installation returns").hasValue(1);
            proceed.countDown();
            if (refuseAlarm) {
                assertThatThrownBy(() -> ReplayBarrier.await(waiter, "rejected timer"))
                        .hasCauseInstanceOf(RejectedExecutionException.class);
            } else {
                try (var grant = ReplayBarrier.await(waiter, "installed timer")) {
                    assertThat(grant.isHeld()).isTrue();
                    assertThat(openings).hasValue(1);
                }
            }
            assertThat(openings).hasValue(2);
            assertThat(admission.reservedCount()).isZero();
        } finally {
            proceed.countDown();
            caller.shutdownNow();
            alarms.shutdownNow();
            ReplayBarrier.awaitTermination(caller);
            ReplayBarrier.awaitTermination(alarms);
        }
    }

    @Test
    void shutdownWhileArmingExpiryReportsMailerClosure() {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                // Shutdown revokes the place before the scheduler accepts its alarm.
                admission.beginDraining();
                shutdown();
                return super.schedule(alarm, delay, unit);
            }
        };
        assertThatThrownBy(() -> admission.reserve(0, TICK, timers, () -> true))
                .isInstanceOfSatisfying(MailSendRejectedException.class, failure -> {
                    assertThat(failure.getReason()).isEqualTo(EXECUTOR_SHUT_DOWN);
                    assertThat(failure.getSuppressed()).singleElement().isInstanceOf(RejectedExecutionException.class);
                });
        assertThat(admission.reservedCount()).isZero();
    }

    @Test
    void rejectedExpiryInstallationCannotHoldTheOnlyPlaceOrCallOutUnderTheGate() throws Exception {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1);
        timers.shutdown();
        final var openings = new AtomicInteger();
        admission.onOpening(() -> {
            assertThat(Thread.holdsLock(admission)).isFalse();
            openings.incrementAndGet();
        });
        assertThatThrownBy(() -> admission.reserve(0, TICK, timers, () -> true))
                .isInstanceOf(RejectedExecutionException.class);
        assertThat(admission.reservedCount()).isZero();
        assertThat(openings).hasValue(1);
        try (var next = admission.reserve(0, 0, timers, () -> true)) {
            assertThat(next.isHeld()).isTrue();
        }
        assertThat(openings).hasValue(2);
    }

    private enum Race { ADVANCE_TO_EXPIRY, CONSUME, RELEASE, DRAIN }

    /** Exercise every order, including a late alarm, a caller giving up and a retry returning during drain. */
    @Test
    void allReservationEndingsLeaveOnePlaceForTheNextOwner() throws Exception {
        final var alarms = new ScheduledThreadPoolExecutor(1);
        alarms.setRemoveOnCancelPolicy(true);
        try {
            checkPermutations(alarms, new ArrayList<>());
        } finally {
            alarms.shutdownNow();
        }
    }

    private static void checkPermutations(final ScheduledThreadPoolExecutor alarms, final List<Race> order) throws Exception {
        if (order.size() == Race.values().length) {
            checkEndings(alarms, order);
            return;
        }
        for (Race event : Race.values()) {
            if (!order.contains(event)) {
                order.add(event);
                checkPermutations(alarms, order);
                order.remove(order.size() - 1);
            }
        }
    }

    private static void checkEndings(final ScheduledThreadPoolExecutor alarms, final List<Race> order) throws Exception {
        final var clock = new AtomicLong();
        final var gate = new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
        try (var place = gate.reserve(0, TICK, alarms, () -> true)) {
            final Race owner = order.get(0);
            for (Race action : order) {
                switch (action) {
                    case ADVANCE_TO_EXPIRY:
                        clock.set(TICK);
                        assertThat(place.isHeld()).as("order %s", order).isFalse();
                        break;
                    case RELEASE:
                        place.close();
                        break;
                    case DRAIN:
                        gate.beginDraining();
                        break;
                    case CONSUME:
                        if (owner == Race.CONSUME) {
                            place.consume();
                        } else if (owner == Race.RELEASE) {
                            assertThatThrownBy(place::consume).isInstanceOf(IllegalStateException.class);
                        } else {
                            assertRejected(place::consume, owner == Race.DRAIN ? EXECUTOR_SHUT_DOWN : RESERVATION_EXPIRED);
                        }
                        break;
                }
                assertThat(gate.reservedCount()).as("order %s after %s", order, action).isZero();
                assertThat(alarms.getQueue()).isEmpty();
                final boolean free = owner != Race.CONSUME;
                assertThat(tryAdmission(gate, true)).as("retry in %s after %s", order, action).isEqualTo(free);
                assertThat(tryAdmission(gate, true)).as("one owner in %s", order).isFalse();
                if (free) {
                    gate.leftExecutor(() -> { });
                }
            }
            if (owner == Race.CONSUME) {
                gate.leftExecutor(() -> { });
            }
            gate.stop();
        }
    }

    @ParameterizedTest
    @CsvSource({"none,ABC", "A,BC", "B,AC", "C,AB"})
    void survivingWaitersKeepTheirOrder(final String withdrawn, final String expected) throws Exception {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var callers = Executors.newFixedThreadPool(3);
        final var requests = new LinkedHashMap<String, Future<?>>();
        final var withdrawing = new AtomicBoolean();
        final var winners = new StringBuffer();
        try (var held = admission.reserve(0, 0, timers, () -> true)) {
            for (String id : List.of("A", "B", "C")) {
                final var joined = new CountDownLatch(1);
                requests.put(id, callers.submit(() -> {
                    try (var place = admission.reserve(TICK, 0, timers, () -> {
                        joined.countDown();
                        return !withdrawing.get() || !id.equals(withdrawn);
                    })) {
                        if (place != null) {
                            winners.append(id);
                        }
                    }
                    return null;
                }));
                ReplayBarrier.await(joined, id + " joined the queue");
            }
            synchronized (admission) {
                withdrawing.set(true);
                admission.wakeWaiters();
                // The gate can discard a sleeping head. A later waiter removes its own ticket.
                assertThat(admission.hasCapacity()).isFalse();
            }
            if (requests.containsKey(withdrawn)) {
                ReplayBarrier.await(requests.get(withdrawn), "withdraw " + withdrawn);
            }
            held.close();
            for (var request : requests.values()) {
                ReplayBarrier.await(request, "all live callers served");
            }
            assertThat(winners.toString()).isEqualTo(expected);
        } finally {
            admission.stop();
            callers.shutdownNow();
            timers.shutdownNow();
        }
    }

    @Test
    void withdrawingTheSecondWaiterKeepsTheFirstRetryAheadOfNewArrivals() throws Exception {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var callers = Executors.newFixedThreadPool(2);
        final var first = new CountDownLatch(1);
        final var second = new CountDownLatch(1);
        final var interested = new AtomicBoolean(true);
        try (var held = admission.reserve(0, 0, timers, () -> true)) {
            final var retry = callers.submit(() -> {
                synchronized (admission) {
                    first.countDown();
                    admission.admitTask(TICK, true, null);
                }
                return true;
            });
            ReplayBarrier.await(first, "retry joining the admission queue");
            final var later = callers.submit(() -> admission.reserve(TICK, 0, timers, () -> {
                second.countDown();
                return interested.get();
            }));
            ReplayBarrier.await(second, "second caller waiting for the same place");
            synchronized (admission) {
                interested.set(false);
                admission.wakeWaiters();
            }
            assertThat(ReplayBarrier.await(later, "second caller withdrew")).isNull();
            // The sleeper cannot repair a lost ticket before this immediate caller asks.
            synchronized (admission) {
                held.close();
                assertThat(tryAdmission(admission, false)).as("the earlier retry still owns the next turn").isFalse();
            }
            assertThat(ReplayBarrier.await(retry, "retry admitted")).isTrue();
            admission.leftExecutor(() -> { });
            assertThat(admission.availablePlaces()).isOne();
        } finally {
            admission.stop();
            callers.shutdownNow();
            timers.shutdownNow();
        }
    }

    @Test
    void aQueuedRetryKeepsItsTurnWhenShutdownRevokesTheLastReservation() throws Exception {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var olderRan = new AtomicBoolean();
        final var older = new FutureTask<Void>(() -> {
            admission.admitTask(TICK, true, null);
            olderRan.set(true);
            admission.leftExecutor(() -> { });
            return null;
        });
        final var caller = new Thread(older);
        try (var held = admission.reserve(0, 0, timers, () -> true)) {
            caller.start();
            ReplayBarrier.awaitState(() -> caller.getState() == Thread.State.TIMED_WAITING, "older retry waiting for a place");
            // Two Mailers can dispatch retries to the same executor. Let the later one
            // ask before the sleeper resumes. Its wait releases the gate to the older one.
            synchronized (admission) {
                admission.beginDraining();
                assertRejected(held::consume, EXECUTOR_SHUT_DOWN);
                admission.admitTask(TICK, true, null);
                assertThat(olderRan).as("the earlier retry must enter first").isTrue();
            }
            admission.leftExecutor(() -> { });
            ReplayBarrier.await(older, "older retry finished");
        } finally {
            admission.stop();
            timers.shutdownNow();
        }
    }

    @Test
    void aDrainingRetryCanUseARevokedPlaceBeforeTheInitialWaiterRuns() throws Exception {
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var queued = new CountDownLatch(1);
        try (var held = admission.reserve(0, 0, timers, () -> true)) {
            final var waiter = new FutureTask<>(() -> admission.reserve(TICK, 0, timers, () -> {
                queued.countDown();
                return true;
            }));
            new Thread(waiter).start();
            assertThat(queued.await(3, SECONDS)).isTrue();
            synchronized (admission) {
                admission.beginDraining();
                assertRejected(held::consume, EXECUTOR_SHUT_DOWN);
                assertThat(tryAdmission(admission, true)).as("retry resuming before the waiter wakes").isTrue();
                admission.leftExecutor(() -> { });
            }
            assertThatThrownBy(() -> waiter.get(3, SECONDS)).cause().isInstanceOfSatisfying(
                    MailSendRejectedException.class, failure -> assertThat(failure.getReason()).isEqualTo(EXECUTOR_SHUT_DOWN));
        } finally {
            admission.stop();
            timers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anExpiredOrWithdrawnWaiterCannotHideAnOpeningBeforeItReturns(final boolean withdraw) throws Exception {
        final var now = new AtomicLong();
        final var interested = new AtomicBoolean(true);
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, now::get);
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var queued = new CountDownLatch(1);
        final var openings = new AtomicInteger();
        admission.onOpening(openings::incrementAndGet);
        try (var held = admission.reserve(0, 0, timers, () -> true)) {
            final var waiter = new FutureTask<>(() -> admission.reserve(TICK, 0, timers, () -> {
                queued.countDown();
                return interested.get();
            }));
            new Thread(waiter).start();
            assertThat(queued.await(3, SECONDS)).isTrue();
            synchronized (admission) {
                if (withdraw) {
                    interested.set(false);
                    admission.wakeWaiters();
                } else {
                    now.addAndGet(TICK);
                }
                held.close();
                assertThat(admission.hasCapacity()).isTrue();
                assertThat(openings).hasValue(1);
                assertThat(tryAdmission(admission, false)).isTrue();
            }
            assertThat(waiter.get(3, SECONDS)).isNull();
            assertThat(admission.hasCapacity()).isFalse();
            admission.leftExecutor(() -> { });
            assertThat(openings).hasValue(2);
        } finally {
            admission.stop();
            timers.shutdownNow();
        }
    }

    @Test
    void aWaitingSenderCanTakeAnExpiredPlaceWhileTheTimerIsBusy() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        final var email = mail.emailBuilder().startingBlank().from("sender@example.org")
                .withRecipients(mail.recipientBuilder().to("Reader", "reader@example.org"))
                .fixingMessageId("<admission@example.org>").withSubject("Admission test").withPlainText("test").buildEmail();
        final var executor = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0)
                .waitForCapacity(Duration.ofSeconds(10)).build();
        try (var mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).withProperty("mail.host", "localhost")
                .withAsyncExecutionConfig(executor).buildMailer()) {
            final var occupied = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            ((MailerImpl) mailer).operations().timers().submit(() -> {
                occupied.countDown();
                release.await();
                return null;
            });
            try {
                assertThat(occupied.await(3, SECONDS)).isTrue();
                try (var held = mailer.async().sendReservation().withExpiry(Duration.ofMillis(50)).reserveIfAvailable().orElseThrow()) {
                    final var sender = new FutureTask<>(() -> mailer.async().sendMail(email));
                    new Thread(sender).start();
                    final var sent = sender.get(3, SECONDS).getOutcome().get(8, SECONDS);
                    assertThat(sent.isSuccessful()).isTrue();
                    assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                    final var expired = held.sendMail(email).getOutcome().get(3, SECONDS);
                    assertThat(expired.getFailure()).get().isInstanceOfSatisfying(MailSendRejectedException.class,
                            failure -> assertThat(failure.getReason()).isEqualTo(RESERVATION_EXPIRED));
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void theAlarmUsesTheRemainingGrantTimeAndTheLastTickCanStillBeSpent() throws Exception {
        final var clock = new AtomicLong();
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
        final var delayNanos = new AtomicLong();
        final var timers = new ScheduledThreadPoolExecutor(1) {
            @Override
            public ScheduledFuture<?> schedule(final Runnable alarm, final long delay, final TimeUnit unit) {
                delayNanos.set(unit.toNanos(delay));
                return super.schedule(alarm, 1, MINUTES);
            }
        };
        try (var place = admission.reserve(0, TICK, timers, () -> true)) {
            assertThat(delayNanos).hasValue(TICK);
            clock.set(TICK - 1);
            place.consume();
            clock.set(TICK);
            assertThat(admission.hasCapacity()).isFalse();
            admission.leftExecutor(() -> { });
            assertThat(admission.hasCapacity()).isTrue();
        } finally {
            timers.shutdownNow();
        }
    }

    @Test
    void expiryAtTheSameInstantAcrossClockWrapWakesOnceAndLeavesTheLongerGrantAlone() throws Exception {
        final var now = new AtomicLong(Long.MAX_VALUE - TICK);
        final var timers = new ScheduledThreadPoolExecutor(1);
        timers.setRemoveOnCancelPolicy(true);
        final var admission = new MailSendAdmission(2, 1, MailSendRejectedException::new, now::get);
        final var openings = new AtomicInteger();
        admission.onOpening(openings::incrementAndGet);
        try (var longest = admission.reserve(0, Long.MAX_VALUE, timers, () -> true);
             var first = admission.reserve(0, 2 * TICK, timers, () -> true);
             var second = admission.reserve(0, 2 * TICK, timers, () -> true)) {
            now.addAndGet(2 * TICK - 1);
            assertThat(admission.hasCapacity()).isFalse();
            now.incrementAndGet();
            assertThat(admission.availablePlaces()).isEqualTo(2);
            assertThat(admission.reservedCount()).isOne();
            assertThat(timers.getQueue()).hasSize(1);
            assertRejected(first::consume, RESERVATION_EXPIRED);
            assertRejected(second::consume, RESERVATION_EXPIRED);
            first.close();
            second.close();
            assertThat(openings).hasValue(1);
            longest.consume();
            assertThat(timers.getQueue()).isEmpty();
            admission.leftExecutor(() -> { });
            assertThat(admission.availablePlaces()).isEqualTo(3);
        } finally {
            admission.stop();
            timers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiryServesTheFirstLiveWaiterEvenWhenANewSenderFindsIt(final boolean withdrawFirst) throws Exception {
        final var clock = new AtomicLong();
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var callers = Executors.newFixedThreadPool(2);
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
        final var firstWaiting = new CountDownLatch(1);
        final var secondWaiting = new CountDownLatch(1);
        final var openings = new AtomicInteger();
        admission.onOpening(openings::incrementAndGet);
        try (var original = admission.reserve(0, TICK, timers, () -> true)) {
            final var reservation = callers.submit(() -> {
                synchronized (admission) {
                    // The next caller can enter only once this request has joined the FIFO and started waiting.
                    firstWaiting.countDown();
                    return admission.reserve(3 * TICK, 0, timers, () -> !withdrawFirst || clock.get() == 0);
                }
            });
            assertThat(firstWaiting.await(3, SECONDS)).isTrue();
            final var send = callers.submit(() -> {
                synchronized (admission) {
                    secondWaiting.countDown();
                    admission.admitTask(3 * TICK, false, null);
                }
                return true;
            });
            assertThat(secondWaiting.await(3, SECONDS)).isTrue();
            synchronized (admission) {
                clock.addAndGet(TICK);
                assertThat(tryAdmission(admission, false)).isFalse();
                assertThat(admission.reserve(0, 0, timers, () -> true)).isNull();
            }
            assertRejected(original::consume, RESERVATION_EXPIRED);
            if (withdrawFirst) {
                assertThat(reservation.get(3, SECONDS)).isNull();
            } else {
                try (var winner = reservation.get(3, SECONDS)) {
                    assertThat(winner.isHeld()).isTrue();
                    assertThat(send).isNotDone();
                    assertThat(openings).hasValue(0);
                }
            }
            assertThat(send.get(3, SECONDS)).isTrue();
            assertThat(openings).hasValue(0);
            admission.leftExecutor(() -> { });
            assertThat(openings).hasValue(1);
        } finally {
            admission.stop();
            callers.shutdownNow();
            timers.shutdownNow();
        }
    }

    @Test
    void aLateAlarmCannotBlockEitherKindOfImmediateAdmissionOrReturnAnAlreadyReusedPlace() throws Exception {
        final var now = new AtomicLong();
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, now::get);
        final var timers = new ScheduledThreadPoolExecutor(1);
        timers.setRemoveOnCancelPolicy(true);
        try (var first = admission.reserve(0, TICK, timers, () -> true)) {
            now.addAndGet(TICK);
            try (var second = admission.reserve(0, TICK, timers, () -> true)) {
                assertThat(second).isNotNull();
                now.addAndGet(TICK);
                assertThat(tryAdmission(admission, false)).isTrue();
                assertRejected(first::consume, RESERVATION_EXPIRED);
                assertRejected(second::consume, RESERVATION_EXPIRED);
            }
            assertThat(timers.getQueue()).isEmpty();
            assertThat(admission.hasCapacity()).isFalse();
            admission.leftExecutor(() -> { });
            assertThat(admission.availablePlaces()).isOne();
        } finally {
            admission.stop();
            timers.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void whenTheHeadTimesOutOrWithdrawsAtExpiryListenersStillLearnAboutTheOpening(final boolean withdraw) throws Exception {
        final var clock = new AtomicLong();
        final var timers = new ScheduledThreadPoolExecutor(1);
        final var gate = new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
        final var queued = new CountDownLatch(1);
        final var openings = new AtomicInteger();
        gate.onOpening(openings::incrementAndGet);
        try (var held = gate.reserve(0, TICK, timers, () -> true)) {
            final var waiter = new FutureTask<>(() -> gate.reserve(TICK, 0, timers, () -> {
                queued.countDown();
                return !withdraw || clock.get() == 0;
            }));
            new Thread(waiter).start();
            assertThat(queued.await(3, SECONDS)).isTrue();
            synchronized (gate) {
                clock.addAndGet(TICK);
                gate.wakeWaiters();
            }
            assertThat(waiter.get(3, SECONDS)).isNull();
            assertThat(openings).hasValue(1);
            assertRejected(held::consume, RESERVATION_EXPIRED);
            assertThat(gate.hasCapacity()).isTrue();
        } finally {
            gate.stop();
            timers.shutdownNow();
        }
    }

    @ParameterizedTest(name = "seed {0}")
    @ValueSource(longs = {989, 45001, 0x5EED, 0xC0FFEE})
    void admissionMatchesAnIndependentLedgerAfterEveryTransition(final long seed) throws Exception {
        for (int queue : new int[]{0, 3, -1}) {
            try (Ledger ledger = new Ledger(queue)) {
                final var random = new Random(seed);
                for (int step = 0; step < 300; step++) {
                    final Action action = Action.values()[random.nextInt(Action.values().length)];
                    try {
                        ledger.apply(action, random);
                        ledger.checkBalances();
                    } catch (AssertionError | RuntimeException failure) {
                        throw new AssertionError("seed=" + seed + ", queue=" + queue + ", step=" + step + ", action=" + action, failure);
                    }
                }
                ledger.drainAndStop();
            }
        }
    }

    private static boolean tryAdmission(final MailSendAdmission admission, final boolean retry) {
        try {
            admission.admitTask(0, retry, null);
            return true;
        } catch (MailSendRejectedException refused) {
            if (refused.getReason() == AsyncQueueRejectionReason.QUEUE_FULL) {
                return false;
            }
            throw refused;
        } catch (InterruptedException unexpected) {
            throw new AssertionError(unexpected);
        }
    }

    private static void assertRejected(final Runnable action, final AsyncQueueRejectionReason expected) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(MailSendRejectedException.class,
                rejected -> assertThat(rejected.getReason()).isEqualTo(expected));
    }

    private enum Action { SEND, RESERVE, RESERVE_TIMED, ADVANCE, CONSUME, RELEASE, EXIT, STOP_BEFORE_REPORT, REPORT }

    /** A simple ledger counts each owner separately. It finds overdue grants by scanning the whole list. */
    private static final class Ledger implements AutoCloseable {
        private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
        private final MailSendOperation.Turn stopped = mock(MailSendOperation.Turn.class);
        private final List<Grant> grants = new ArrayList<>();
        private final MailSendAdmission admission;
        private final long limit;
        private long tick;
        private int executing;
        private int awaitingReport;

        private Ledger(final int queue) {
            timers.setRemoveOnCancelPolicy(true);
            limit = queue < 0 ? Long.MAX_VALUE : 2 + queue;
            admission = new MailSendAdmission(2, queue, MailSendRejectedException::new, () -> tick * TICK);
            when(stopped.holdPlaceUntilReporting(admission)).thenReturn(true);
        }

        void apply(final Action action, final Random random) throws InterruptedException {
            switch (action) {
                case SEND:
                    admitSend();
                    break;
                case RESERVE:
                case RESERVE_TIMED:
                    reserve(action == Action.RESERVE ? 0 : 1 + random.nextInt(4));
                    break;
                case ADVANCE:
                    tick += 1 + random.nextInt(3);
                    grants.removeIf(grant -> grant.until <= tick);
                    break;
                case CONSUME:
                case RELEASE:
                    finishReservation(random, action);
                    break;
                case EXIT:
                case STOP_BEFORE_REPORT:
                    exitExecutor(action);
                    break;
                case REPORT:
                    if (awaitingReport > 0) {
                        admission.reportingStarted();
                        awaitingReport--;
                    }
                    break;
            }
        }

        private void admitSend() {
            final boolean room = remaining() > 0;
            assertThat(tryAdmission(admission, false)).isEqualTo(room);
            if (room) {
                executing++;
            }
        }

        private void exitExecutor(final Action action) {
            if (executing == 0) {
                return;
            }
            if (action == Action.STOP_BEFORE_REPORT) {
                admission.leftExecutor(stopped);
                awaitingReport++;
            } else {
                admission.leftExecutor(() -> { });
            }
            executing--;
        }

        private void finishReservation(final Random random, final Action action) {
            if (grants.isEmpty()) {
                return;
            }
            final var place = grants.remove(random.nextInt(grants.size())).place;
            if (action == Action.CONSUME) {
                place.consume();
                executing++;
            }
            place.close();
            assertThatThrownBy(place::consume).isInstanceOf(IllegalStateException.class);
        }

        private void reserve(final int duration) throws InterruptedException {
            final var place = admission.reserve(0, duration * TICK, timers, () -> true);
            assertThat(place != null).isEqualTo(remaining() > 0);
            if (place != null) {
                grants.add(new Grant(place, duration == 0 ? Long.MAX_VALUE : tick + duration));
            }
        }

        private long remaining() {
            return limit - executing - awaitingReport - grants.size();
        }

        void checkBalances() {
            assertThat(admission.availablePlaces()).isEqualTo(remaining()).isNotNegative();
            assertThat(admission.reservedCount()).isEqualTo(grants.size());
            assertThat(admission.pendingCompletionCount()).isEqualTo(awaitingReport);
            assertThat(timers.getQueue()).hasSize((int) grants.stream().filter(grant -> grant.until != Long.MAX_VALUE).count());
            for (Grant grant : grants) {
                assertThat(grant.place.isHeld()).isTrue();
            }
        }

        void drainAndStop() {
            admission.beginDraining();
            assertRejected(() -> tryAdmission(admission, false), EXECUTOR_SHUT_DOWN);
            for (Grant grant : grants) {
                assertRejected(grant.place::consume, EXECUTOR_SHUT_DOWN);
            }
            assertThat(admission.reservedCount()).isZero();
            assertThat(timers.getQueue()).isEmpty();
            assertThat(admission.availablePlaces()).isZero();
            while (executing > 0) {
                admission.leftExecutor(() -> { });
                executing--;
            }
            while (awaitingReport > 0) {
                admission.reportingStarted();
                awaitingReport--;
            }
            assertThat(tryAdmission(admission, true)).isTrue();
            admission.leftExecutor(() -> { });
            admission.stop();
            assertRejected(() -> tryAdmission(admission, true), EXECUTOR_SHUT_DOWN);
        }

        @Override public void close() {
            admission.stop();
            timers.shutdownNow();
        }
    }

    private static final class Grant {
        final MailSendAdmission.Place place;
        final long until;

        private Grant(final MailSendAdmission.Place place, final long until) {
            this.place = place;
            this.until = until;
        }
    }
}
