package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** The configurations each Java driver can actually reproduce, independently of the TLC tooling. */
enum ExecutionDriver {
    POOLED_DIAGNOSTIC("pooled-diagnostic", "PooledDiagnostic", PooledDiagnosticReplayTest.class,
            List.of("borrower", "health"), Set.of("open", "reserve", "setup", "compete", "request", "handoff", "return", "health", "later"),
            PooledDiagnosticReplayTest::validate),
    PROBE_CAPTURE("probe-capture", "ProbeCapture", ProbeCaptureReplayTest.class, List.of("caller", "other"),
            Set.of("capture", "acquire", "nested", "return", "verify"), ProbeCaptureReplayTest::validate),
    PROBE_STARTUP("probe-startup", "ProbeStartup", ProbeStartupTest.class, List.of("caller", "worker", "supplier"),
            Set.of("pickup", "reject", "interrupt", "source", "token", "fail", "translate", "ready", "connect", "decide", "task", "routes", "socket",
                    "draft", "invalid", "discover", "reply", "write", "cleanup", "peer",
                    "local", "capture", "session", "settings", "validate", "prepare", "support", "relay"),
            ProbeStartupTest::validate),
    PROBE("probe", "ProbeHandoff", ProbeHandoffTest.class, List.of("caller", "relay"),
            Set.of("interrupt", "retire", "shutdown", "drain", "release", "admit", "reply", "reset", "close", "consume",
                    "return", "peer", "finish", "report", "member"),
            ProbeHandoffTest::validate),
    RATE_POOL("rate-pool", "RatePoolJoin", RatePoolJoinTest.class, List.of("sender", "holder", "peer"),
            Set.of("miss", "peer", "return", "finish", "lose", "send", "delay", "continue"), RatePoolJoinTest::validate),
    POOL_TIME("pool-time", "PoolTime", PoolTimeTest.class, List.of("sender", "holder"),
            Set.of("miss", "wait", "delayed", "borrow", "measure"), PoolTimeTest::validate),
    RETAINED_POOL("retained-pool", "RetainedPoolJoin", RetainedPoolJoinTest.class, List.of("batch", "borrower"),
            Set.of("ready", "compete", "keep", "busy", "refuse", "stop", "middle", "deny", "discard", "adopt", "late",
                    "checked-a", "check-b", "refuse-a", "refuse-b", "settle"),
            RetainedPoolJoinTest::validate),
    SHARED_CLOSE("shared-close", "SharedClose", SharedCloseTest.class, List.of("first", "second", "executor"),
            Set.of("same", "siblings", "first", "second", "run-b", "run-c", "check"), SharedCloseTest::validate),
    CLOSE("close", "ExecutionDependencies", ExecutionDependenciesTest.class,
            List.of("initiator", "participant", "observer"),
            Set.of("observe", "borrow", "independent", "guard", "delegate", "refuse", "accept", "wait", "prior",
                    "async", "release", "drain", "resume", "settle", "return", "check", "timer", "due",
                    "continue", "fire", "queue", "terminate", "finish"), ExecutionDependenciesTest::validate),
    PIN_ROUTE("pin-route", "PinRoute", PinRouteTest.class, List.of("sender", "A", "B"),
            Set.of("strict", "permitted", "key", "outage", "unknown", "dispose", "route", "incompatible"), PinRouteTest::validate),
    CORE_DEMAND("core-demand", "CoreDemand", CoreDemandTest.class, List.of("worker", "owner"),
            Set.of("first", "last", "close", "return", "reuse"), CoreDemandTest::validate),
    HISTORY("history", "AttemptCleanup", HistoryDecisionTest.class, List.of("provider", "recorder"),
            Set.of("accept", "refuse", "fail-history", "release", "fail-close", "settle"), HistoryDecisionTest::validate),
    TERMINAL("terminal", "TerminalPublication", TerminalPublicationTest.class, List.of("provider", "reporter"),
            Set.of("accept", "partial", "unknown", "refuse", "release", "fail-close", "foreign", "fail-report"),
            TerminalPublicationTest::validate),
    RETRY_STOP("retry-stop", "RetryStopJoin", RetryStopJoinTest.class, List.of("sender", "timer", "reporter"),
            Set.of("park", "cancel", "fail-alarm", "retire", "late", "drain", "report", "close"), RetryStopJoinTest::validate),
    MIXED_LISTENERS("mixed-listeners", "MixedListeners", MixedListenerReplayTest.class,
            List.of("Orders", "Bulk", "borrower"),
            Set.of("start", "hold", "read", "publish", "release", "offer", "lose", "restrict", "run"),
            MixedListenerReplayTest::validate),
    LISTENER_ALARM("listener-alarm", "ListenerAlarm", ListenerContinuityTest.class,
            List.of("first", "second"), Set.of("due", "timer", "resume", "drain"), ListenerContinuityTest::validateAlarm),
    LISTENER_ROTATION("listener-rotation", "ListenerRotation", ListenerContinuityTest.class,
            List.of("Billing", "Previous", "Orders", "Replacement"),
            Set.of("hold", "visit", "add-paused", "add-active", "retire", "return", "offer"), ListenerContinuityTest::validateRotation),
    DISPATCH_ADMISSION("dispatch-admission", "DispatchAdmissionJoin", DispatchAdmissionJoinTest.class,
            List.of("Billing", "Orders"), Set.of("offer", "hold", "visit", "release", "next"),
            DispatchAdmissionJoinTest::validate),
    LEASE_HEALTH("lease-health", "LeaseHealth", LeaseHealthTest.class, List.of("callback", "borrower"),
            Set.of("provider", "local", "success", "borrow"), LeaseHealthTest::validate),
    INCIDENT("incident", "Incident", IncidentTest.class, List.of("first", "second", "caller"),
            Set.of("auth", "cert", "cleanup", "unknown", "outage", "due", "failed", "recover", "late", "new",
                    "ask-strict", "ask-auth", "ask-cert", "ask-both"), IncidentTest::validate),
    VISIT("visit", "RecheckVisit", RecheckVisitTest.class, List.of("owner", "independent", "replacement"),
            Set.of("refuse", "end", "due", "cancel", "replace", "late", "independent"), RecheckVisitTest::validate),
    SWITCH("switch", "BatchSwitch", BatchSwitchTest.class, List.of("A", "B", "C", "borrower"),
            Set.of("acquire", "publish", "drain", "cancel", "deadline", "release", "borrow", "cancel-late",
                    "settle", "fail", "finish"), BatchSwitchTest::validate),
    INSPECTION("inspection", "Inspection", InspectionHandoffTest.class, List.of("billing", "orders"),
            Set.of("request", "again", "empty", "wake", "during", "twice", "offer", "settle"), InspectionHandoffTest::validate),
    BATCH_RETRY("batch-retry", "BatchRetryJoin", BatchRetryJoinTest.class,
            List.of("initiator", "middle", "destination"),
            Set.of("first", "drain", "wait", "close", "cancel", "accept", "refuse", "report", "finish"), BatchRetryJoinTest::validate),
    SELECTOR_RECOVERY("selector-recovery", "SelectorRecoveryJoin", SelectorRecoveryJoinTest.class,
            List.of("listener", "selector", "peer"),
            Set.of("wait", "retire", "due", "alarm", "signal", "select", "claim", "abandon",
                    "connect", "restore", "late"), SelectorRecoveryJoinTest::validate),
    RETRY_PERMITS("retry-permits", "RetryPermits", RetryPermitTest.class, List.of("first", "second", "third"),
            Set.of("fill", "fire", "dispatch", "withdraw", "report", "replace", "repeat", "finish"), RetryPermitTest::validate),
    RETRY_WORKER("retry-worker", "RetryWorkerJoin", RetryWorkerJoinTest.class,
            List.of("borrower", "worker", "reporter", "competitor"),
            Set.of("park", "block", "idle", "startup", "cancel", "decline", "throw", "late", "race", "start",
                    "reserve", "send", "finish", "check", "probe"), RetryWorkerJoinTest::validate),
    EXPIRY("expiry", "ReservationExpiry", ReservationExpiryTest.class, List.of("owner", "timer", "successor"),
            Set.of("request", "install", "elapse", "fire", "claim", "release", "consume", "return", "finish",
                    "retire", "shutdown", "exit"), ReservationExpiryTest::validate),
    REPLACEMENT("replacement", "WorkerReplacement", WorkerReplacementTest.class, List.of("owner", "sender", "competitor"),
            Set.of("occupy", "queue", "retry", "drain", "crash", "startup-failed", "decline", "throw", "start",
                    "finish", "pickup", "late-throw", "fail-direct", "decline-direct", "restart", "rescue",
                    "run-late"), WorkerReplacementTest::validate),
    PUBLICATION("publication", "Dispatch", ListenerPublicationTest.class, List.of("callback", "sibling", "successor"),
            Set.of("schedule", "sibling", "pause", "resume", "wake", "close", "run-old", "run-sibling", "probe",
                    "recheck", "answer", "hold", "exit", "empty", "install", "fifo"), ListenerPublicationTest::validate),
    WATCH("watch", "WatchLifetime", WatchLifetimeTest.class, List.of("owner", "peer", "replacement"),
            Set.of("inspect", "refresh", "join", "retire", "replace", "respond", "switch", "failure", "recover"),
            WatchLifetimeTest::validate),
    RETRY_TURN("retry-turn", "RetryTurns", RetryTurnTest.class, List.of("sender", "timer", "executor", "competitor"),
            Set.of("start", "drain", "repeat", "old-alarm", "old-task", "late-throw", "accept", "reserve",
                    "reject", "cancel", "finish", "fire"), RetryTurnTest::validate),
    RETRY_GUARD("retry-guard", "SendRetry", RetryTurnTest.class, List.of("A", "B", "C", "D"),
            Set.of("start", "attempt-close", "reject", "repeat", "accept", "after-close", "finish"), RetryTurnTest::validate),
    EVIDENCE("evidence", "ProviderEvidence", ProviderEvidenceTest.class, List.of("sender", "provider"),
            Set.of("limit", "accept", "partial", "unknown", "refuse", "release", "fail-close", "throw", "foreign",
                    "reconnect-failed", "cancel", "finish"), ProviderEvidenceTest::validate),
    RECOVERY("recovery", "Recovery", RecoveryConformanceTest.class, List.of("a", "b", "background"),
            Set.of("outage", "due", "claim-a", "claim-b", "compete", "cancel-a", "connected-a", "connected-b",
                    "background-failed", "background-connected", "dispose", "settle", "cleanup-failed",
                    "recheck-failed", "cancel-setup", "independent"), RecoveryConformanceTest::validate),
    RETAINED("retained", "RetainedScope", RetainedScopeTest.class, List.of("A", "B", "C"),
            Set.of("batch", "open", "first", "recover", "unavailable", "drain", "during", "self-close", "fail-release", "busy-a", "deny-b",
                    "replace-b", "next", "finish"), RetainedScopeTest::validate),
    LISTENER("listener", "Admission", AdmissionConformanceTest.class, List.of("listener"),
            Set.of("enter", "close", "submit", "return", "reply", "race-return", "hold-grant",
                    "queue-callback", "retire", "run-late"), ExecutionDriver::onePlace),
    FIFO("fifo", "Admission", AdmissionConformanceTest.class, List.of("send", "listener", "direct"),
            Set.of("occupy", "queue-listener", "queue-direct", "withdraw", "release-worker", "release-first", "release-last"),
            ExecutionDriver::onePlace),
    TIMER("timer", "AlarmInstallation", AlarmInstallationConformanceTest.class, List.of("direct"),
            Set.of("queue-timed", "request", "shutdown", "reject", "race-reject", "install", "expire"),
            ExecutionDriver::onePlace),
    WORKER("worker", "SendRetry", WorkerReleaseTest.class, List.of("sender", "competitor"),
            Set.of("accept", "handoff", "complete", "exit", "notify"), ExecutionDriver::successfulSend),
    LIVE_FIFO("live-fifo", "AdmissionHandoff", AdmissionHandoffTest.class, List.of("billing", "orders", "direct", "newcomer"),
            Set.of("join", "queue-direct", "withdraw", "release", "first", "second", "orders"), AdmissionHandoffTest::validate),
    SPARE("spare", "AdmissionHandoff", AdmissionHandoffTest.class, List.of("direct", "billing"),
            Set.of("fill", "join", "release", "claim", "offer", "enter", "close"),
            AdmissionHandoffTest::validate),
    POOL_RECHECK("pool-recheck", "PoolCheck", PoolRecheckTest.class, List.of("listener", "successor"),
            Set.of("inspect", "wake", "signal", "expire", "room", "full", "failure", "release", "opening", "recover",
                    "restart", "shared-full", "shared-failure"), PoolRecheckTest::validate),
    CALLBACKS("callbacks", "Dispatch", CallbackOverlapTest.class, List.of("old", "fresh"),
            Set.of("start", "wake", "overlap", "old-empty", "fresh-empty", "old-throw", "fresh-throw", "old-continue",
                    "fresh-continue", "probe", "offer", "reject", "fail-check", "pause", "resume", "opening",
                    "recover", "restart"), CallbackOverlapTest::validate),
    EXECUTION("execution", "SendRetry", ExecutionHandoffTest.class, List.of("sender", "reporter", "competitor"),
            Set.of("reject", "borrow", "batch", "complete", "exit", "queue", "remove", "report", "pickup", "retry",
                    "cancel", "finish"), ExecutionHandoffTest::validate),
    ROUTE("route", "Routing", RoutingConformanceTest.class, List.of("sender", "A", "B", "C", "outside"),
            Set.of("select", "occupy-b", "prepare", "connect", "refuse-a", "complete", "replace-b", "inspect", "bind",
                    "strict", "retired", "no-room", "cancel", "join-c"), RoutingConformanceTest::validate),
    ROUTE_PAIR("route-pair", "Routing", RoutingConformanceTest.class, List.of("sender", "A", "B", "outside"),
            Set.of("select", "occupy-b", "prepare", "connect", "refuse-a", "complete", "replace-b", "retired",
                    "no-room", "cancel", "join-c"), RoutingConformanceTest::validate);

