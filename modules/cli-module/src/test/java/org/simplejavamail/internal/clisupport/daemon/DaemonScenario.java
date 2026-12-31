package org.simplejavamail.internal.clisupport.daemon;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import testutil.execution.ReplayFixture;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/** Only the local drivers know which actors, inputs and model bounds Java can reproduce. */
final class DaemonScenario extends ReplayFixture {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private DaemonScenario(final String id, final Object parsed) {
        super(id, parsed);
        // Joining input names to check their order must never turn one action into two.
        require(inputs.stream().allMatch(action -> action.matches("[a-z][a-z0-9-]*")), id + " invalid daemon action");
        final JsonNode settings = JSON.valueToTree(constants);
        switch (driverName) {
            case "daemon-admission" -> {
                validateMapping("DaemonAdmission", DaemonAdmissionReplayTest.class,
                        List.of("original", "duplicate", "other", "control"));
                DaemonAdmissionReplayTest.validate(this, cycle, settings);
            }
            case "daemon-registry" -> {
                validateMapping("DaemonMailerRegistry", DaemonMailerRegistryReplayTest.class,
                        List.of("command", "registry", "shutdown"));
                DaemonMailerRegistryReplayTest.validate(this, cycle, settings);
            }
            case "daemon-shutdown" -> {
                validateMapping("DaemonShutdown", DaemonShutdownReplayTest.class,
                        List.of("command", "observer", "control", "cleanup"));
                DaemonShutdownReplayTest.validate(this, cycle, settings);
            }
            default -> throw new IllegalArgumentException("Unknown daemon replay driver " + driverName);
        }
    }

    static Stream<DaemonScenario> select(final Class<?> suite) throws IOException {
        return select(suite, JSON.readValue(resource("manifest"), Object.class), DaemonScenario::load);
    }

    static DaemonScenario load(final String id) throws IOException {
        return parse(id, resource(id));
    }

    static String resource(final String id) throws IOException {
        return resource("daemon-execution", id);
    }

    static DaemonScenario parse(final String id, final String text) throws IOException {
        return new DaemonScenario(id, JSON.readValue(text, Object.class));
    }

    void checkConfiguration(final Map<String, Integer> limits, final Map<String, Object> expected, final JsonNode actual) {
        checkBounds(limits);
        require(actual.equals(JSON.valueToTree(expected)), id + " inconsistent or unsafe model constants");
    }
}
