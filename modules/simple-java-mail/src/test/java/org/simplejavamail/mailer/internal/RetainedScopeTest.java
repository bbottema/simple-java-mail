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

/** Exercise the interval between a completed first send and the next application request. */
@Timeout(25)
class RetainedScopeTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetainedScopeTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && supports(scenario.variant, String.join(" ", scenario.inputs)),
                scenario.id + " unsupported retained scope");
        scenario.checkConfiguration(Map.of("emails", 2), Map.of("Variant", "correct"), constants);
    }

    private static boolean supports(final String variant, final String schedule) {
        switch (variant) {
            case "pinned":
                return schedule.equals("open first recover drain next finish");
            case "chain":
                return List.of("batch first recover next finish",
                        "batch first drain next finish",
                        "batch first unavailable drain next finish",
                        "batch first recover drain next finish",
                        "batch first recover during next finish",
                        "batch first recover self-close next finish",
                        "batch first recover fail-release next finish").contains(schedule);
            case "cluster":
                return List.of("batch first busy-a next finish",
                        "batch first deny-b next finish",
                        "batch first replace-b next finish").contains(schedule);
            default:
                return false;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        new RetainedScopeReplay(scenario.inputs, scenario.variant.equals("cluster"), replay::observe).run();
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
