package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.stream.Stream;

/** The same reviewed schedule must work with a callback provider and a real SMTP exchange. */
@Timeout(40)
class AdmissionConformanceTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(AdmissionConformanceTest.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        switch (scenario.driver) {
            case LISTENER:
                ListenerReplay.run(scenario, false);
                if (scenario.inputs.contains("submit")) {
                    ListenerReplay.run(scenario, true);
                }
                break;
            case FIFO:
                FifoReplay.run(scenario);
                break;
            default:
                throw new AssertionError("Unsupported admission driver " + scenario.driver);
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
