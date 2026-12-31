package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.io.IOException;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.DeliveryRouteInspectionTest.LocalStep;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** Reproduce the executor and credential decisions that precede an SMTP exchange. */
@Timeout(20)
class ProbeStartupTest {
    private static final Map<String, LocalStep> LOCAL = Map.of(
            "probe-capture", LocalStep.ROUTE,
            "probe-address", LocalStep.ADDRESS,
            "probe-prepared", LocalStep.SENDER,
            "probe-support", LocalStep.DISCOVERY,
            "probe-local-continue", LocalStep.DISCOVERY);

    private static final Map<String, String> ORDERS = Map.ofEntries(
            Map.entry("probe-inline", "pickup token fail decide reject task"),
            Map.entry("probe-rejected", "reject pickup task"),
            Map.entry("probe-session", "pickup session interrupt settings validate prepare support relay peer"),
            Map.entry("probe-before-token", "pickup interrupt token decide routes"),
            Map.entry("probe-token-source", "pickup interrupt source token decide routes"),
            Map.entry("probe-token-failure", "pickup token interrupt fail translate decide routes"),
            Map.entry("probe-before-connect", "pickup token interrupt ready connect decide socket"),
            Map.entry("probe-invalid-interrupted", "pickup draft interrupt invalid discover peer"),
            Map.entry("probe-invalid-continue", "pickup draft invalid discover peer"),
            Map.entry("probe-setup-interrupted", "pickup token ready connect interrupt reply write cleanup peer"),
            Map.entry("probe-setup-continue", "pickup token ready connect reply write cleanup peer"));

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ProbeStartupTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported setup variant");
        final LocalStep step = LOCAL.get(scenario.id);
        final String expected = step == null ? ORDERS.get(scenario.id) : localOrder(step, scenario.id);
        require(String.join(" ", scenario.inputs).equals(expected), scenario.id + " unsupported setup schedule");
        scenario.checkConfiguration(Map.of("routes", 2), Map.of("Fault", "none"), constants);
    }

    private static String localOrder(final LocalStep step, final String id) {
        final String normal = "pickup local capture validate prepare support relay peer";
        if (id.equals("probe-local-continue")) {
            return normal;
        }
        final String boundary = Map.of(LocalStep.ROUTE, "capture", LocalStep.ADDRESS, "validate",
                LocalStep.SENDER, "prepare", LocalStep.DISCOVERY, "support").get(step);
        return normal.replace(boundary, "interrupt " + boundary);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var inspection = new DeliveryRouteInspectionTest();
        switch (scenario.id) {
            case "probe-session":
                ProbeSessionTest.checkLookup(ProbeSessionTest.Lookup.INHERITED_SETTING, true, true, replay);
                break;
            case "probe-inline":
            case "probe-rejected":
                inspection.checkHandoff(scenario.id.equals("probe-inline"), replay);
                break;
            case "probe-before-token":
            case "probe-token-failure":
                inspection.checkCredentialInterruption(true, scenario.id.equals("probe-token-failure"), replay);
                break;
            case "probe-token-source":
                inspection.checkCredentialSettings(true, replay);
                break;
            case "probe-before-connect":
                SmtpConnectionProbeTest.checkInterruptedTokenReturn(replay);
                break;
            case "probe-invalid-interrupted":
            case "probe-invalid-continue":
                inspection.checkInvalidDraft(scenario.inputs.contains("interrupt"), replay);
                break;
            case "probe-setup-interrupted":
            case "probe-setup-continue":
                ProbeInterruptionContractTest.checkSetup(scenario.inputs.contains("interrupt") ? "login" : "healthy", replay);
                break;
            default:
                final var callback = inspection.checkLocalWork(LOCAL.get(scenario.id), scenario.inputs.contains("interrupt"), replay);
                if (scenario.id.equals("probe-prepared")) {
                    final var inherited = scenario.replay();
                    final var property = ProbeSettingsTest.replayPreparation(inherited);
                    inherited.finish();
                    assertThat(callback).isEqualTo(LocalStep.SENDER);
                    assertThat(property).isIn("customer.first", "customer.second");
                }
        }
        replay.finish();
        scenario.report(scenario.id.equals("probe-prepared") ? 2 : 1);
    }
}
