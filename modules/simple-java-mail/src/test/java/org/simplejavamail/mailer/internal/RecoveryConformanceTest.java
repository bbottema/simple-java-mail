package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionSetupException;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** One destination, two callers and an allocation already in flight when an outage is recorded. */
@Timeout(30)
class RecoveryConformanceTest {
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 4);
    private final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
    private final FailoverPolicy policy = FailoverPolicy.builder()
            .withPrimaryRecheckInterval(Duration.ofNanos(10))
            .withPrimaryRecheckBackoff(2, Duration.ofNanos(20))
            .build();
    private final MailSendOperations operations = new MailSendOperations(mock(OperationalConfig.class));
    private final DestinationConnectionObserver observer = new DestinationConnectionObserver(recovery, operations, "relay", true);
    private final PoolConnectionObserver.Attempt background = observer.connectionStarting();
    private ConnectionRecovery.ConnectionRecoveryVisit first;
    private ConnectionRecovery.ConnectionRecoveryVisit second;
    private PoolConnectionObserver.Attempt firstAttempt;
    private PoolConnectionObserver.Attempt secondAttempt;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RecoveryConformanceTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid recovery variant");
        scenario.checkConfiguration(Map.of("claimants", 2, "background", 1), Map.of("Variant", "correct"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        recovery.enableCoordinatedFailover();
        try (var disposal = new Disposal()) {
            for (String input : scenario.inputs) {
                replay.observe(checkpoint(input), apply(input, disposal));
            }
            replay.finish();
        } finally {
            if (first != null) {
                first.close();
            }
            if (second != null) {
                second.close();
            }
            await(operations.shutdown(), "stop observation timers");
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private static String checkpoint(final String input) {
        switch (input) {
            case "outage": return "incident";
            case "due": return "eligible";
            case "claim-a": return "first";
            case "claim-b": return "second";
            case "compete": return "winner";
            case "connected-a": return "first-reply";
            case "connected-b": return "second-reply";
            case "cancel-a": return "released";
            case "recheck-failed": return "failed-visit";
            case "background-connected":
            case "background-failed": return "allocation";
            case "dispose": return "physical-failure";
            case "independent": return "independent";
            case "settle":
            case "cleanup-failed":
            case "cancel-setup": return "settled";
            default: throw new AssertionError(input);
        }
    }

    private String apply(final String input, final Disposal disposal) throws Exception {
        switch (input) {
            case "outage":
                observer.connectionStarting().failed(new ConnectException("relay unavailable"));
                break;
            case "due":
                clock.addAndGet(10);
                break;
            case "claim-a":
                first = recovery.openVisit(policy);
                firstAttempt = attempt(first);
                return firstAttempt == null ? "skipped" : "claimed";
            case "claim-b":
                second = recovery.openVisit(policy);
                secondAttempt = attempt(second);
                return secondAttempt == null ? "skipped" : "claimed";
            case "compete":
                return competingClaims();
            case "independent":
                observer.connectionStarting().connected();
                break;
            case "connected-a":
                firstAttempt.connected();
                break;
            case "connected-b":
                secondAttempt.connected();
                break;
            case "cancel-a":
                first.close();
                break;
            case "recheck-failed":
                firstAttempt.failed(new ConnectException("recheck failed"));
                first.close();
                break;
            case "background-connected":
                background.connected();
                break;
            case "background-failed":
                background.failed(new ConnectException("old failure"));
                break;
            case "dispose":
                disposal.start();
                break;
            case "settle":
            case "cleanup-failed":
            case "cancel-setup":
                disposal.settle(input);
                break;
            default:
                throw new AssertionError(input);
        }
        return eligibility();
    }

    private String competingClaims() throws Exception {
        final var bothReady = new CountDownLatch(2);
        final var callers = Executors.newFixedThreadPool(2);
        try {
            final var a = callers.submit(() -> contend(bothReady));
            final var b = callers.submit(() -> contend(bothReady));
            first = await(a, "first recheck decision");
            second = await(b, "second recheck decision");
            if (first.shouldAttemptConnection() == second.shouldAttemptConnection()) {
                return first.shouldAttemptConnection() ? "both" : "neither";
            }
            return first.shouldAttemptConnection() ? "a" : "b";
        } finally {
            callers.shutdownNow();
            ReplayBarrier.awaitTermination(callers);
        }
    }

    private ConnectionRecovery.ConnectionRecoveryVisit contend(final CountDownLatch bothReady) {
        bothReady.countDown();
        await(bothReady, "both contenders ready");
        return recovery.openVisit(policy);
    }

    private PoolConnectionObserver.Attempt attempt(final ConnectionRecovery.ConnectionRecoveryVisit visit) {
        return visit.shouldAttemptConnection() ? observer.forVisit(visit).connectionStarting() : null;
    }

    // Reading eligibility must never take ownership of a due visit.
    private String eligibility() {
        final var current = recovery.eligibility(policy);
        if (observer.isBackgroundConnectionAllowed()) {
            assertThat(current.permitsSelection()).isTrue();
            return "ready";
        }
        if (current.isReady()) {
            return "due";
        }
        if (!current.maySkip()) {
            return "blocked";
        }
        if (!current.hasDeadline()) {
            return "checking";
        }
        final long remaining = current.remainingDelayNanos();
        assertThat(remaining).isIn(10L, 20L);
        return remaining == 10 ? "cooling" : "backoff";
    }

    /** Hold a pool's final claim reply after the physical connection failed. */
    private final class Disposal implements AutoCloseable {
        private final CountDownLatch physicalFailure = new CountDownLatch(1);
        private final CountDownLatch settlement = new CountDownLatch(1);
        private final ConnectException outage = new ConnectException("connection failed");
        private final IllegalStateException cleanup = new IllegalStateException("disposal failed");
        private final MailSendControl control = new MailSendControl(null, operations.timers());
        private final ExecutorService caller = Executors.newSingleThreadExecutor();
        private Future<ConnectionSetupFailure> result;

        void start() throws Exception {
            final var selected = mock(SelectedPoolTransport.class);
            when(selected.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
            final var session = Session.getInstance(new Properties());
            final var transport = mock(Transport.class);
            when(selected.acquireTransport(any(), any(), any())).thenAnswer(call -> {
                final PoolConnectionObserver physical = call.getArgument(1);
                physical.connectionStarting(transport).failed(outage);
                physicalFailure.countDown();
                await(settlement, "pool disposal");
                throw new PoolConnectionSetupException(outage);
            });
            result = caller.submit(() -> {
                try {
                    AcquiredMailTransport.acquire(session, selected, control, observer, MailSendDiagnosticsRecorder.unobserved());
                    throw new AssertionError("A failed connection became a usable lease");
                } catch (ConnectionSetupFailure failed) {
                    return failed;
                }
            });
            await(physicalFailure, "physical failure before cleanup");
        }

        void settle(final String input) throws Exception {
            if (input.equals("cleanup-failed")) {
                outage.addSuppressed(cleanup);
            } else if (input.equals("cancel-setup")) {
                control.requestCancellation();
            }
            settlement.countDown();
            final var failure = await(result, "settled pool claim");
            assertThat(failure.getCause()).isSameAs(outage);
            if (input.equals("cleanup-failed")) {
                assertThat(failure.getCause().getSuppressed()).containsExactly(cleanup);
            }
        }

        @Override
        public void close() {
            settlement.countDown();
            caller.shutdown();
            ReplayBarrier.awaitTermination(caller);
            control.close();
        }
    }
}
