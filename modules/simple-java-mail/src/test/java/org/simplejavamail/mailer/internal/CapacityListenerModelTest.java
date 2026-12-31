package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.ConfigLoaderTestHelper;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.PullResult.CONTINUE;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;

/** ADRs 0045 and 0047. Compare demand rules, controlled grant schedules and public outbox turns at separate boundaries. */
@Timeout(15)
class CapacityListenerModelTest {
    private static final int PLACES = 3;
    private static final int STEPS = 120;

    private enum Event { REJECTED, POOL_CHECK_FAILED, EMPTY, ADMISSION_RETURNED, POOL_CHANGED, RESUME, WAKE }

    @Test
    void eachCallbackSelectsOneModeAndOnlyItsRequiredResources() throws Exception {
        try (Mailer owner = offlineMailer()) {
            final var capacity = owner.capacity();
            final var listeners = List.of(
                    capacity.listener().onAsyncCapacity(() -> { }),
                    capacity.listener().onPoolCapacity(() -> { }),
                    capacity.listener().onAdmissionGranted(grant -> CONTINUE),
                    capacity.listener().onAdmissionGrantedWhenPoolHasRoom(grant -> CONTINUE));
            final var modes = listeners.stream().map(CapacityHandler::from).map(CapacityHandler::mode);
            assertThat(modes).containsExactly(CapacityHandler.Mode.ASYNC_CAPACITY, CapacityHandler.Mode.POOL_CAPACITY,
                    CapacityHandler.Mode.ADMISSION_GRANT, CapacityHandler.Mode.ADMISSION_GRANT_WHEN_POOL_HAS_ROOM);

            assertThat(CapacityHandler.Mode.values()).filteredOn(CapacityHandler.Mode::needsPool)
                    .containsExactlyInAnyOrder(CapacityHandler.Mode.POOL_CAPACITY, CapacityHandler.Mode.ADMISSION_GRANT_WHEN_POOL_HAS_ROOM);
            assertThat(CapacityHandler.Mode.values()).filteredOn(CapacityHandler.Mode::needsAdmission)
                    .containsExactlyInAnyOrder(CapacityHandler.Mode.ASYNC_CAPACITY, CapacityHandler.Mode.ADMISSION_GRANT,
                            CapacityHandler.Mode.ADMISSION_GRANT_WHEN_POOL_HAS_ROOM);
            assertThat(CapacityHandler.Mode.values()).filteredOn(CapacityHandler.Mode::isGrant)
                    .containsExactlyInAnyOrder(CapacityHandler.Mode.ADMISSION_GRANT, CapacityHandler.Mode.ADMISSION_GRANT_WHEN_POOL_HAS_ROOM);
        }
    }

    /** Two outstanding offers can finish in either order. Only the right kind of signal can restart work. */
    @Test
    void allSiblingOutcomesAndSignalsRespectTheReasonsForWaiting() throws Exception {
        try (Mailer mailer = offlineMailer()) {
            final var listener = mailer.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(grant -> CONTINUE);
            final var events = Event.values();
            final int depth = 4;
            final int schedules = (int) Math.pow(events.length, depth);
            for (int trace = 0; trace < schedules; trace++) {
                final var handler = CapacityHandler.from(listener);
                final var history = new ArrayList<Event>();
                boolean empty = false;
                boolean missingRoom = false;
                boolean rejected = false;
                int remaining = trace;
                for (int step = 0; step < depth; step++) {
                    final Event event = events[remaining % events.length];
                    remaining /= events.length;
                    history.add(event);
                    switch (event) {
                        case REJECTED:
                            handler.rejected(handler.offered());
                            rejected = true;
                            break;
                        case POOL_CHECK_FAILED:
                            handler.waitForPoolChange();
                            missingRoom = true;
                            break;
                        case EMPTY:
                            handler.waitForWork();
                            empty = true;
                            break;
                        case ADMISSION_RETURNED:
                            handler.capacityChanged(true, false);
                            rejected = false;
                            break;
                        case POOL_CHANGED:
                            handler.capacityChanged(false, true);
                            missingRoom = false;
                            rejected = false;
                            break;
                        case RESUME:
                            handler.resume();
                            missingRoom = false;
                            rejected = false;
                            break;
                        case WAKE:
                            handler.wakeUp();
                            empty = false;
                            missingRoom = false;
                            rejected = false;
                            break;
                    }
                    assertThat(handler.canRequestTurn(1)).as("events %s", history).isEqualTo(!empty && !missingRoom && !rejected);
                    assertThat(handler.canRequestTurn(0)).isFalse();
                }
            }
        }
    }

