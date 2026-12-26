package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.stream.Stream;

@Timeout(20)
class AlarmInstallationConformanceTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(AlarmInstallationConformanceTest.class);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        try (var timer = new AlarmReplay()) {
            timer.run(scenario);
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
