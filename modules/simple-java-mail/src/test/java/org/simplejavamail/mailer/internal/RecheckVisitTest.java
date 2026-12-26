package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.config.FailoverPolicy;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** A visit can try multiple connections. Closing it must only retire its own observations. */
@Timeout(15)
class RecheckVisitTest {
    private final AtomicLong clock = new AtomicLong();
    private final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);
    private final FailoverPolicy policy = FailoverPolicy.builder()
            .withPrimaryConnectionAttempts(2)
            .withPrimaryRecheckInterval(Duration.ofNanos(10))
            .withPrimaryRecheckBackoff(2, Duration.ofNanos(50))
            .build();

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RecheckVisitTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid visit variant");
        scenario.checkConfiguration(Map.of("attempts", 2, "interval", 10), Map.of("Variant", "correct"), constants);
        require(List.of("refuse refuse end due", "refuse cancel independent", "refuse cancel replace late independent")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported recheck");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) {
        final var replay = scenario.replay();
        recovery.observeConnection().recordFailedConnection(outage());
        clock.set(10);
        try (var visit = recovery.openVisit(policy)) {
            assertThat(visit.shouldAttemptConnection()).isTrue();
            final var independent = recovery.observeConnection();
            visit.observeConnection().recordFailedConnection(outage());
            final var second = visit.observeConnection();
            if (scenario.inputs.get(1).equals("refuse")) {
                clock.set(15);
                second.recordFailedConnection(outage());
                visit.close();
                clock.set(34);
                replay.observe("before", state());
                clock.set(35);
                replay.observe("next", state());
            } else {
                visit.close();
                replay.observe("retired", state());
                if (scenario.inputs.contains("replace")) {
                    clock.set(30);
                    try (var replacement = recovery.openVisit(policy)) {
                        assertThat(replacement.shouldAttemptConnection()).isTrue();
                        replay.observe("replacement", state());
                        second.recordSuccessfulConnection();
                        visit.close();
                        replay.observe("late", state());
                        independent.recordSuccessfulConnection();
                        replay.observe("independent", state());
                        assertThat(replacement.observeConnection().recordSuccessfulConnection()).isTrue();
                    }
                } else {
                    independent.recordSuccessfulConnection();
                    replay.observe("independent", state());
                }
            }
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private static ConnectionSetupFailure outage() {
        return new ConnectionSetupFailure(new ConnectException("relay unreachable"));
    }

    private String state() {
        final var view = recovery.eligibility(policy);
        if (view.isReady()) {
            return recovery.allowsBackgroundConnections() ? "ready" : "due";
        }
        return view.hasDeadline() ? "waiting" : "owned";
    }
}
