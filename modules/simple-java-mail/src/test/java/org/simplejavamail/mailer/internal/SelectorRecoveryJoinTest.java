package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** The selector and a capacity listener share recovery evidence, but each owns its own wake-up. */
@Timeout(35)
@SuppressWarnings("try")
class SelectorRecoveryJoinTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 500);
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build();
    private final ExecutorService calls = Executors.newSingleThreadExecutor();
    private final Alarm listener = new Alarm();
    private final Alarm selector = new Alarm();
    private final CountDownLatch subscribedAgain = new CountDownLatch(1);
    private final AtomicInteger wakes = new AtomicInteger();
    private final AtomicInteger signals = new AtomicInteger();

    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(SelectorRecoveryJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid configuration");
        require(List.of("wait retire due alarm select claim connect late",
                "wait due retire alarm select claim connect late", "wait retire due signal select claim connect late",
                "wait retire due signal select claim abandon restore late",
                "wait due retire alarm select claim abandon restore late").contains(String.join(" ", scenario.inputs)),
                scenario.id + " unsupported recovery schedule");
        scenario.checkConfiguration(Map.of("members", 2, "watches", 2),
                Map.of("Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        run(scenario.inputs);
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void run(final List<String> inputs) throws Exception {
        final var cluster = pool();
        try (var server = new RecordingSmtpServer();
             var busy = sender(server.port(), cluster, null);
             var other = sender(server.port(), pool(), null);
             var primary = sender(1, cluster, other);
             var control = new MailSendControl(null, selector.timers)) {
            final var occupied = busy.poolModule().acquireTransport(cluster.getClusterKey(), busy.getSession(), true, null);
            try {
                inspect(primary, control, inputs);
                assertThat(server.messages()).isEmpty();
            } finally {
                control.requestCancellation();
                occupied.signalTransportUsed();
            }
        } finally {
            calls.shutdownNow();
            ReplayBarrier.awaitTermination(calls);
        }
    }

    private void inspect(final MailerImpl primary, final MailSendControl control, final List<String> inputs) throws Exception {
        final var observer = primary.connectionObserver();
        final var background = observer.connectionStarting();
        observer.connectionStarting().failed(new ConnectException("outage"));
        clock.addAndGet(100);
        final var stage = observeWakes(primary);
        final var recovery = primary.definition().recovery;
        try (var watch = new PoolCapacityWatch(listener.instrument(primary), signals::incrementAndGet)) {
            final boolean available = watch.refreshAndCheckCapacity();
            final var selection = calls.submit(() -> select(stage, control));
            await(selector.scheduled, "selector subscribed to the incident");
            assertThat(selection).isNotDone();
            assertThat(listener.delay.get()).isEqualTo(policy.getPrimaryRecheckInterval().toNanos() - 100);
            assertThat(selector.delay.get()).isEqualTo(listener.delay.get());

            replay.observe("waiting", available ? "ready" : "busy");
            if (inputs.get(1).equals("retire")) {
                watch.close();
                clock.addAndGet(selector.delay.get());
            } else {
                clock.addAndGet(selector.delay.get());
                watch.close();
            }
            verify(listener.token).cancel(false);
            verify(selector.token, never()).cancel(false);
            replay.observe("subscriptions", watch.refreshAndCheckCapacity() ? "wrong" : "one");
            final int before = signals.get();
            if (inputs.contains("signal")) {
                recovery.signalCapacityChange();
            } else {
                selector.task.get().run();
            }
            replay.observe("wake", wakes.get() == 1 ? "woken" : "missed");
            final var chosen = await(selection, "selection with the other lease still held");
            replay.observe("chosen", chosen == observer ? "primary" : "wrong");
            verify(selector.token).cancel(false);
            recover(stage, control, inputs.contains("abandon"));
            background.failed(new ConnectException("late failure from an older generation"));
            final boolean ready = recovery.allowsBackgroundConnections() && new PoolCapacity().inspect(primary).isAvailable();
            replay.observe("room", ready && signals.get() == before ? "ready" : "wrong");
        }
    }

    private MailerImpl observeWakes(final MailerImpl primary) {
        final var stage = selector.instrument(primary);
        final var cluster = primary.getOperationalConfig().getClusterKey();
        final var real = primary.poolModule();
        final var module = mock(BatchModule.class, delegatesTo(real));
        final Runnable signal = real.poolEligibilitySignal(cluster);
        final Runnable observable = () -> {
            wakes.incrementAndGet();
            signal.run();
        };
        doReturn(observable).when(module).poolEligibilitySignal(cluster);

        // The Mailer's onCapacityWait hook runs *before* it registers for recovery.
        // Wait for that registration to return before withdrawing the first visit.
        final var selectionCalls = new AtomicInteger();
        doAnswer(call -> {
            final boolean secondSelection = selectionCalls.incrementAndGet() == 2;
            final Runnable subscribe = call.getArgument(3);
            return real.selectTransportCandidates(cluster, call.getArgument(1), call.getArgument(2), () -> {
                subscribe.run();
                if (secondSelection) {
                    subscribedAgain.countDown();
                }
            }, call.getArgument(4));
        }).when(module).selectTransportCandidates(eq(cluster), any(), any(), any(), anyLong());
        doReturn(module).when(stage).poolModule();
        return stage;
    }

    private PoolConnectionObserver select(final MailerImpl stage, final MailSendControl control) {
        return stage.connectionCandidates(control, new PoolCapacity.Selection(stage, policy, null), null, 0)
                .chosen.getConnectionObserver();
    }

    private void recover(final MailerImpl stage, final MailSendControl control, final boolean abandon) throws Exception {
        final var recovery = stage.definition().recovery;
        final var observer = stage.connectionObserver();
        try (var first = recovery.openVisit(policy);
             var concurrent = recovery.openVisit(policy)) {
            replay.observe("claim", first.shouldAttemptConnection() && !concurrent.shouldAttemptConnection() ? "one" : "wrong");
            assertThat(recovery.allowsBackgroundConnections()).isFalse();
            final var attempt = observer.forVisit(first).connectionStarting();
            if (!abandon) {
                attempt.connected();
                return;
            }

            // The recheck in progress has no new deadline. A second selector needs
            // the owner's withdrawal signal, even though the listener has detached.
            final var second = calls.submit(() -> select(stage, control));
            await(subscribedAgain, "second selector subscribed to the owner");
            assertThat(second).isNotDone();
            first.close();
            replay.observe("withdrawal", wakes.get() == 2 ? "woken" : "missed");
            assertThat(await(second, "abandoned recheck became selectable")).isSameAs(observer);
            try (var successor = recovery.openVisit(policy)) {
                assertThat(successor.shouldAttemptConnection()).isTrue();
                attempt.connected();
                replay.observe("successor", recovery.allowsBackgroundConnections() ? "wrong" : "one");
                observer.forVisit(successor).connectionStarting().connected();
            }
        }
    }

    // The test supplies the clock and decides when the timers fire. Both selectors use the real clustered pool
    // and both inspections see the very same registered destination instances.
    private static final class Alarm {
        private final ScheduledThreadPoolExecutor timers = mock(ScheduledThreadPoolExecutor.class);
        private final ScheduledFuture<?> token = mock(ScheduledFuture.class);
        private final CountDownLatch scheduled = new CountDownLatch(1);
        private final AtomicLong delay = new AtomicLong();
        private final AtomicReference<Runnable> task = new AtomicReference<>();

        private MailerImpl instrument(final MailerImpl primary) {
            when(timers.schedule(any(Runnable.class), anyLong(), eq(NANOSECONDS))).thenAnswer(call -> {
                task.set(call.getArgument(0));
                delay.set(call.getArgument(1));
                scheduled.countDown();
                return token;
            });
            final var stage = spy(primary);
            final var operations = spy(primary.operations());
            doReturn(timers).when(operations).timers();
            doReturn(operations).when(stage).operations();
            return stage;
        }
    }

    private ConnectionPoolConfig pool() {
        return ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0)
                .withMaxSize(1).withClaimTimeout(Duration.ofSeconds(15)).build();
    }

    private MailerImpl sender(final int port, final ConnectionPoolConfig cluster, final MailerImpl failover) {
        final var builder = new MailerRegularBuilderImpl(mail.getConfig(), runtime)
                .withSMTPServer("localhost", port)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionPoolConfig(cluster);
        if (failover != null) {
            builder.withFailoverMailer(failover, policy);
        }
        return (MailerImpl) builder.buildMailer();
    }
}