    private enum Outcome { REJECTED, POOL_LOST, EXPIRED, EMPTY, CHECK_FAILED, CONTINUED }
    private enum Change { ADMISSION, RECOVERY, WAKE, REPLACE, PAUSE_AND_RESUME }

    @Test
    void aRejectionFromAnOlderOfferCannotUndoAQueueWake() throws Exception {
        try (Mailer owner = offlineMailer()) {
            final var capacity = owner.capacity();
            final var listeners = List.of(
                    capacity.listener().onAsyncCapacity(() -> { }),
                    capacity.listener().onPoolCapacity(() -> { }),
                    capacity.listener().onAdmissionGranted(grant -> CONTINUE),
                    capacity.listener().onAdmissionGrantedWhenPoolHasRoom(grant -> CONTINUE));
            for (CapacityListenerBuilder listener : listeners) {
                final var handler = CapacityHandler.from(listener);
                final long offer = handler.offered();
                handler.wakeUp();
                handler.rejected(offer);
                assertThat(handler.canRequestTurn(1)).isTrue();
                handler.rejected(handler.offered());
                handler.capacityChanged(!handler.mode().needsAdmission(), !handler.mode().needsPool());
                assertThat(handler.canRequestTurn(1)).isFalse();
                handler.capacityChanged(handler.mode().needsAdmission(), handler.mode().needsPool());
                assertThat(handler.canRequestTurn(1)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedExecutorHandoffFreesItsSlotAndFencesTheRetainedTask(final boolean error) throws Exception {
        final var tasks = new ArrayDeque<Runnable>();
        final var calls = new AtomicInteger();
        final var fatal = new AssertionError("executor failed before callback entry");
        try (var owner = (MailerImpl) offlineMailer();
             var dispatcher = DispatchReplay.manualDispatcher(owner);
             var registration = (CapacityRegistrationImpl) dispatcher.builder().withParallelism(1).withExecutor(task -> {
                 tasks.add(task);
                 if (tasks.size() == 1) {
                     if (error) {
                         throw fatal;
                     }
                     throw new IllegalStateException("executor unavailable");
                 }
             }).onAdmissionGranted(grant -> {
                 calls.incrementAndGet();
                 return WAIT_FOR_WORK;
             }).register()) {
            final var first = DispatchReplay.offer(registration, 0, 0);
            if (error) {
                assertThatThrownBy(first::run).isSameAs(fatal);
            } else {
                first.run();
            }
            assertThat(DispatchReplay.offer(registration, 0, 0)).isNull();
            registration.wakeUp();
            final var next = DispatchReplay.offer(registration, 0, 0);
            assertThat(next).as("the rejected task must release the only callback slot").isNotNull();
            next.run();

            // The executor kept the rejected task. Run it while its successor holds the callback slot.
            assertThat(tasks).hasSize(2);
            tasks.removeFirst().run();
            assertThat(calls).hasValue(0);
            tasks.removeFirst().run();
            assertThat(calls).hasValue(1);
            assertThat(owner.requireAdmission().availablePlaces()).isEqualTo(PLACES);
        }
    }

    /** The driver chooses callback order and the clock. The real registration, invocation and gate decide each turn. */
    @Test
    void everyPairOfGrantEndingsSeesTheRightNextOpening() throws Exception {
        try (Mailer owner = offlineMailer()) {
            final var driver = new GrantDriver((MailerImpl) owner);
            for (Outcome first : Outcome.values()) {
                for (Outcome second : Outcome.values()) {
                    for (Change change : Change.values()) {
                        driver.check(first, second, change);
                    }
                }
            }
        }
    }

    private static final class GrantDriver {
        private static final long LIFETIME = SECONDS.toNanos(120);
        private final AtomicLong now = new AtomicLong();
        private final MailSendAdmission gate = new MailSendAdmission(2, 0, MailSendRejectedException::new, now::get);
        private final CapacityDispatcher dispatcher;
        private final CapacityListenerBuilder options;
        private final AtomicBoolean room = new AtomicBoolean(true);
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        private Outcome outcome;
        private int reads;

        GrantDriver(final MailerImpl owner) {
            final var mailer = spy(owner);
            doReturn(gate).when(mailer).requireAdmission();
            doReturn(true).when(mailer).supportsPoolCapacity();
            final var pool = mock(Mailer.Capacity.class);
            doReturn(pool).when(mailer).capacity();
            when(pool.hasPoolCapacity()).thenAnswer(call -> checkAtEntry());
            final var check = mock(CapacityDispatcher.PoolCheck.class);
            dispatcher = DispatchReplay.manualDispatcher(mailer);
            doReturn(check).when(dispatcher).requestPoolCheck();
            when(check.answer()).thenAnswer(call -> room.get()
                    ? CapacityDispatcher.PoolAnswer.AVAILABLE : CapacityDispatcher.PoolAnswer.UNAVAILABLE);
            options = owner.capacity().listener().withParallelism(2).withGrantExpiry(Duration.ofNanos(LIFETIME))
                    .withExecutor(task -> {
                        if (outcome == Outcome.REJECTED) {
                            throw new RejectedExecutionException("No callback worker");
                        }
                        tasks.add(task);
                    })
                    .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                        assertThat(gate.reservedCount()).isOne();
                        reads++;
                        return outcome == Outcome.EMPTY ? WAIT_FOR_WORK : CONTINUE;
                    });
        }

        private boolean checkAtEntry() {
            if (outcome == Outcome.CHECK_FAILED) {
                throw new IllegalStateException("Pool temporarily unreadable");
            }
            if (outcome == Outcome.EXPIRED) {
                now.addAndGet(LIFETIME);
            }
            room.set(outcome != Outcome.POOL_LOST);
            return room.get();
        }

        void check(final Outcome first, final Outcome second, final Change change) {
            final var trace = List.of(first, second, change);
            reads = 0;
            room.set(true);
            try (var registration = register()) {
                final Runnable one = DispatchReplay.offer(registration, 0, 0);
                final Runnable two = DispatchReplay.offer(registration, 0, 0);
                run(one, first);
                run(two, second);
                final boolean parked = waitsForWork(first) || waitsForWork(second);
                final int expectedReads = readsFor(first) + (waitsForWork(first) ? 0 : readsFor(second));
                assertThat(reads).as("entries in %s", trace).isEqualTo(expectedReads);
                assertThat(gate.availablePlaces()).as("places after %s", trace).isEqualTo(2);
                room.set(true);
                if (change == Change.PAUSE_AND_RESUME) {
                    registration.pause();
                    registration.wakeUp();
                    assertThat(DispatchReplay.offer(registration, 1, 1)).isNull();
                    registration.resume();
                    run(DispatchReplay.offer(registration, 1, 1), Outcome.EMPTY);
                } else if (change == Change.REPLACE) {
                    final Runnable stale = DispatchReplay.offer(registration, 1, 1);
                    registration.close();
                    if (stale != null) {
                        run(stale, Outcome.CONTINUED);
                    }
                    assertThat(reads).as("stale registration %s", trace).isEqualTo(expectedReads);
                    try (var replacement = register()) {
                        run(DispatchReplay.offer(replacement, 1, 1), Outcome.EMPTY);
                    }
                } else {
                    if (change == Change.WAKE) {
                        registration.wakeUp();
                    }
                    final boolean poolFailure = first == Outcome.CHECK_FAILED || second == Outcome.CHECK_FAILED;
                    final boolean ready = change == Change.WAKE || !parked && (change == Change.RECOVERY || !poolFailure);
                    final Runnable next = DispatchReplay.offer(registration, 1, change == Change.RECOVERY ? 1 : 0);
                    assertThat(next != null).as("progress in %s", trace).isEqualTo(ready);
                    if (next != null) {
                        run(next, Outcome.EMPTY);
                    } else {
                        registration.wakeUp();
                        run(DispatchReplay.offer(registration, 2, 1), Outcome.EMPTY);
                    }
                }
                assertThat(reads).as("one new reader in %s", trace).isEqualTo(expectedReads + 1);
                assertThat(gate.availablePlaces()).isEqualTo(2);
            }
        }

        private CapacityRegistrationImpl register() {
            return new CapacityRegistrationImpl(dispatcher, options, false);
        }

        private void run(final Runnable offered, final Outcome result) {
            outcome = result;
            offered.run();
            while (!tasks.isEmpty()) {
                tasks.removeFirst().run();
            }
        }

        private static boolean waitsForWork(final Outcome result) {
            return result == Outcome.EMPTY || result == Outcome.EXPIRED;
        }

        private static int readsFor(final Outcome result) {
            return result == Outcome.CONTINUED || result == Outcome.EMPTY ? 1 : 0;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void poolRecoveryRestartsAnUnreadOutboxAfterTheFinalCheckFails(final boolean changeDuringCheck) throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var claims = new AtomicInteger();
        final var inspection = new AtomicReference<Runnable>();
        final Thread callbackThread = Thread.currentThread();
        final Runnable inspect = () -> {
            if (Thread.currentThread() == callbackThread) {
                final Runnable check = inspection.getAndSet(null);
                if (check != null) {
                    check.run();
                }
            }
        };
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var pool = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).build();
        try (Mailer mailer = ObservedPool.build(inspect, () -> mail.mailerBuilder().withSMTPServer("localhost", 1).withConnectionPoolConfig(pool)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build()).buildMailer())) {
            final var listener = mailer.capacity().listener().withExecutor(tasks::add)
                    .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                        assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                        claims.incrementAndGet();
                        return WAIT_FOR_WORK;
                    });
            try (var registration = listener.register()) {
                final Runnable offered = take(tasks);
                inspection.set(() -> {
                    if (changeDuringCheck) {
                        ((MailerImpl) mailer).definition().recovery.signalCapacityChange();
                    }
                    throw new IllegalStateException("Transient failure inspecting the pool");
                });
                offered.run();
                assertThat(claims).hasValue(0);
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
                if (!changeDuringCheck) {
                    // Giving back our own grant cannot retry a broken lookup. A new member can.
                    assertThat(tasks.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
                    try (var peer = mail.mailerBuilder().withSMTPServer("localhost", 1).withConnectionPoolConfig(pool).buildMailer()) {
                        take(tasks).run();
                    }
                } else {
                    take(tasks).run();
                }
                assertThat(claims).hasValue(1);
                // This time the application actually found the queue empty. Only its wake can restart dispatch.
                ((MailerImpl) mailer).definition().recovery.signalCapacityChange();
                assertThat(tasks.poll(150, java.util.concurrent.TimeUnit.MILLISECONDS)).isNull();
                registration.wakeUp();
                take(tasks).run();
                assertThat(claims).hasValue(2);
            }
        }
    }

