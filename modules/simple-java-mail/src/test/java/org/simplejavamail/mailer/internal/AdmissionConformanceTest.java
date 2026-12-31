package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.Arrays;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ListenerReplay.Provider;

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
                final var first = ListenerReplay.run(scenario, false);
                if (scenario.inputs.contains("submit")) {
                    final var second = ListenerReplay.run(scenario, true);
                    assertThat(Arrays.asList(first, second)).containsExactlyInAnyOrder(Provider.CUSTOM, Provider.SMTP);
                }
                break;
            case FIFO:
                FifoReplay.run(scenario);
                break;
            default:
                throw new AssertionError("Unsupported admission driver " + scenario.driver);
        }
        final int providers = scenario.inputs.contains("submit") ? 2 : 1;
        final int orders = scenario.inputs.contains("race-return") ? 2 : 1;
        scenario.report(providers * orders);
    }
}
