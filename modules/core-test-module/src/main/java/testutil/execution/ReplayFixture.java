package testutil.execution;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toList;

/** Both test modules decode JSON locally. Only the matcher may use the expected outcomes. */
public abstract class ReplayFixture {
    private static final Set<String> FIELDS = Set.of("version", "id", "model", "variant", "bounds", "constants",
            "source", "guarantee", "driver", "suite", "actors", "cycle", "coverage", "inputs", "checkpoints", "histories");

    public final String id;
    public final String variant;
    public final List<String> inputs;
    protected final String driverName;
    protected final String cycle;
    protected final Object constants;
    private final Map<?, ?> bounds;
    private final String guarantee;
    private final String suite;
    private Class<?> registeredSuite;
    private final String model;
    private final List<String> actors;
    private final List<String> checkpoints;
    private final List<List<String>> histories = new ArrayList<>();
    private final List<Replay> replays = new ArrayList<>();
    private boolean reported;

    protected ReplayFixture(final String id, final Object parsed) {
        this.id = id;
        require(parsed instanceof Map, id + " requires a JSON object");
        final var document = (Map<?, ?>) parsed;
        require(FIELDS.equals(document.keySet()) && !document.containsValue(null), id + " has missing or unrecognized fields");
        require(Integer.valueOf(2).equals(document.get("version")), id + " requires v2");
        require(id.equals(document.get("id")), "fixture id mismatch");
        driverName = label(document.get("driver"));
        model = label(document.get("model"));
        require(label(document.get("source")).startsWith(model + "-"), id + " inconsistent model");
        suite = label(document.get("suite"));
        actors = labels(document.get("actors"));
        cycle = label(document.get("cycle"));
        variant = label(document.get("variant"));
        constants = document.get("constants");
        require(document.get("bounds") instanceof Map, id + " requires model bounds");
        bounds = (Map<?, ?>) document.get("bounds");
        guarantee = label(document.get("guarantee"));
        inputs = labels(document.get("inputs"));
        checkpoints = labels(document.get("checkpoints"));
        labels(document.get("coverage"));
        for (Object row : items(document.get("histories"))) {
            final var observations = labels(row);
            require(observations.size() == checkpoints.size() && !histories.contains(observations), id + " invalid history");
            histories.add(observations);
        }
    }

    protected final void validateMapping(final String expectedModel, final Class<?> owner, final List<String> roles) {
        require(expectedModel.equals(model), id + " inconsistent model");
        require(owner.getSimpleName().equals(suite), id + " wrong replay suite");
        require(roles.equals(actors), id + " inconsistent actor roles");
        registeredSuite = owner;
    }

    public final int bound(final String name) {
        final Object value = bounds.get(name);
        require(value instanceof Integer && (int) value >= 0, id + " invalid " + name);
        return (int) value;
    }

    protected final void checkBounds(final Map<String, Integer> limits) {
        require(bounds.equals(limits), id + " unsupported bounds");
    }

    protected static String resource(final String root, final String id) throws IOException {
        require(id.matches("[a-z][a-z0-9-]*"), "invalid scenario id");
        final String path = "/" + root + "/" + id + ".json";
        try (var stream = ReplayFixture.class.getResourceAsStream(path)) {
            if (stream == null) {
                throw new IOException("Missing replay fixture " + path);
            }
            return new String(stream.readAllBytes(), UTF_8);
        }
    }

    protected static <T extends ReplayFixture> Stream<T> select(final Class<?> suite, final Object manifest,
                                                                final Loader<T> loader) throws IOException {
        final String selected = System.getProperty("execution.scenario");
        final var ids = labels(manifest);
        require(new HashSet<>(ids).size() == ids.size(), "duplicate manifest id");
        final List<T> scenarios = new ArrayList<>();
        for (String id : ids) {
            final T scenario = loader.load(id);
            final ReplayFixture fixture = scenario;
            if (suite == fixture.registeredSuite && (selected == null || selected.equals(id))) {
                scenarios.add(scenario);
            }
        }
        require(!scenarios.isEmpty(), "empty selection for " + suite.getSimpleName() + " / " + selected);
        return scenarios.stream();
    }

    @FunctionalInterface
    protected interface Loader<T> {
        T load(String id) throws IOException;
    }

    private static List<?> items(final Object value) {
        require(value instanceof List && !((List<?>) value).isEmpty(), "expected a nonempty array");
        return (List<?>) value;
    }

    private static List<String> labels(final Object values) {
        return items(values).stream().map(ReplayFixture::label).collect(java.util.stream.Collectors.toUnmodifiableList());
    }

    private static String label(final Object value) {
        require(value instanceof String && !((String) value).isBlank(), "expected a nonempty string");
        return (String) value;
    }

    public static void require(final boolean condition, final String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }

    @Override public final String toString() {
        return id;
    }

    public final Replay replay() {
        require(!reported, id + " already reported");
        final var replay = new Replay();
        replays.add(replay);
        return replay;
    }

    public final void report() {
        report(1);
    }

    /** Drivers report once after all Java assertions and cleanup, including any additional runs of the same schedule. */
    public final void report(final int expectedRuns) {
        require(!reported, id + " already reported");
        if (expectedRuns < 1 || replays.size() != expectedRuns) {
            throw new AssertionError(id + " expected " + expectedRuns + " replay runs, started " + replays.size());
        }
        for (Replay replay : replays) {
            if (!replay.finished) {
                throw replay.divergence("driver returned with missing finish()");
            }
        }
        reported = true;
        System.out.println("SJM-REPLAY " + id);
    }

    /** Retain whole paths so a later event cannot borrow the end of an incompatible path. */
    public final class Replay {
        private List<List<String>> remaining = histories;
        private final List<String> prefix = new ArrayList<>();
        private boolean finished;

        private Replay() { }

        public void observe(final String checkpoint, final String value) {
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

        public void finish() {
            if (prefix.size() != checkpoints.size()) {
                throw divergence("end of replay");
            }
            if (finished) {
                throw new AssertionError(id + " replay already finished");
            }
            finished = true;
        }

        private AssertionError divergence(final String actual) {
            final int step = prefix.size();
            final String expected = step == checkpoints.size() ? "end of replay"
                    : checkpoints.get(step) + "=" + remaining.stream().map(row -> row.get(step)).distinct().collect(toList());
            return new AssertionError(id + " (" + guarantee + ") step " + (step + 1)
                    + "\nInputs " + inputs + "\nObserved " + prefix + "\nExpected " + expected + "\nActual " + actual
                    + "\nReplay with -Dtest=" + suite + " -Dexecution.scenario=" + id);
        }
    }
}