    @ParameterizedTest(name = "listener seed {0}")
    @ValueSource(longs = {989, 45001, 0x5EED, 0xC0FFEE})
    void everyRoundOffersEachEligibleOutboxOneTurn(final long seed) throws Exception {
        final var trace = new StringBuilder("seed=").append(seed);
        try (Mailer mailer = offlineMailer(); var rounds = new Rounds()) {
            rounds.holdWorkers(mailer);
            final var offers = new ArrayList<String>();
            final var billing = new Outbox(mailer, offers, "billing", 3);
            final var orders = new Outbox(mailer, offers, "orders", 2);
            final var resets = new Outbox(mailer, offers, "resets", 1);
            final var sources = List.of(billing, orders, resets);
            rounds.start(mailer);
            checkRound(rounds, sources, offers, mailer, PLACES);

            final var random = new Random(seed);
            for (int step = 0; step < STEPS; step++) {
                final Outbox source = sources.get(random.nextInt(sources.size()));
                // Leave enough turns after retirement to try waking that registration again.
                // Keep the contention step on Orders so each seed preserves the same sequence of turns.
                final Action action = step == STEPS * 3 / 4 ? Action.CLOSE : source.chooseAction(random, source == orders);
                final int openings = 1 + random.nextInt(PLACES);
                trace.append("\n").append(step).append(" ").append(source.name).append(" ").append(action)
                        .append(" openings=").append(openings);
                source.apply(action);
                checkRound(rounds, sources, offers, mailer, openings);
            }

            for (Outbox source : sources) {
                source.retire();
            }
            checkRound(rounds, sources, offers, mailer, PLACES);
        } catch (AssertionError | RuntimeException failure) {
            throw new AssertionError(trace.toString(), failure);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anOlderEmptyReadCannotCancelTheWorkOfferedAfterAWake(final boolean waitForPool) throws Exception {
        final var tasks = new LinkedBlockingQueue<Runnable>();
        final var entered = new Semaphore(0);
        final var finish = new Semaphore(0);
        final var calls = new AtomicInteger();
        final Function<AdmissionGrant, PullResult> read = grant -> {
            final int turn = calls.incrementAndGet();
            if (turn == 1 || turn == 3) {
                entered.release();
                finish.acquireUninterruptibly();
            }
            return WAIT_FOR_WORK;
        };
        try (Mailer mailer = waitForPool ? pooledMailer() : offlineMailer()) {
            final var listener = mailer.capacity().listener().withParallelism(2).withExecutor(tasks::add);
            if (waitForPool) {
                listener.onAdmissionGrantedWhenPoolHasRoom(read);
            } else {
                listener.onAdmissionGranted(read);
            }
            try (var registration = listener.register()) {
                final var older = CompletableFuture.runAsync(take(tasks));
                assertThat(entered.tryAcquire(5, SECONDS)).isTrue();
                take(tasks).run(); // The second reader finds no work while the first is still looking.
                registration.pause();
                registration.wakeUp();
                registration.resume();
                final Runnable fresh = take(tasks);
                finish.release();
                older.get(5, SECONDS);

                // The old empty result must neither withdraw the fresh turn nor prevent filling both places.
                final Runnable queued = take(tasks);
                final var active = CompletableFuture.runAsync(fresh);
                assertThat(entered.tryAcquire(5, SECONDS)).isTrue();
                final var drained = registration.closeAsync();
                assertThat(drained).isNotDone();
                finish.release();
                drained.get(5, SECONDS);
                active.get(5, SECONDS);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                queued.run();
                assertThat(calls).hasValue(3);
            } finally {
                finish.release(2);
            }
        }
    }

    private static Runnable take(final LinkedBlockingQueue<Runnable> tasks) throws InterruptedException {
        final var task = tasks.poll(5, SECONDS);
        assertThat(task).as("next turn offered to the application").isNotNull();
        return task;
    }

    private static Mailer offlineMailer() {
        return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
                .withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(PLACES - 1).build())
                .buildMailer();
    }

    private static Mailer pooledMailer() {
        return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
                .withSMTPServer("localhost", 1)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(PLACES - 1).build())
                .buildMailer();
    }

