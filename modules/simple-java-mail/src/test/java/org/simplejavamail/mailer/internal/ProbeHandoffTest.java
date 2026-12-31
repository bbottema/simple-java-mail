package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.mailer.internal.DeliveryRouteInspectionTest.Stop;
import org.simplejavamail.mailer.internal.DeliveryRouteInspectionTest.Wait;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** Replay changes in eligibility against the real monitor or a relay holding the corresponding response. */
@Timeout(30)
class ProbeHandoffTest {
    private static final Map<String, Stop> WAITING = Map.of(
            "interrupt release admit finish report", Stop.INTERRUPT,
            "retire release admit finish report", Stop.INTERMEDIATE,
            "shutdown release admit finish report drain", Stop.INITIATOR,
            "release interrupt admit finish report", Stop.INTERRUPT,
            "release retire admit finish report", Stop.INTERMEDIATE);
    private static final String INTERRUPT_INITIATOR = "release admit reply reset close return interrupt finish report";
    private static final String RETIRE_AFTER_ENTRY = "release admit retire reply reset close return finish report";
    private static final String INTERRUPT_BEFORE_PEER = "release admit interrupt reply reset consume return peer finish report";
    private static final String HEALTHY_PEER = "release admit reply reset close return peer finish report";
    private static final Map<String, ProbeRouteClosure.Owner> CLOSING = Map.of(
            "release admit reply reset shutdown close return peer finish report drain", ProbeRouteClosure.Owner.INITIATOR,
            "release admit reply reset retire close return peer finish report", ProbeRouteClosure.Owner.STAGE,
            "release admit reply reset member close return peer finish report", ProbeRouteClosure.Owner.MEMBER);
    private static final Map<String, String> EXCHANGE = Map.of(
            "release admit interrupt reply reset close return finish report", "RCPT",
            "release admit reply interrupt reset close return finish report", "RSET",
            "release admit reply reset interrupt close return finish report", "QUIT",
            "release admit reply reset close interrupt return finish report", "RETURN",
            "release admit reply reset close return finish report", "none");

    // Check the named schedule independently of the choice of monitor made by the driver.
    private static final Map<String, String> WAIT_ORDERS = Map.of(
            "probe-wait", "interrupt release admit finish report",
            "probe-retired", "retire release admit finish report",
            "probe-drain", "shutdown release admit finish report drain",
            "probe-admission-interrupt", "release interrupt admit finish report",
            "probe-admission-retired", "release retire admit finish report");

