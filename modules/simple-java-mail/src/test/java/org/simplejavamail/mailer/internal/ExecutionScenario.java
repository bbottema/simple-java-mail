package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import testutil.execution.ReplayFixture;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Stream;

/** Only the local drivers know which actors, inputs and model bounds Java can reproduce. */
final class ExecutionScenario extends ReplayFixture {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    final ExecutionDriver driver;

    private ExecutionScenario(final String id, final Object parsed) {
        super(id, parsed);
        driver = ExecutionDriver.named(driverName);
        validateMapping(driver.model, driver.suite, driver.actors);
        driver.validate(this, cycle, JSON.valueToTree(constants));
    }

    static Stream<ExecutionScenario> select(final Class<?> suite) throws IOException {
        return select(suite, JSON.readValue(resource("manifest"), Object.class), ExecutionScenario::load);
    }

    static ExecutionScenario load(final String id) throws IOException {
        return parse(id, resource(id));
    }

    static String resource(final String id) throws IOException {
        return resource("mail-execution", id);
    }

    static ExecutionScenario parse(final String id, final String text) throws IOException {
        return new ExecutionScenario(id, JSON.readValue(text, Object.class));
    }

    void checkConfiguration(final Map<String, Integer> limits, final Map<String, Object> expected, final JsonNode actual) {
        checkBounds(limits);
        require(actual.equals(JSON.valueToTree(expected)), id + " inconsistent or unsafe model constants");
    }
}
