"""Exercise route eligibility, the initiating lifetime and interruptions through cleanup."""
from dataclasses import replace

from execution_trace import require
from scenarios import Case, Profile, Specification

POOLED_SPEC = Specification("PooledDiagnostic", ("ExecutionDependencies", "PooledDiagnostic"),
                            "Initial", "state", "[Step]_state", "NoNestedWait NoStaleRefusal Ownership", "RefusalPreservesOwner")


def pooled_cases():
    for mode, name, source, places, order in (
            ("own", "own-lease", "OwnWait", 1, "open request return later"),
            ("busy", "busy-turn", "BusyTurn", 1, "open compete request return health later"),
            ("reserved", "last-place", "ReserveWait", 1, "reserve setup compete request handoff return health later"),
            ("allocator", "spare-place", "AllocatorWait", 2, "reserve setup compete request handoff return health later")):
        constants = {"Arrangement": "self", "CloseMode": "wait", "OtherWork": False,
                     "Fault": "none", "Mode": mode, "Rule": "guard"}
        profile = Profile(POOLED_SPEC, mode, {"connections": places}, constants, "pooled-diagnostic",
                          "PooledDiagnosticReplayTest", ("borrower", "health"), {
                              "reserve": ("", [("Reserve", None)]),
                              "setup": ("", [("BeginSetup", None)]),
                              "handoff": ("", [("EndSetup /\\ setup' = \"handed\"", None)]),
                              "open": ("", [("Open", None)]),
                              "compete": ("", [("Compete", None)]),
                              "request": ("nested", [("Request", "nested")]),
                              "return": ("", [("HandBack", None)]),
                              "health": ("", [("HealthDone", None)]),
                              "later": ("health later", [("CheckAgain", "health"), ("UNCHANGED state", "later")]),
                          })
        yield Case("diagnostic-" + name, "PooledDiagnostic-" + source, "BorrowerReturns", profile,
                   "pooled " + mode, order, "stutter")


CAPTURE_SPEC = Specification("ProbeCapture", ("ProbeCapture",), "Init", "vars", "[Step]_vars", "NoCycle NoReentry ReaderReleased ReaderProtected")
CAPTURE = Profile(CAPTURE_SPEC, "correct", {"checks": 2}, {"Guard": True},
                  "probe-capture", "ProbeCaptureReplayTest", ("caller", "other"), {
                      "capture": ("", [("Capture", None)]),
                      "acquire": ("", [("Acquire", None)]),
                      "nested": ("nested", [("Reenter", "nested")]),
                      "return": ("", [("Return", None)]),
                      "verify": ("checks", [("Verify", "check")]),
                  })


STARTUP_SPEC = Specification("ProbeStartup", ("ProbeStartup",), "Init", "vars", "[Next]_vars",
                             "PickupFinal RejectionPublished NoDiscardedEffects NoLateCredentials NoLateConnect "
                             "NoLateCommand SetupContinues StopBeforePeer PeerEligible OnlyAfterWorker LocalStop RestoredOnExit NoEarlyPeer ConnectedCommand SuppliedToken",
                             "LocalProgress TerminalStable CleanupBeforeDecision PublishedOnce NoInvalidIO ClaimPreserved "
                             "WorkerStep HealthyToken HealthyConnect NoSetupEscape")
STARTUP = Profile(STARTUP_SPEC, "correct", {"routes": 2}, {"Fault": "none"},
                  "probe-startup", "ProbeStartupTest", ("caller", "worker", "supplier"), {
                      "pickup": ("", [("Pickup", None)]),
                      "reject": ("", [("Reject", None)]),
                      "interrupt": ("", [("Interrupt", None)]),
                      "token": ("", [("RequestToken", None)]),
                      "source": ("", [("ReadSource", None)]),
                      "fail": ("", [("TokenFailure", None)]),
                      "translate": ("", [("Translate", None)]),
                      "ready": ("", [("TokenReady", None)]),
                      "connect": ("", [("Connect", None)]),
                      "local": ("", [("BeginLocal", None)]),
                      "session": ("", [("VerifySession", None)]),
                      "settings": ("", [("ReadSettings", None)]),
                      "capture": ("", [("Capture", None)]),
                      "validate": ("", [("Validate", None)]),
                      "prepare": ("", [("Prepare", None)]),
                      "support": ("", [("Support", None)]),
                      "relay": ("connection", [("OpenRelay", "connection")]),
                      "draft": ("", [("InspectDraft", None)]),
                      "invalid": ("", [("Invalid", None)]),
                      "discover": ("", [("Discover", None)]),
                      "reply": ("", [("SetupReply", None)]),
                      "write": ("command", [("SetupWrite", "command")]),
                      "cleanup": ("", [("Cleanup", None)]),
                      "peer": ("next outcome", [("Decide", "other"), ("Exit", "outcome")]),
                      "decide": ("", [("Decide", None), ("Exit", None)]),
                      "task": ("work outcome", [("UNCHANGED vars", "work"), ("UNCHANGED vars", "outcome")]),
                      "routes": ("credentials next outcome", [("UNCHANGED vars", "credentials"),
                                                              ("UNCHANGED vars", "other"), ("UNCHANGED vars", "outcome")]),
                      "socket": ("credentials connection outcome", [("UNCHANGED vars", "credentials"),
                                                                    ("UNCHANGED vars", "connection"), ("UNCHANGED vars", "outcome")]),
                  })

