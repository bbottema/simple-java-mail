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

/** Reproduce the wait in a child JVM so a regression cannot strand the test runner. */
@Timeout(30)
class ProbeCaptureReplayTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ProbeCaptureReplayTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported capture variant");
        require(scenario.inputs.equals(List.of("capture", "acquire", "nested", "return", "verify")),
                scenario.id + " expected both monitors to be held before the nested check");
        scenario.checkConfiguration(Map.of("checks", 2), Map.of("Guard", true), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        ProbeCaptureRace.check(replay);
        replay.finish();
        scenario.report();
    }
}