    private static void checkRound(final Rounds rounds, final List<Outbox> sources, final List<String> offers,
            final Mailer mailer, final int openings) throws InterruptedException {
        final List<String> expected = new ArrayList<>();
        for (Outbox source : sources) {
            if (source.expectsTurn(openings)) {
                expected.add(source.name);
            }
        }
        // Other callers can reserve up to two places. The notification ending each round needs at least one.
        final var reservation = mailer.async().sendReservation();
        try (var first = openings < PLACES ? reservation.reserveIfAvailable().orElseThrow() : null;
             var second = openings < PLACES - 1 ? reservation.reserveIfAvailable().orElseThrow() : null) {
            rounds.advance();
            assertThat(offers).as("offers before the next notification").containsExactlyElementsOf(expected);
            offers.clear();
        }
        assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
    }

    private enum Action { WAKE, PAUSE, RESUME, OPENING, JOB, EMPTY, WAKE_DURING_READ, LAST_PLACE, CLOSE }

    /** The application can leave a task on its executor after SJM has withdrawn it. Always run the oldest task first. */
    private static final class Outbox {
        private final Mailer mailer;
        private final String name;
        private final int readers;
        private final CapacityRegistration registration;
        private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
        private boolean awake = true;
        private boolean paused;
        private boolean closed;
        private int withdrawn;
        private int calls;
        private Action reading;

