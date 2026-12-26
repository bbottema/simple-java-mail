package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** The alarm and rotation schedules use the same dispatcher fixture as the independent progress checks. */
@Timeout(20)
class ListenerContinuityTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ListenerContinuityTest.class);
    }

    static void validateRotation(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        final boolean paused = scenario.inputs.contains("add-paused");
        final String addition = paused ? "add-paused" : "add-active";
        require("none".equals(cycle) && scenario.variant.equals("correct")
                && scenario.inputs.equals(List.of("hold", "visit", addition, "visit", "retire", "return", "offer")),
                scenario.id + " invalid replacement schedule");
        scenario.checkConfiguration(Map.of("listeners", 4, "places", 1), Map.of("Fault", "none", "Paused", paused), constants);
    }

    static void validateAlarm(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require("none".equals(cycle) && scenario.variant.equals("correct")
                && List.of("due resume drain", "due timer resume drain").contains(String.join(" ", scenario.inputs)),
                scenario.id + " invalid timer schedule");
        scenario.checkConfiguration(Map.of("listeners", 2), Map.of("Fault", "none", "Later", false, "Empty", false), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var dispatcher = new ListenerProgressTest();
        final var replay = scenario.replay();
        if (scenario.driver == ExecutionDriver.LISTENER_ALARM) {
            dispatcher.checkAlarm(false, scenario.inputs.contains("timer"), replay);
        } else {
            dispatcher.checkSuccessor(scenario.inputs.contains("add-paused"), true, replay);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