HANDOFF = Specification("ProbeHandoff", ("ProbeHandoff",), "Init", "vars", "[Next]_vars",
                        "NoInterruptedProbe NoRetiredProbe InspectionRetained ClosedBeforeReturn StopPreserved ReplyPreserved NormalResult "
                        "NoLatePeer EligiblePeer NoRetiredPeer EveryFinding AllSucceeded DestinationPending "
                        "WaitForRelease InterruptEvidence RestoredOnExit")
PROBE = Profile(replace(HANDOFF, initial=r"Init /\ ~captured"), "correct", {"recipients": 1}, {"Fault": "none"},
                "probe", "ProbeHandoffTest", ("caller", "relay"), {
                    "interrupt": ("", [("Interrupt", None)]),
                    "retire": ("", [("Retire", None)]),
                    "shutdown": ("during", [("RequestClose", "shutdown")]),
                    "member": ("", [("CloseMember", None)]),
                    "drain": ("after", [("Drain", "shutdown")]),
                    "release": ("", [("Release", None)]),
                    "admit": ("", [("Enter", None)]),
                    "reply": ("", [("Receive", None)]),
                    "reset": ("", [("Reset", None)]),
                    "close": ("", [("Close", None)]),
                    "consume": ("", [("Consume", None)]),
                    "peer": ("peer", [("CheckPeer", "peer")]),
                    "return": ("", [("Return", None)]),
                    "finish": ("", [("Finish", None)]),
                    # The destination has returned and the initiator has released its scope.
                    # Read the destination and the all-route decision independently.
                    "report": ("recipient reset destination outcome", [("Publish", "reply"),
                                                                       ("UNCHANGED vars", "reset"),
                                                                       ("UNCHANGED vars", "destination"),
                                                                       ("UNCHANGED vars", "result")]),
                })


# Fix the captured list before the first event. A driver must not choose a shorter
# list after observing that an earlier owner closed.
WITH_PEER = replace(PROBE, spec=replace(HANDOFF, initial=r"Init /\ captured"))