        Outbox(final Mailer mailer, final List<String> offers, final String name, final int readers) {
            this.mailer = mailer;
            this.name = name;
            this.readers = readers;
            final var listener = mailer.capacity().listener().withParallelism(readers).withExecutor(task -> {
                offers.add(name);
                tasks.addLast(task);
            });
            registration = listener.onAdmissionGranted(this::read).register();
        }

        boolean expectsTurn(final int openings) {
            // Withdrawn tasks still occupy a reader, but no longer compete for admission.
            return awake && !paused && !closed && tasks.size() < readers && tasks.size() - withdrawn < openings;
        }

        Action chooseAction(final Random random, final boolean competeForLastPlace) {
            final var choices = new ArrayList<>(List.of(Action.WAKE, Action.OPENING, paused ? Action.RESUME : Action.PAUSE));
            if (!tasks.isEmpty()) {
                choices.addAll(List.of(Action.JOB, Action.EMPTY, Action.WAKE_DURING_READ));
                if (competeForLastPlace) {
                    choices.add(Action.LAST_PLACE);
                }
            }
            return choices.get(random.nextInt(choices.size()));
        }

        void apply(final Action action) {
            switch (action) {
                case WAKE:
                    registration.wakeUp();
                    awake = true;
                    break;
                case PAUSE:
                    registration.pause();
                    paused = true;
                    withdrawn = tasks.size();
                    break;
                case RESUME:
                    registration.resume();
                    paused = false;
                    break;
                case OPENING:
                    reserve().close();
                    break;
                case CLOSE:
                    registration.close();
                    closed = true;
                    withdrawn = tasks.size();
                    break;
                default:
                    runOldest(action);
            }
        }

