package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Stream;

import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** Exercise waits for room and for the allocator, before and after the borrower receives a connection. */
@Timeout(30)
class PooledDiagnosticReplayTest {
    private static final Map<String, String> ORDERS = Map.of(
            "own", "open request return later",
            "busy", "open compete request return health later",
            "reserved", "reserve setup compete request handoff return health later",
            "allocator", "reserve setup compete request handoff return health later");

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(PooledDiagnosticReplayTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("stutter") && String.join(" ", scenario.inputs).equals(ORDERS.get(scenario.variant)),
                scenario.id + " unexpected pooled diagnostic schedule");
        scenario.checkConfiguration(Map.of("connections", capacity(scenario)), Map.of("Arrangement", "self", "CloseMode", "wait",
                "OtherWork", false, "Fault", "none", "Mode", scenario.variant, "Rule", "guard"), constants);
    }

    private static int capacity(final ExecutionScenario scenario) {
        return scenario.variant.equals("allocator") ? 2 : 1;
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        if (scenario.inputs.contains("setup")) {
            PoolSetupDiagnostics.check(capacity(scenario), replay);
        } else {
            PooledDiagnosticTest.checkWhileBorrowing(scenario.inputs.contains("compete"), replay);
        }
        replay.finish();
        scenario.report();
    }
}
