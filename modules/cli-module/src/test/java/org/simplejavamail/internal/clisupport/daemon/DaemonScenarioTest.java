package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DaemonScenarioTest {
    private static final String ID = "daemon-admission-shared";

    @Test
    void rejectsMalformedDocumentsBeforeStartingAnyCommand() throws Exception {
        final String text = DaemonScenario.resource(ID);
        for (String invalid : List.of(text + "{}", "{\"version\":2," + text.substring(1),
                "{\"unknown\":true," + text.substring(1), "{\"unexpected\":NaN," + text.substring(1),
                "{\"id\":\"" + ID + "\"," + text.substring(1),
                text.replace("\"version\": 2", "\"version\": true"), text.replace("\"one\", ", ""))) {
            assertThat(invalid).isNotEqualTo(text);
            assertThatThrownBy(() -> DaemonScenario.parse(ID, invalid))
                    .isInstanceOfAny(IOException.class, IllegalArgumentException.class);
        }
    }

    @Test
    void onlyTheRegisteredDriverCanChooseItsInputsAndBounds() throws Exception {
        final String text = DaemonScenario.resource(ID);
        for (String invalid : List.of(text.replace("DaemonAdmissionReplayTest", "DaemonShutdownReplayTest"),
                text.replace("\"Fault\": \"none\"", "\"Fault\": \"duplicate\""),
                text.replace("\"replies\": 2", "\"replies\": 5"), text.replace("\"disconnect\"", "\"unknown\""),
                text.replace("\"stop\", \"finish\"", "\"stop finish\""),
                text.replace("\"correct\"", "\"faulty\""), text.replace("\"control\"", "\"observer\""),
                text.replace("\"daemon-admission\"", "\"daemon-shutdown\""))) {
            assertThat(invalid).isNotEqualTo(text);
            assertThatThrownBy(() -> DaemonScenario.parse(ID, invalid)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> DaemonScenario.select(DaemonScenarioTest.class)).hasMessageContaining("empty selection");
    }

    @Test
    void oneHistoryMustExplainEveryCheckpoint() throws Exception {
        final String text = DaemonScenario.resource(ID);
        final var second = text.substring(text.indexOf("[\"running\""), text.lastIndexOf("]")).strip()
                .replace("\"running\"", "\"queued\"").replace("\"success\"", "\"ambiguous\"");
        final var scenario = DaemonScenario.parse(ID, text.substring(0, text.lastIndexOf("]")) + "," + second + "]}");
        final var replay = scenario.replay();
        replay.observe("application", "running");
        replay.observe("shared", "pending");
        replay.observe("client", "held");
        replay.observe("atStop", "pending");
        assertThatThrownBy(replay::finish).hasMessageContaining("duplicateReply");
        assertThatThrownBy(scenario::report).isInstanceOf(AssertionError.class).hasMessageContaining("duplicateReply");
        assertThatThrownBy(() -> replay.observe("duplicateReply", "ambiguous"))
                .hasMessageContaining("Expected duplicateReply=[success]").hasMessageContaining("DaemonAdmissionReplayTest");
    }
}
