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

/** Check what happens to the second email when the batch reconsiders its route. */
@Timeout(30)
class RetainedPoolJoinTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetainedPoolJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid retained route");
        scenario.checkConfiguration(Map.of("emails", 2, "places", 1), Map.of("Variant", "correct", "Fault", "none"), constants);
        require(List.of("ready compete keep", "busy refuse stop", "middle deny discard", "middle adopt late",
                        "busy checked-a refuse-a check-b settle", "busy checked-a refuse-b check-b settle")
                        .contains(String.join(" ", scenario.inputs)),
                scenario.id + " invalid race");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        if (scenario.inputs.contains("checked-a")) {
            final var event = scenario.inputs.contains("refuse-a")
                    ? RetainedPoolReplay.Refusal.A_DURING_B : RetainedPoolReplay.Refusal.B_DURING_B;
            new RetainedPoolReplay().checkBusyRoute(event, replay);
        } else if (scenario.inputs.contains("middle")) {
            new RetainedPoolReplay().returnToMiddle(replay, scenario.inputs.contains("late"));
        } else if (scenario.inputs.contains("refuse")) {
            new RetainedPoolReplay().busyPrimary(false, false, replay);
        } else {
            new RetainedPoolReplay().loseSelection(replay);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