        private void runOldest(final Action action) {
            final boolean stale = withdrawn > 0;
            final int before = calls;
            reading = action;
            final Runnable task = tasks.removeFirst();
            if (action == Action.LAST_PLACE) {
                // Two competing callers arrived while this job was waiting on its callback executor.
                try (var first = reserve(); var second = reserve()) {
                    task.run();
                }
            } else {
                task.run();
            }
            assertThat(calls - before).as("%s handler entries", name).isEqualTo(stale ? 0 : 1);
            if (stale) {
                withdrawn--;
            } else if (action == Action.EMPTY) {
                awake = false;
                withdrawn = tasks.size();
            }
        }

        private SendReservation reserve() {
            return mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
        }

        private PullResult read(final AdmissionGrant grant) {
            calls++;
            assertThat(grant).isNotNull();
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isEqualTo(reading == Action.LAST_PLACE ? PLACES : 1);
            if (reading == Action.WAKE_DURING_READ) {
                registration.wakeUp();
            }
            return reading == Action.JOB || reading == Action.LAST_PLACE ? CONTINUE : WAIT_FOR_WORK;
        }

        void retire() {
            apply(Action.CLOSE);
            assertThat(registration.closeAsync()).isCompleted();
            registration.resume();
            registration.wakeUp();
            while (!tasks.isEmpty()) {
                runOldest(Action.JOB);
            }
        }
    }

    /**
     * Leave just one worker to hand offers to the application. A general notification at the end of the rotation
     * stops that worker between rounds, so even a round with no offers has a positive synchronization point.
     */
    private static final class Rounds implements AutoCloseable {
        private final Semaphore releaseWorkers = new Semaphore(0);
        private final Semaphore arrived = new Semaphore(0);
        private final Semaphore proceed = new Semaphore(0);
        private CapacityRegistration marker;
        private boolean started;

        void holdWorkers(final Mailer mailer) throws InterruptedException {
            final var busy = new CountDownLatch(CapacityDispatcher.MAX_CALLBACK_WORKERS);
            final var blockers = new ArrayList<CapacityRegistration>();
            for (int i = 0; i < CapacityDispatcher.MAX_CALLBACK_WORKERS; i++) {
                blockers.add(mailer.capacity().listener().onAsyncCapacity(() -> {
                    busy.countDown();
                    releaseWorkers.acquireUninterruptibly();
                }).register());
            }
            assertThat(busy.await(5, SECONDS)).as("all workers at the starting line").isTrue();
            blockers.forEach(CapacityRegistration::close);
        }

        void start(final Mailer mailer) {
            marker = mailer.capacity().listener().onAsyncCapacity(() -> {
                arrived.release();
                proceed.acquireUninterruptibly();
            }).register();
        }

        void advance() throws InterruptedException {
            if (started) {
                marker.wakeUp();
                proceed.release();
            } else {
                releaseWorkers.release();
                started = true;
            }
            assertThat(arrived.tryAcquire(5, SECONDS)).as("end of dispatch round").isTrue();
        }

        @Override
        public void close() {
            if (marker != null) {
                marker.close();
            }
            proceed.release();
            releaseWorkers.release(CapacityDispatcher.MAX_CALLBACK_WORKERS);
        }
    }
}