def cases():
    return [
        *pooled_cases(),
        Case("probe-nested-capture", "ProbeCapture-Wait", "NoCycle", CAPTURE, "capture competing-check",
             "capture acquire nested return verify"),
        Case("probe-session", "ProbeStartup-Settings", "NoLateConnect", STARTUP, "settings before-validation",
             "pickup session interrupt settings validate prepare support relay peer"),
        Case("probe-inline", "ProbeStartup-Inline", "PickupFinal", STARTUP, "inline late-rejection",
             "pickup token fail decide reject task"),
        Case("probe-rejected", "ProbeStartup-Rejected", "PickupFinal", STARTUP, "rejected late-worker",
             "reject pickup task"),
        Case("probe-before-token", "ProbeStartup-Credentials", "NoLateCredentials", STARTUP, "session before-token",
             "pickup interrupt token decide routes"),
        Case("probe-token-source", "ProbeStartup-Source", "NoLateCredentials", STARTUP, "provider fixed-token",
             "pickup interrupt source token decide routes"),
        Case("probe-token-failure", "ProbeStartup-Token", "StopBeforePeer", STARTUP, "token cause next-route",
             "pickup token interrupt fail translate decide routes"),
        Case("probe-before-connect", "ProbeStartup-Connect", "NoLateConnect", STARTUP, "token before-connect",
             "pickup token interrupt ready connect decide socket"),
        Case("probe-invalid-interrupted", "ProbeStartup-Invalid", "StopBeforePeer", STARTUP, "draft interrupted lookup",
             "pickup draft interrupt invalid discover peer"),
        Case("probe-invalid-continue", "ProbeStartup-InvalidReach", "NoVisitAfterInvalid", STARTUP, "draft ordinary lookup",
             "pickup draft invalid discover peer"),
        Case("probe-capture", "ProbeStartup-Capture", "NoLateConnect", STARTUP, "capture next-route",
             "pickup local interrupt capture validate prepare support relay peer"),
        Case("probe-address", "ProbeStartup-Address", "NoLateConnect", STARTUP, "validator next-address",
             "pickup local capture interrupt validate prepare support relay peer"),
        Case("probe-prepared", "ProbeStartup-Prepared", "NoLateConnect", STARTUP, "sender before-discovery",
             "pickup local capture validate interrupt prepare support relay peer"),
        Case("probe-support", "ProbeStartup-Support", "NoLateConnect", STARTUP, "support before-adapter",
             "pickup local capture validate prepare interrupt support relay peer"),
        Case("probe-local-continue", "ProbeStartup-LocalReach", "NoLocalVisit", STARTUP, "uninterrupted local",
             "pickup local capture validate prepare support relay peer"),
        Case("probe-setup-interrupted", "ProbeStartup-Command", "NoLateCommand", STARTUP, "setup interrupted auth",
             "pickup token ready connect interrupt reply write cleanup peer"),
        Case("probe-setup-continue", "ProbeStartup-CommandReach", "NoHealthySetup", STARTUP, "setup uninterrupted auth",
             "pickup token ready connect reply write cleanup peer"),
        Case("probe-wait", "ProbeHandoff-Early", "NoInterruptedProbe", PROBE, "blocked before-login",
             "interrupt release admit finish report"),
        Case("probe-retired", "ProbeHandoff-Retired", "NoRetiredProbe", PROBE, "blocked intermediate-owner",
             "retire release admit finish report"),
        Case("probe-admission-interrupt", "ProbeHandoff-AdmissionInterrupt", "NoInterruptedProbe", PROBE,
             "lifecycle before-login", "release interrupt admit finish report"),
        Case("probe-admission-retired", "ProbeHandoff-AdmissionRetired", "NoRetiredProbe", PROBE,
             "lifecycle intermediate-owner", "release retire admit finish report"),
        Case("probe-drain", "ProbeHandoff-Drain", "InspectionRetained", PROBE, "blocked initiator-close",
             "shutdown release admit finish report drain"),
        Case("probe-reply", "ProbeHandoff-Late", "StopPreserved", PROBE, "outstanding last-recipient",
             "release admit interrupt reply reset close return finish report"),
        Case("probe-reset", "ProbeHandoff-Reset", "StopPreserved", PROBE, "interrupted reset",
             "release admit reply interrupt reset close return finish report"),
        Case("probe-close", "ProbeHandoff-Close", "StopPreserved", PROBE, "interrupted close",
             "release admit reply reset interrupt close return finish report"),
        Case("probe-return", "ProbeHandoff-Return", "StopPreserved", PROBE, "interrupted returning-scope",
             "release admit reply reset close interrupt return finish report"),
        Case("probe-finish", "ProbeHandoff-Finish", "StopPreserved", PROBE, "interrupted initiator-release",
             "release admit reply reset close return interrupt finish report"),
        Case("probe-admitted-retirement", "ProbeHandoff-AdmittedReach", "NoAdmittedRetirement", PROBE,
             "admitted intermediate-owner", "release admit retire reply reset close return finish report"),
        Case("probe-stop-peer", "ProbeHandoff-Peer", "NoLatePeer", WITH_PEER, "interrupted cleanup peer",
             "release admit interrupt reply reset consume return peer finish report"),
        Case("probe-visit-peer", "ProbeHandoff-PeerReach", "NoHealthyPeer", WITH_PEER, "uninterrupted cleanup peer",
             "release admit reply reset close return peer finish report"),
        Case("probe-close-stage", "ProbeHandoff-SharedReach", "NoSharedClosure", WITH_PEER,
             "shared-stage retired", "release admit reply reset retire close return peer finish report"),
        Case("probe-close-initiator", "ProbeHandoff-InitiatorReach", "NoInitiatorClosure", WITH_PEER,
             "initiator draining", "release admit reply reset shutdown close return peer finish report drain"),
        Case("probe-close-member", "ProbeHandoff-MemberReach", "NoMemberClosure", WITH_PEER,
             "former-member independent", "release admit reply reset member close return peer finish report"),
        Case("probe-normal", "ProbeHandoff-Progress", "NormalResult", PROBE, "uninterrupted cleanup",
             "release admit reply reset close return finish report"),
    ]


