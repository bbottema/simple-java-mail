package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.internal.batchsupport.BatchSupport;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** One injected clock advances separately for pool work and time spent regaining allowance. */
class PoolTimeTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(PoolTimeTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid pool timing variant");
        scenario.checkConfiguration(Map.of("pool", 3, "deadline", 5), Map.of("Fault", "none"), constants);
        require(List.of("miss wait borrow", "miss wait miss wait borrow", "miss delayed borrow measure")
                        .contains(String.join(" ", scenario.inputs)),
                scenario.id + " unsupported misses");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final long onMiss = checkElapsedTime(scenario, false);
        final long onWait = checkElapsedTime(scenario, true);
        final long misses = scenario.inputs.stream().filter("miss"::equals).count();
        assertThat(new long[]{onMiss, onWait}).as("time inside awaitCapacity")
                .containsExactlyInAnyOrder(0L, SECONDS.toNanos(misses));
        scenario.report(2);
    }

    private long checkElapsedTime(final ExecutionScenario scenario, final boolean tickDuringWait) throws Exception {
        final var session = mock(Session.class);
        when(session.getProperties()).thenReturn(new Properties());
        final var settings = mock(OperationalConfig.class);
        when(settings.getConnectionPoolMaxSize()).thenReturn(1);
        when(settings.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofSeconds(3));
        when(settings.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMinutes(1));
        when(settings.getConnectionPoolExpireAfterCreation()).thenReturn(null);
        when(settings.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
        final var pools = new BatchSupport();
        final var group = UUID.randomUUID();
        pools.registerToCluster(settings, group, session, mock(SendingAllowance.class));
        try {
            final var selected = pools.selectTransport(group, session, true, null);
            return replayMisses(scenario, tickDuringWait, selected);
        } finally {
            pools.shutdownConnectionPools(session).get(5, SECONDS);
        }
    }

    private static String remainingSeconds(final SelectedPoolTransport.BorrowingBudget budget) {
        return Long.toString(Duration.ofNanos(budget.remainingNanos()).getSeconds());
    }

    private long replayMisses(final ExecutionScenario scenario, final boolean tickDuringWait, final SelectedPoolTransport selected)
            throws Exception {
        final var replay = scenario.replay();
        final var actions = new ArrayDeque<>(scenario.inputs);
        final var clock = new AtomicLong();
        final var waiting = new AtomicLong();
        final var pool = mock(SelectedPoolTransport.class, delegatesTo(selected));
        final var lease = mock(LifecycleDelegatingTransport.class);
        final var turn = mock(SendingAllowance.Reservation.class);
        final var transport = mock(Transport.class);
        when(lease.getTransport()).thenReturn(transport);
        final var pending = new AtomicReference<SendingAllowance.PoolWait>();
        final var activeBudget = new AtomicReference<SelectedPoolTransport.BorrowingBudget>();
        doAnswer(call -> {
            pending.set(call.getArgument(0));
            return null;
        }).when(turn).yieldForPool(any());
        doAnswer(call -> {
            final SelectedPoolTransport.BorrowingBudget budget = call.getArgument(2);
            final boolean borrow = actions.remove().equals("borrow");
            replay.observe(borrow ? "borrowed" : "missed", remainingSeconds(budget));
            if (borrow) {
                return lease;
            }
            if (!tickDuringWait) {
                clock.addAndGet(SECONDS.toNanos(1));
            }
            return null;
        }).when(pool).tryAcquireTransport(any(), any(), any());
        doAnswer(call -> {
            activeBudget.set(call.getArgument(1));
            final long start = clock.get();
            if (tickDuringWait) {
                clock.addAndGet(SECONDS.toNanos(1));
            }
            waiting.addAndGet(clock.get() - start);
            return null;
        }).when(pool).awaitCapacity(any(), any(), any());
        doAnswer(call -> {
            final String action = actions.remove();
            assertThat(action).isIn("wait", "delayed");
            final var wait = pending.getAndSet(null);
            assertThat(wait.tryRejoin()).isTrue();
            call.<Runnable>getArgument(1).run();
            clock.addAndGet(SECONDS.toNanos(1));
            wait.rateGranted();
            if (action.equals("delayed")) {
                clock.addAndGet(SECONDS.toNanos(1));
            }
            replay.observe("resumed", remainingSeconds(activeBudget.getAndSet(null)));
            return true;
        }).when(turn).resumeAfterPool(any(), any());

        final var diagnostics = new MailSendDiagnosticsRecorder(clock::get);
        diagnostics.startConnectionAcquisition();
        diagnostics.beginConnectionStep("relay", "localhost", 25);
        try (var control = new MailSendControl(null, mock(ScheduledExecutorService.class));
             var acquired = new PoolAllowanceHandoff(pool, control, diagnostics, clock::get).borrow(PoolConnectionObserver.NONE, turn)) {
            diagnostics.connectionAcquired(acquired.getTransport());
        }
        final var report = diagnostics.finish(true);
        final Duration rate = report.getRateLimitWait().getElapsed();
        final Duration acquisition = report.getConnectionAcquisition().getElapsed();
        if ("measure".equals(actions.peek())) {
            actions.remove();
            replay.observe("timing", rate.getSeconds() + "/" + acquisition.getSeconds());
            assertThat(rate.getNano()).isZero();
            assertThat(acquisition.getNano()).isZero();
        } else {
            assertThat(rate).isEqualTo(Duration.ofSeconds(scenario.inputs.size() / 2));
            assertThat(acquisition).isEqualTo(rate);
        }
        assertThat(report.getConnectionHistory()).singleElement().satisfies(step -> assertThat(step.getElapsed()).isEqualTo(acquisition));
        assertThat(report.getElapsed()).isEqualTo(rate.plus(acquisition));
        verify(lease).signalTransportUsed();
        assertThat(actions).isEmpty();
        replay.finish();
        return waiting.get();
    }
}
