"""Who can publish the next connection result and who can try the relay?"""
from execution_trace import require
from scenarios import Case, Profile, Specification


RECOVERY = Specification("Recovery", ("Recovery",), "Init", "vars", "[Next]_vars",
                         "ExclusiveRecheck WaitForDisposal", "OlderCannotOverrule RightToRecheck CurrentSuccess Settlement")
ACTIONS = {
    "outage": ("incident", [("Outage", "relay.status")]),
    "due": ("eligible", [("Due", "relay.status")]),
    "claim-a": ("first", [("ClaimA", "relay.a")]),
    "claim-b": ("second", [("ClaimB", "relay.b")]),
    "compete": ("winner", [("Compete", None), ("Compete", "Owner")]),
    "cancel-a": ("released", [("CancelA", "relay.status")]),
    "connected-a": ("first-reply", [("ConnectedA", "relay.status")]),
    "connected-b": ("second-reply", [("ConnectedB", "relay.status")]),
    "background-failed": ("allocation", [("BackgroundFailed", "relay.status")]),
    "background-connected": ("allocation", [("BackgroundConnected", "relay.status")]),
    "independent": ("independent", [("Independent", "relay.status")]),
    "recheck-failed": ("failed-visit", [("RecheckFailed", "relay.status")]),
    "dispose": ("physical-failure", [("Dispose", "relay.status")]),
    "settle": ("settled", [("Settle", "relay.status")]),
    "cleanup-failed": ("settled", [("CleanupFailed", "relay.status")]),
    "cancel-setup": ("settled", [("CancelSetup", "relay.status")]),
}
PROFILE = Profile(RECOVERY, "correct", {"claimants": 2, "background": 1}, {"Variant": "correct"},
                  "recovery", "RecoveryConformanceTest", ("a", "b", "background"), ACTIONS)


def cases():
    return [
        Case("recovery-late-failure", "Recovery-Late", "OlderCannotOverrule", PROFILE, "background resumed",
             "outage due claim-a connected-a background-failed"),
        Case("recovery-late-success", "Recovery-Safety", "OlderCannotOverrule", PROFILE, "background claimed",
             "outage due claim-a background-connected connected-a"),
        Case("recovery-before-due", "Recovery-Safety", "OlderCannotOverrule", PROFILE, "background cooling",
             "outage background-connected"),
        Case("recovery-owner", "Recovery-Twin", "ExclusiveRecheck", PROFILE, "due competitor",
             "outage due claim-a claim-b connected-a"),
        Case("recovery-race", "Recovery-Safety", "ExclusiveRecheck", PROFILE, "due simultaneous",
             "outage due compete"),
        Case("recovery-cancel", "Recovery-Safety", "OlderCannotOverrule", PROFILE, "late cancelled replaced",
             "outage due claim-a cancel-a claim-b connected-a connected-b"),
        Case("recovery-backoff", "Recovery-Safety", "ExclusiveRecheck", PROFILE, "repeated deferred",
             "outage due claim-a recheck-failed claim-b"),
        Case("recovery-independent", "Recovery-Safety", "OlderCannotOverrule", PROFILE, "independent late",
             "outage due claim-a independent connected-a background-failed"),
        Case("recovery-settled", "Recovery-Early", "WaitForDisposal", PROFILE, "pool settled",
             "dispose settle"),
        Case("recovery-cleanup-failed", "Recovery-Safety", "WaitForDisposal", PROFILE, "pool disposal-failure",
             "dispose cleanup-failed"),
        Case("recovery-setup-cancel", "Recovery-Safety", "WaitForDisposal", PROFILE, "pool cancellation",
             "dispose cancel-setup"),
    ]


def inputs_from_trace(case, trace):
    if case.source == "Recovery-Early":
        require(trace.actions == ["Dispose"], "expected the physical failure before disposal returned")
        return ["dispose", "settle"]
    require(trace.actions[:2] == ["Outage", "Due"], "expected an incident due for recheck")
    events = trace.actions[2:]
    # The first claimant is named a regardless of which TLC explored first.
    # Do not carry either of the faulty observations into the Java outcome.
    require(events and events[0] in ("Claim a", "Claim b"), "expected a claimant")
    first = events[0][-1]
    if case.source == "Recovery-Late":
        require(events[1:] == [f"Connected {first}", "BackgroundFailed"], "expected a late allocation failure")
        return ["outage", "due", "claim-a", "connected-a", "background-failed"]
    require(case.source == "Recovery-Twin" and events[1:] == ["Claim b" if first == "a" else "Claim a"],
            "expected competition for a single visit")
    return ["outage", "due", "claim-a", "claim-b", "connected-a"]