def inputs_from_trace(case, trace):
    if case.model == "ProbeCapture":
        require(trace.actions == ["Capture", "Acquire", "Reenter"], "expected the settings monitor and the diagnostic turn")
        return "capture acquire nested return verify".split()
    if case.model == "PooledDiagnostic":
        # Replay the request at the observed wait. Only the faulty implementation
        # can get past that decision to take the monitor or wait for the lease.
        if case.profile.variant in {"reserved", "allocator"}:
            require(trace.actions == ["Reserve", "BeginSetup", "Compete", "Request"], "expected setup before lease pickup")
            blocked = trace.states[-1]
            expected = "pool" if case.profile.variant == "reserved" else "allocator"
            require(blocked["health"] == expected and blocked["setup"] == "callback" and not blocked["leases"],
                    f"expected a check waiting on {expected} before lease pickup")
            return "reserve setup compete request handoff return health later".split()
        if case.source == "PooledDiagnostic-OwnWait":
            require(trace.actions == ["Open", "Request", "TakeTurn"], "expected a claim for the caller's own connection")
            return "open request return later".split()
        require(trace.actions == ["Open", "Compete", "Request"], "expected a competing health check before the probe")
        return "open compete request return health later".split()
    if case.model == "ProbeStartup":
        # A bad control can stop before Java observes the final permission to continue.
        mapping = {"Pickup": "pickup", "Reject": "reject", "Interrupt": "interrupt", "RequestToken": "token",
                   "ReadSource": "source", "VerifySession": "session", "Callback settings address": "settings",
                   "TokenFailure": "fail", "Translate": "translate", "TokenReady": "ready", "Connect": "connect",
                   "BeginLocal": "local", "Callback capture address": "capture", "Callback address metadata": "validate",
                   "Callback metadata support": "prepare", "Callback support localReady": "support", "OpenRelay": "relay",
                   "InspectDraft": "draft", "Invalid": "invalid", "Discover": "discover",
                   "SetupReply": "reply", "SetupWrite": "write", "Cleanup": "cleanup",
                   "Decide": "peer" if {"Invalid", "SetupWrite", "OpenRelay"}.intersection(trace.actions) else "decide"}
        endings = {"Inline": ["task"], "Rejected": ["task"], "Credentials": ["decide", "routes"],
                   "Settings": ["peer"], "Source": ["decide", "routes"], "Token": ["routes"], "Connect": ["decide", "socket"],
                   "Capture": ["peer"], "Address": ["peer"], "Prepared": ["peer"], "Support": ["peer"], "LocalReach": [],
                   "Invalid": [], "InvalidReach": [], "Command": ["cleanup", "peer"], "CommandReach": []}
        # A single driver input completes the decision and the caller's exit. Never silently drop an early exit.
        actions = trace.actions
        if "Decide" in actions:
            index = actions.index("Decide")
            require(actions[index + 1:index + 2] == ["Exit"], f"{case.id}: missing exit after the routing decision")
            actions = actions[:index + 1] + actions[index + 2:]
        return [mapping[action] for action in actions] + endings[case.source.split("-")[1]]
    # "admit" lets the lifecycle decision run. Only the Mailer decides whether the exchange starts.
    actions = trace.actions
    if case.source == "ProbeHandoff-Drain":
        # The faulty model ends before the competing check returns. Let that check
        # finish in Java and observe when the initiating Mailer can actually drain.
        require(actions == ["RequestClose", "Drain"], "unexpected premature drain")
        return ["shutdown", "release", "admit", "finish", "report", "drain"]
    require(actions.count("Release") == 1 and actions.count("Enter") == 1
            and actions.index("Release") < actions.index("Enter"), "unexpected monitor handoff")
    if case.source == "ProbeHandoff-InitiatorReach":
        # Publication and completion of the close may occur in either order after Finish.
        actions = [*actions, "Drain"]
    if actions[-1] in {"Enter", "CheckPeer"}:
        # A control can end at admission or the next connection. The real inspection
        # still has to release the initiator and publish its result.
        actions = [*actions, "Finish", "Publish"]
    mapping = {"Release": "release", "Enter": "admit", "Interrupt": "interrupt", "Retire": "retire",
               "RequestClose": "shutdown", "CloseMember": "member", "Drain": "drain",
               "Receive": "reply", "Reset": "reset", "Close": "close", "Return": "return",
               "Consume": "consume", "CheckPeer": "peer", "Finish": "finish", "Publish": "report"}
    require(all(action in mapping for action in actions), "unexpected diagnostic action")
    return [mapping[action] for action in actions]
