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

/** One single-message send, including the pool decisions that can change while its first connection opens. */
@Timeout(40)
class RoutingConformanceTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RoutingConformanceTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        final String variant = scenario.variant;
        final boolean pair = variant.equals("pair") || variant.equals("selected");
        require((scenario.driver == ExecutionDriver.ROUTE_PAIR) == pair, scenario.id + " inconsistent participant count");
        final int members = pair || variant.equals("late") ? 2 : 3;
        final int wait = scenario.bound("waitSeconds");
        require(cycle.equals("none") && supports(variant, wait, scenario.inputs), scenario.id + " unsupported routing schedule");
        scenario.checkConfiguration(Map.of("members", members, "waitSeconds", wait),
                Map.of("Members", members, "Denied", variant.equals("strict"), "WaitBudget", wait == 0 ? 0 : 1,
                        "BRegisteredFirst", variant.equals("selected"), "StaleOrder", false, "ForgetExclusion", false), constants);
    }

    // Reject a schedule that would require an absent member or wait on a barrier that can never be reached.
    private static boolean supports(final String variant, final int wait, final List<String> inputs) {
        final String schedule = String.join(" ", inputs);
        switch (variant) {
            case "cold":
                return wait == 0 && schedule.equals("select occupy-b prepare connect refuse-a complete");
            case "warm":
                return wait == 4 && schedule.equals("select prepare connect occupy-b refuse-a complete");
            case "late":
                return (wait == 0 && schedule.equals("select prepare connect occupy-b join-c refuse-a no-room"))
                        || (wait == 4 && schedule.equals("select prepare connect occupy-b join-c refuse-a cancel complete"));
            case "pair":
                return wait == 4 && schedule.equals("select replace-b prepare connect refuse-a complete");
            case "selected":
                return wait == 4 && schedule.equals("select replace-b prepare retired");
            case "strict":
                return wait == 4 && (schedule.equals("select replace-b prepare connect refuse-a strict")
                        || schedule.equals("inspect replace-b bind prepare connect refuse-a strict"));
            default:
                return false;
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        new RoutingReplay(scenario.variant, scenario.bound("waitSeconds"), scenario.inputs, replay::observe).run();
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
