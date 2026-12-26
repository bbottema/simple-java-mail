package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toList;

/** A reviewed schedule. The driver receives only inputs. Only the matcher sees permitted histories. */
final class ExecutionScenario {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Set<String> FIELDS = Set.of("version", "id", "model", "variant", "bounds", "constants",
            "source", "guarantee", "driver", "suite", "actors", "cycle", "coverage", "inputs", "checkpoints", "histories");

    final String id;
    final ExecutionDriver driver;
    final String variant;
    private final JsonNode bounds;
    final List<String> inputs;
    private final String guarantee;
    private final List<String> checkpoints;
    private final List<List<String>> histories = new ArrayList<>();

    static Stream<ExecutionScenario> select(final Class<?> suite) throws IOException {
        final String selected = System.getProperty("execution.scenario");
        final List<String> ids = strings(JSON.readTree(resource("manifest")));
        require(new HashSet<>(ids).size() == ids.size(), "duplicate manifest id");
        final List<ExecutionScenario> scenarios = new ArrayList<>();
        for (String id : ids) {
            final var scenario = load(id);
            if (scenario.driver.suite == suite && (selected == null || selected.equals(id))) {
                scenarios.add(scenario);
            }
        }
        require(!scenarios.isEmpty(), "empty selection for " + suite.getSimpleName() + " / " + selected);
        return scenarios.stream();
    }

    static ExecutionScenario load(final String id) throws IOException {
        return parse(id, resource(id));
    }

    static String resource(final String id) throws IOException {
        require(id.matches("[a-z][a-z0-9-]*"), "invalid scenario id");
        try (var stream = ExecutionScenario.class.getResourceAsStream("/mail-execution/" + id + ".json")) {
            if (stream == null) {
                throw new IOException("Missing mail execution fixture " + id);
            }
            return new String(stream.readAllBytes(), UTF_8);
        }
    }

    static ExecutionScenario parse(final String id, final String text) throws IOException {
        return new ExecutionScenario(id, JSON.readTree(text));
    }

    private ExecutionScenario(final String id, final JsonNode document) {
        this.id = id;
        require(document.isObject() && document.size() == FIELDS.size() && FIELDS.stream().allMatch(document::hasNonNull),
                id + " has missing or unrecognized fields");
        require(document.path("version").isInt() && document.path("version").intValue() == 2, id + " requires v2");
        require(id.equals(document.path("id").textValue()), "fixture id mismatch");
        driver = ExecutionDriver.named(label(document.path("driver")));
        variant = label(document.path("variant"));
        bounds = document.path("bounds");
        guarantee = label(document.path("guarantee"));
        inputs = strings(document.path("inputs"));
        checkpoints = strings(document.path("checkpoints"));
        validateMapping(document);
        final var rows = document.path("histories");
        require(rows.isArray() && !rows.isEmpty(), id + " has no histories");
        for (JsonNode row : rows) {
            final List<String> observations = strings(row);
            require(observations.size() == checkpoints.size() && !histories.contains(observations), id + " invalid history");
            histories.add(observations);
        }
    }

    private void validateMapping(final JsonNode document) {
        require(driver.model.equals(label(document.path("model")))
                && label(document.path("source")).startsWith(driver.model + "-"), id + " inconsistent model");
        require(driver.suite.getSimpleName().equals(label(document.path("suite"))), id + " wrong replay suite");
        require(driver.actors.equals(strings(document.path("actors"))), id + " inconsistent actor roles");
        strings(document.path("coverage"));
        driver.validate(this, label(document.path("cycle")), document.path("constants"));
    }

    int bound(final String name) {
        final var value = bounds.path(name);
        require(value.isInt() && value.intValue() >= 0, id + " invalid " + name);
        return value.intValue();
    }

    void checkConfiguration(final Map<String, Integer> limits, final Map<String, Object> constants, final JsonNode actual) {
        require(bounds.equals(JSON.valueToTree(limits)), id + " unsupported bounds");
        require(actual.equals(JSON.valueToTree(constants)), id + " inconsistent or unsafe model constants");
    }

    private static List<String> strings(final JsonNode values) {
        require(values.isArray() && !values.isEmpty(), "expected a nonempty array");
        final var list = new ArrayList<String>();
        values.forEach(item -> list.add(label(item)));
        return List.copyOf(list);
    }

    private static String label(final JsonNode node) {
        require(node.isTextual() && !node.textValue().isBlank(), "expected a nonempty string");
        return node.textValue();
    }

    static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    @Override public String toString() {
        return id;
    }

    Replay replay() {
        return new Replay();
    }

    /** Retain whole paths so a later event cannot borrow the end of an incompatible path. */
    final class Replay {
        private List<List<String>> remaining = histories;
        private final List<String> prefix = new ArrayList<>();

        void observe(final String checkpoint, final String value) {
            final int step = prefix.size();
            if (step >= checkpoints.size() || !checkpoint.equals(checkpoints.get(step))) {
                throw divergence(checkpoint + "=" + value);
            }
            final var matches = remaining.stream().filter(row -> row.get(step).equals(value)).collect(toList());
            if (matches.isEmpty()) {
                throw divergence(checkpoint + "=" + value);
            }
            prefix.add(checkpoint + "=" + value);
            remaining = matches;
        }

        void finish() {
            if (prefix.size() != checkpoints.size()) {
                throw divergence("end of replay");
            }
        }

        private AssertionError divergence(final String actual) {
            final int step = prefix.size();
            final String expected = step == checkpoints.size() ? "end of replay"
                    : checkpoints.get(step) + "=" + remaining.stream().map(row -> row.get(step)).distinct().collect(toList());
            return new AssertionError(id + " (" + guarantee + ") step " + (step + 1)
                    + "\nInputs " + inputs + "\nObserved " + prefix + "\nExpected " + expected + "\nActual " + actual
                    + "\nReplay with -Dtest=" + driver.suite.getSimpleName() + " -Dexecution.scenario=" + id);
        }
    }
}
