package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.PullResult.CONTINUE;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Drive a live dispatcher one scheduled pass at a time, including the gaps between visits. */
@Timeout(20)
@SuppressWarnings("try")
class ListenerProgressTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 4);
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final ArrayDeque<Runnable> inspections = new ArrayDeque<>();
    private final List<String> calls = new ArrayList<>();
    private final List<Alarm> alarms = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resumingAnotherSourceCannotEraseADueGrantRefresh(final boolean timerFirst) throws Exception {
        checkAlarm(true, timerFirst, null);
    }

    void checkAlarm(final boolean grant, final boolean timerFirst, final ExecutionScenario.Replay replay) throws Exception {
        try (var fallback = owner(null);
             var primary = owner(fallback);
             var workers = captureInspections();
             var dispatcher = new CapacityDispatcher(withControlledTimers(primary));
             var first = listen(dispatcher, "first", grant);
             var second = listen(dispatcher, "second", grant);
             var empty = grant ? listen(dispatcher, "empty", true) : null) {
            if (empty != null) {
                empty.resume();
                drain();
                assertThat(calls).containsExactly("empty");
            }
            calls.clear();

            primary.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("fixture"));
            first.resume();
            drain();
            assertThat(calls).isEmpty();
            assertThat(alarms).hasSize(1);
            final Alarm original = alarms.get(0);
            assertThat(original.delay).isEqualTo(10);
            clock.addAndGet(10);
            if (replay != null) {
                replay.observe("before", calls.isEmpty() ? "quiet" : "early");
            }
            if (timerFirst) {
                original.deliver();
                drain();
            }
            second.resume();
            drain();
            if (!timerFirst) {
                original.deliver();
                drain();
            }
            if (replay != null) {
                replay.observe("after", calls.containsAll(List.of("first", "second")) ? "both" : "missed");
            }
            assertThat(calls).containsExactlyInAnyOrder("first", "second");
            assertThat(primary.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void theEarlierRefreshSurvivesALaterDeadlineAndALateTimer() throws Exception {
        final UUID cluster = UUID.randomUUID();
        try (var fallback = owner(null);
             var first = owner(fallback, cluster);
             var peer = owner(null, cluster)) {
            first.connectionObserver().connectionStarting().failed(new ConnectException("first"));
            clock.addAndGet(4);
            peer.connectionObserver().connectionStarting().failed(new ConnectException("peer"));

            final var signals = new AtomicInteger();
            try (var watch = new PoolCapacityWatch(withControlledTimers(first), signals::incrementAndGet)) {
                watch.refreshAndCheckCapacity();
                final Alarm earlier = alarms.get(0);
                assertThat(earlier.delay).isEqualTo(6);
                clock.addAndGet(6);
                assertThat(watch.refreshAndCheckCapacity()).isTrue();
                assertThat(signals).as("refresh the previous listeners before the later deadline").hasValue(1);
                // Even a timer already taken by its worker must not publish the same deadline twice.
                earlier.task.run();
                assertThat(signals).hasValue(1);
                final Alarm later = alarms.get(1);
                assertThat(later.delay).isEqualTo(4);
                clock.addAndGet(4);
                later.deliver();
                assertThat(signals).hasValue(2);
            }
        }
    }

    @Test
    void retiringTheLastListenerDiscardsAnUndeliveredAlarm() throws Exception {
        try (var fallback = owner(null);
             var primary = owner(fallback)) {
            primary.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("fixture"));
            final var signals = new AtomicInteger();
            try (var watch = new PoolCapacityWatch(withControlledTimers(primary), signals::incrementAndGet)) {
                assertThat(watch.refreshAndCheckCapacity()).isFalse();
                clock.addAndGet(10);
            }
            alarms.get(0).task.run();
            assertThat(signals).hasValue(0);
        }
    }

    @Test
    void aPoolNotificationCanPassAFullGateWithoutTakingTheNextAdmissionTurn() throws Exception {
        try (var mailer = owner(null);
             var workers = captureInspections();
             var dispatcher = new CapacityDispatcher(mailer);
             var billing = outbox(dispatcher, "Billing", false);
             var previous = outbox(dispatcher, "Previous", false);
             var orders = outbox(dispatcher, "Orders", false);
             var pool = listen(dispatcher, "Pool", false)) {
            inspections.remove().run();
            try (var occupied = mailer.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                pool.resume();
                drain();
                assertThat(calls).containsExactly("Billing", "Pool");
                previous.close();
            }
            inspections.remove().run();
            assertThat(calls).containsExactly("Billing", "Pool", "Orders");
        }
    }

    private CapacityRegistration listen(final CapacityDispatcher dispatcher, final String name, final boolean grant) {
        final var builder = dispatcher.builder();
        if (grant) {
            return builder.onAdmissionGrantedWhenPoolHasRoom(place -> {
                calls.add(name);
                return WAIT_FOR_WORK;
            }).registerPaused();
        }
        return builder.onPoolCapacity(() -> calls.add(name)).registerPaused();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStableThirdSourceCanReceiveOrPassItsTurn(final boolean paused) throws Exception {
        checkSuccessor(paused, false, null);
        assertThat(calls).containsExactly("Billing", paused ? "Orders" : "Previous");
    }

    void checkSuccessor(final boolean paused, final boolean replace, final ExecutionScenario.Replay replay) throws Exception {
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var queue = new ArrayDeque<Runnable>();
        try (var mailer = owner(null);
             var workers = captureInspections();
             var dispatcher = new CapacityDispatcher(mailer);
             var billing = dispatcher.builder().withExecutor(job -> {
                 calls.add("Billing");
                 queue.add(job);
             }).onAdmissionGranted(place -> {
                 entered.countDown();
                 await(release, "return Billing's grant");
                 return CONTINUE;
             }).register();
             var previous = outbox(dispatcher, "Previous", paused);
             var orders = outbox(dispatcher, "Orders", false)) {
            inspections.remove().run();
            final var running = new FutureTask<Void>(queue.remove(), null);
            new Thread(running, "listener-rotation").start();
            try {
                await(entered, "Billing holds the only place");
                if (replay != null) {
                    replay.observe("first", calls.get(0));
                }
                // The scan reaches Previous, then passes Orders before the place comes back.
                assertThat(dispatcher.inspectNext()).isNull();
                try (var replacement = outbox(dispatcher, "Replacement", paused)) {
                    assertThat(dispatcher.inspectNext()).isNull();
                    if (replace) {
                        previous.close();
                    }
                    release.countDown();
                    await(running, "Billing returned the place");
                    if (replay != null) {
                        replay.observe("gate", mailer.capacity().hasAsyncCapacity() ? "free" : "busy");
                    }
                    inspections.remove().run();
                    if (replay != null) {
                        replay.observe("next", calls.size() == 2 ? calls.get(1) : "missing");
                    }
                }
            } finally {
                release.countDown();
                await(running, "drain Billing");
            }
        }
    }

    private CapacityRegistration outbox(final CapacityDispatcher dispatcher, final String name, final boolean paused) {
        final var builder = dispatcher.builder().onAdmissionGranted(place -> {
            calls.add(name);
            return CONTINUE;
        });
        return paused ? builder.registerPaused() : builder.register();
    }

    private MailerImpl owner(final MailerImpl fallback) {
        return owner(fallback, UUID.randomUUID());
    }

    private MailerImpl owner(final MailerImpl fallback, final UUID cluster) {
        final var builder = new MailerRegularBuilderImpl(mail.getConfig(), runtime)
                .withSMTPServer("localhost", 1)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(cluster).withCoreSize(0).withMaxSize(1).build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build());
        if (fallback != null) {
            builder.withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build());
        }
        return (MailerImpl) builder.buildMailer();
    }

    private AutoCloseable captureInspections() {
        return mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                doAnswer(call -> {
                    inspections.addLast(call.getArgument(0));
                    return null;
                }).when(executor).execute(any(Runnable.class)));
    }

    private void drain() {
        for (int i = 0; i < 50 && !inspections.isEmpty(); i++) {
            inspections.remove().run();
        }
        assertThat(inspections).as("dispatcher went idle").isEmpty();
    }

    private MailerImpl withControlledTimers(final MailerImpl primary) {
        final var timers = mock(ScheduledThreadPoolExecutor.class);
        doAnswer(call -> {
            final var alarm = new Alarm(call.getArgument(0), call.getArgument(1));
            alarms.add(alarm);
            return alarm.token;
        }).when(timers).schedule(any(Runnable.class), anyLong(), eq(NANOSECONDS));
        final var operations = spy(primary.operations());
        doReturn(timers).when(operations).timers();
        final var instrumented = spy(primary);
        doReturn(operations).when(instrumented).operations();
        return instrumented;
    }

    private static final class Alarm {
        private final Runnable task;
        private final long delay;
        private final ScheduledFuture<?> token = mock(ScheduledFuture.class);
        private boolean retired;

        Alarm(final Runnable task, final long delay) {
            this.task = task;
            this.delay = delay;
            doAnswer(call -> {
                final boolean active = !retired;
                retired = true;
                return active;
            }).when(token).cancel(false);
        }

        void deliver() {
            if (!retired) {
                retired = true;
                task.run();
            }
        }
    }
}