    private final String name;
    final String model;
    final Class<?> suite;
    final List<String> actors;
    private final Set<String> inputs;
    private final Configuration configuration;

    ExecutionDriver(final String name, final String model, final Class<?> suite, final List<String> actors,
                    final Set<String> inputs, final Configuration configuration) {
        this.name = name;
        this.model = model;
        this.suite = suite;
        this.actors = actors;
        this.inputs = inputs;
        this.configuration = configuration;
    }

    static ExecutionDriver named(final String name) {
        for (ExecutionDriver driver : values()) {
            if (driver.name.equals(name)) {
                return driver;
            }
        }
        throw new IllegalArgumentException("Unknown replay driver " + name);
    }

    void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(inputs.containsAll(scenario.inputs), scenario.id + " unsupported " + name + " inputs");
        configuration.validate(scenario, cycle, constants);
    }

    private static void onePlace(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct"), scenario.id + " unsupported admission variant");
        require(cycle.equals(scenario.inputs.contains("run-late") ? "stutter" : "none"), scenario.id + " unsupported cycle");
        scenario.checkConfiguration(Map.of("places", 1), Map.of("Places", 1, "Variant", "correct"), constants);
    }

    private static void successfulSend(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none"), scenario.id + " cannot replay a cycle");
        final int queue = scenario.bound("queue");
        final boolean inline = scenario.variant.equals("inline") && queue <= 1
                && scenario.inputs.equals(List.of("accept", "complete", "exit"));
        final boolean deferred = scenario.variant.equals("deferred") && queue == 0
                && scenario.inputs.equals(List.of("handoff", "complete", "exit", "notify"));
        require(inline || deferred, scenario.id + " unsupported worker configuration");
        scenario.checkConfiguration(Map.of("workers", 1, "queue", queue), Map.of("Workers", 1, "QueueCapacity", queue,
                "Guard", "All", "StopOverridesAcceptance", false, "ReleaseBeforeReporting", false), constants);
    }

    @FunctionalInterface
    private interface Configuration {
        void validate(ExecutionScenario scenario, String cycle, JsonNode constants);
    }
}