    // A reply, reset and close can produce the same final report. Preserve each named regression independently.
    private static final Map<String, String> REQUIRED_POINT = Map.of(
            "probe-reply", "RCPT", "probe-reset", "RSET", "probe-close", "QUIT", "probe-return", "RETURN", "probe-normal", "none");
    private static final Map<String, ProbeRouteClosure.Owner> REQUIRED_OWNER = Map.of(
            "probe-close-initiator", ProbeRouteClosure.Owner.INITIATOR,
            "probe-close-stage", ProbeRouteClosure.Owner.STAGE,
            "probe-close-member", ProbeRouteClosure.Owner.MEMBER);

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ProbeHandoffTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported probe variant");
        final String order = String.join(" ", scenario.inputs);
        if (WAITING.containsKey(order) || WAIT_ORDERS.containsKey(scenario.id)) {
            require(order.equals(WAIT_ORDERS.get(scenario.id)), scenario.id + " inconsistent wait");
        }
        if (EXCHANGE.containsKey(order) || REQUIRED_POINT.containsKey(scenario.id)) {
            require(EXCHANGE.containsKey(order) && EXCHANGE.get(order).equals(REQUIRED_POINT.get(scenario.id)),
                    scenario.id + " inconsistent interrupt point");
        }
        if (CLOSING.containsKey(order) || REQUIRED_OWNER.containsKey(scenario.id)) {
            require(CLOSING.get(order) == REQUIRED_OWNER.get(scenario.id), scenario.id + " inconsistent retirement owner");
        }
        require(RETIRE_AFTER_ENTRY.equals(order) == scenario.id.equals("probe-admitted-retirement"),
                scenario.id + " inconsistent retirement point");
        require(INTERRUPT_INITIATOR.equals(order) == scenario.id.equals("probe-finish")
                && INTERRUPT_BEFORE_PEER.equals(order) == scenario.id.equals("probe-stop-peer")
                && HEALTHY_PEER.equals(order) == scenario.id.equals("probe-visit-peer"), scenario.id + " inconsistent peer schedule");
        require(WAITING.containsKey(order) || EXCHANGE.containsKey(order) || CLOSING.containsKey(order) || INTERRUPT_INITIATOR.equals(order)
                || RETIRE_AFTER_ENTRY.equals(order) || INTERRUPT_BEFORE_PEER.equals(order) || HEALTHY_PEER.equals(order),
                scenario.id + " unknown probe schedule");
        scenario.checkConfiguration(Map.of("recipients", 1), Map.of("Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final String order = String.join(" ", scenario.inputs);
        if (WAITING.containsKey(order)) {
            final Wait wait = order.startsWith("release ") ? Wait.ADMISSION : Wait.DIAGNOSTIC;
            new DeliveryRouteInspectionTest().checkWait(true, wait, WAITING.get(order), replay, scenario.id);
        } else if (CLOSING.containsKey(order)) {
            ProbeRouteClosure.check(CLOSING.get(order), REQUIRED_OWNER.get(scenario.id), true, replay);
        } else if (INTERRUPT_BEFORE_PEER.equals(order) || HEALTHY_PEER.equals(order)) {
            final var exchange = ProbeInterruptionContractTest.inspectRelays(INTERRUPT_BEFORE_PEER.equals(order));
            replay.observe("peer", exchange.peerContacted ? "contacted" : "skipped");
            observeExchange(replay, exchange.report, 0);
        } else {
            final var report = inspect(order, scenario.id);
            observeExchange(replay, report, report.getRoutes().size() - 1);
        }
        replay.finish();
        scenario.report();
    }

    private static MailRouteReport<?> inspect(final String order, final String id) throws Exception {
        if (INTERRUPT_INITIATOR.equals(order)) {
            return new DeliveryRouteInspectionTest().interruptDuringInitiatorRelease(true);
        }
        if (RETIRE_AFTER_ENTRY.equals(order)) {
            return new DeliveryRouteInspectionTest().retireDuringLastExchange(true);
        }
        return SmtpConnectionProbeTest.inspectInterruptingBefore(EXCHANGE.get(order), REQUIRED_POINT.get(id));
    }

    static void observeExchange(final ExecutionScenario.Replay replay, final MailRouteReport<?> inspection, final int index) {
        final var report = (SmtpRecipientProbeReport) inspection.getRoutes().get(index).getResult().orElseThrow();
        final var reply = report.getRecipientResults().get(0);
        replay.observe("recipient", reply.getRcptStatus() == SmtpRecipientStatus.ACCEPTED ? "accepted" : "absent");
        replay.observe("reset", report.getResetResponse().filter(r -> r.getReturnCode() == 250).isPresent() ? "confirmed" : "absent");
        replay.observe("destination", destinationOutcome(report));
        final var last = inspection.getRoutes().get(inspection.getRoutes().size() - 1);
        replay.observe("outcome", aggregateOutcome(inspection, last.getFailureDescription()));
    }

    static void observeWaitingCheck(final ExecutionScenario.Replay replay, final MailRouteReport<?> report,
            final CompletableFuture<Void> closing, final Stop stop) throws Exception {
        final var last = report.getRoutes().get(report.getRoutes().size() - 1);
        replay.observe("recipient", last.getResult().isEmpty() ? "absent" : "attempted");
        replay.observe("reset", last.getResult().isEmpty() ? "skipped" : "unexpected");
        replay.observe("destination", failureOutcome(last.getFailureDescription()));
        replay.observe("outcome", aggregateOutcome(report, last.getFailureDescription()));
        if (stop == Stop.INITIATOR) {
            closing.get(5, SECONDS);
            replay.observe("after", closing.isDone() ? "closed" : "pending");
        }
    }

    private static String destinationOutcome(final SmtpRecipientProbeReport report) {
        if (report.isInterrupted()) {
            return "interrupted";
        }
        return report.isSuccessful() ? "success" : "failed";
    }

    /** The initiator can still be interrupted after every completed destination returned. */
    private static String aggregateOutcome(final MailRouteReport<?> inspection, final String skipped) {
        if (inspection.isSuccessful()) {
            return "success";
        }
        if (inspection.isInterrupted()) {
            return "interrupted";
        }
        return retired(skipped) ? "retired" : "failed";
    }

    private static String failureOutcome(final String failure) {
        if (retired(failure)) {
            return "retired";
        }
        return failure != null && failure.contains("interrupted") ? "interrupted" : "failed";
    }

    private static boolean retired(final String failure) {
        return failure != null && failure.contains("no longer available");
    }
}
