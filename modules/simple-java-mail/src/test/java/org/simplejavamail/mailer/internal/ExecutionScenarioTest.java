package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ExecutionScenarioTest {
    @Test
    void permissionAndRelayInputsCannotMoveToAnotherReplay() throws IOException {
        rejectSwappedInputs(List.of("core-demand-close", "core-demand-final"), "permission");
        rejectSwappedInputs(List.of("pin-route-incompatible", "pin-route-strict", "pin-route-permitted",
                "pin-route-outage", "pin-route-outage-permitted", "pin-route-unknown", "pin-route-unknown-permitted"), "relay");
    }

    @Test
    void admissionCannotBeReplayedAtTheDiagnosticLock() throws IOException {
        for (String id : List.of("probe-admission-interrupt", "probe-admission-retired")) {
            final String original = ExecutionScenario.resource(id);
            final String earlier = ExecutionScenario.resource(id.endsWith("interrupt") ? "probe-wait" : "probe-retired");
            final String changed = original.replace(probeInputs(original), probeInputs(earlier));
            assertThatThrownBy(() -> ExecutionScenario.parse(id, changed))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("wait");
        }
    }

    @Test
    void retirementCannotChangeOwnerOrMoveAcrossTheRecipientReply() throws IOException {
        rejectSwappedInputs(List.of("probe-close-initiator", "probe-close-stage", "probe-close-member", "probe-admitted-retirement"),
                "retirement");
    }

    @Test
    void equalProbeOutcomesCannotHideSwappedInterrupts() throws IOException {
        rejectSwappedInputs(List.of("probe-reply", "probe-reset", "probe-close", "probe-return", "probe-normal"), "interrupt point");
    }

    private static void rejectSwappedInputs(final List<String> ids, final String reason) throws IOException {
        for (String id : ids) {
            final String original = ExecutionScenario.resource(id);
            for (String other : ids) {
                if (!other.equals(id)) {
                    final String changed = original.replace(probeInputs(original), probeInputs(ExecutionScenario.resource(other)));
                    assertThatThrownBy(() -> ExecutionScenario.parse(id, changed))
                            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining(reason);
                }
            }
        }
    }

    private static String probeInputs(final String json) {
        return json.lines().filter(line -> line.contains("\"inputs\"")).findFirst().orElseThrow();
    }

    @Test
    void eitherCompleteHistoryIsLegal() throws Exception {
        final var scenario = ExecutionScenario.load("alarm-race");
        for (String[] row : List.of(
                new String[]{"released", "scheduler-rejected"},
                new String[]{"revoked", "mailer-closed"})) {
            final var replay = scenario.replay();
            replay.observe("installing", "held");
            replay.observe("decision", row[0]);
            replay.observe("rejection", row[1]);
            replay.observe("settled", "draining/free");
            replay.finish();
        }
    }

    @Test
    void cannotSwitchHistoriesMidwayThroughARace() throws Exception {
        final var replay = ExecutionScenario.load("alarm-race").replay();
        replay.observe("installing", "held");
        replay.observe("decision", "revoked");
        assertThatThrownBy(() -> replay.observe("rejection", "scheduler-rejected"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("alarm-race")
                .hasMessageContaining("AlarmRejection")
                .hasMessageContaining("decision=revoked")
                .hasMessageContaining("Expected rejection=[mailer-closed]")
                .hasMessageContaining("Actual rejection=scheduler-rejected")
                .hasMessageContaining("-Dexecution.scenario=");
    }

    @Test
    void checkpointOrderAndCompletionMatter() throws Exception {
        final var replay = ExecutionScenario.load("listener-granted-close").replay();
        assertThatThrownBy(replay::finish).hasMessageContaining("installing");
        assertThatThrownBy(() -> replay.observe("retired", "retired/free")).hasMessageContaining("installing");
        replay.observe("installing", "open/held");
        assertThatThrownBy(replay::finish).hasMessageContaining("retired");
        assertThatThrownBy(() -> replay.observe("retired", "retired/held")).hasMessageContaining("retired/free");
        replay.observe("retired", "retired/free");
        replay.finish();
        assertThatThrownBy(() -> replay.observe("entered", "open/held")).hasMessageContaining("entered");
    }

    @Test
    void aMarkerRequiresEveryReplayOfThisFixtureToFinishOnce() throws IOException {
        final var scenario = ExecutionScenario.load("listener-granted-close");
        final var first = scenario.replay();
        first.observe("installing", "open/held");
        assertThatThrownBy(scenario::report).isInstanceOf(AssertionError.class).hasMessageContaining("retired");
        first.observe("retired", "retired/free");
        assertThatThrownBy(scenario::report).hasMessageContaining("missing finish");
        first.finish();

        // A complete history on another instance of the same ID cannot stand in for this one.
        final var other = ExecutionScenario.load(scenario.id);
        assertThatThrownBy(other::report).isInstanceOf(AssertionError.class).hasMessageContaining(scenario.id);
        assertThatThrownBy(() -> scenario.report(2)).hasMessageContaining("expected 2");
        assertThatThrownBy(first::finish).hasMessageContaining("already finished");

        final var second = scenario.replay();
        second.observe("installing", "open/held");
        assertThatThrownBy(() -> scenario.report(2)).hasMessageContaining("retired");
        second.observe("retired", "retired/free");
        second.finish();
        assertThatThrownBy(scenario::report).hasMessageContaining("expected 1");
    }

    @Test
    void bothReadersRejectTheSameInvalidFixtures() throws IOException {
        try (var stream = getClass().getResourceAsStream("/mail-execution/invalid-fields.txt")) {
            assertThat(stream).isNotNull();
            final String template = ExecutionScenario.resource("listener-transfer");
            final var fields = new String(stream.readAllBytes(), UTF_8).lines().collect(toList());
            assertThat(fields).isNotEmpty();
            for (String field : fields) {
                final String invalid = template.replaceFirst("\\{", "{ " + field + ",");
                assertThatThrownBy(() -> ExecutionScenario.parse("listener-transfer", invalid))
                        .as(field).isInstanceOfAny(IOException.class, IllegalArgumentException.class);
            }
        }
    }

    @Test
    void badFixturesFailBeforeScheduling() throws Exception {
        final String text = ExecutionScenario.resource("listener-transfer");
        final String version = "\"version\": 2";
        assertThat(text).contains(version);
        for (String replacement : List.of("\"version\": \"1\"", "\"version\": 1", "\"version\": null")) {
            assertThatThrownBy(() -> ExecutionScenario.parse("listener-transfer", text.replace(version, replacement)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ExecutionScenario.parse("listener-transfer", text + "{}")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> ExecutionScenario.parse("wrong", text)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecutionScenario.load("missing")).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> ExecutionScenario.parse("listener-transfer", text.replace("\"open/held\", ", "")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecutionScenario.parse("listener-transfer", text.replace("\"enter\"", "\"unknown\"")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void workerReplayReportsTheRegisteredSuiteAtTheFirstDivergence() throws Exception {
        final var replay = ExecutionScenario.load("worker-inline").replay();
        assertThatThrownBy(() -> replay.observe("observer", "pending/free"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("Expected observer=[pending/busy]")
                .hasMessageContaining("-Dtest=WorkerReleaseTest -Dexecution.scenario=worker-inline");
    }

    @Test
    void joinedSchedulesCannotChangeTheCompetingOwnersOrEnableFaults() throws IOException {
        for (String id : List.of("join-retry-race", "join-selector-signal", "join-batch-waiting")) {
            final String json = ExecutionScenario.resource(id);
            final String broken = json.replace("\"Fault\": \"none\"", "\"Fault\": \"early\"");
            assertThat(broken).isNotEqualTo(json);
            assertThatThrownBy(() -> ExecutionScenario.parse(id, broken)).isInstanceOf(IllegalArgumentException.class);
            final String different = json.replaceFirst("borrower|listener|initiator", "unknown");
            assertThat(different).isNotEqualTo(json);
            assertThatThrownBy(() -> ExecutionScenario.parse(id, different)).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void aShutdownReplayCannotChangeItsWorkerOrEnableTheBlockingControl() throws IOException {
        final String text = ExecutionScenario.resource("close-retry-async");
        for (String invalid : List.of(
                text.replace("\"retry\"", "\"borrowed\""),
                text.replace("\"workers\": 1", "\"workers\": 2"),
                text.replace("\"async\"", "\"wait\""),
                text.replace("\"Fault\": \"none\"", "\"Fault\": \"skipGuard\""),
                text.replace("\"stutter\"", "\"none\""))) {
            assertThat(invalid).isNotEqualTo(text);
            assertThatThrownBy(() -> ExecutionScenario.parse("close-retry-async", invalid))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void rejectMismatchedModelAndDriverConfigurationsBeforeOpeningTheServer() throws Exception {
        final String text = ExecutionScenario.resource("worker-inline");
        for (String invalid : List.of(
                text.replace("\"sender\", ", ""),
                text.replace("\"competitor\"", "\"recipient\""),
                text.replace("\"worker\"", "\"listener\""),
                text.replace("WorkerReleaseTest", "AdmissionConformanceTest"),
                text.replace("\"SendRetry\"", "\"Admission\""),
                text.replace("\"inline\"", "\"deferred\""),
                text.replace("\"queue\": 0", "\"queue\": true"),
                text.replace("\"queue\": 0", "\"queue\": 1"),
                text.replace("\"Workers\": 1", "\"Workers\": 2"),
                text.replace("\"ReleaseBeforeReporting\": false", "\"ReleaseBeforeReporting\": true"),
                text.replace("\"accept\"", "\"notify\""),
                text.replace("\"accept\"", "\"enter\""),
                text.replace("\"none\"", "\"stutter\""))) {
            assertThat(invalid).isNotEqualTo(text);
            assertThatThrownBy(() -> ExecutionScenario.parse("worker-inline", invalid))
                    .as(invalid).isInstanceOf(IllegalArgumentException.class);
        }
    }
}
