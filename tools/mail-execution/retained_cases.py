"""Two untouched messages can use different connections in a batch but share one inside a callback."""
from execution_trace import require
from scenarios import Case, Profile, Specification

RETAINED = Specification("RetainedScope", ("RetainedScope",), "ScopeInit", "scopeVars", "[ScopeNext]_scopeVars",
                         "CallbackStaysPinned ReplacementReleased OriginalMembership OnlyUntouched "
                         "RecheckGuarded DrainingKeepsAdmission ClusterChoice", "RetainedContinuation")
HANDOFF = {
    "first": ("first", [("AcceptFirst", "FirstRelay")]),
    "recover": ("", [("Recover", None)]),
    "unavailable": ("", [("RecheckFails", None)]),
    "drain": ("drain", [("DrainMiddle", "DrainStatus")]),
    "during": ("drain", [("SelectNext", None), ("DrainDuringSetup", "DrainStatus")]),
    "self-close": ("owner", [("SelectNext", None), ("TrySelfClose", "GuardStatus")]),
    "fail-release": ("", [("FailRelease", None)]),
    "busy-a": ("", [("OccupyPrimary", None)]),
    "deny-b": ("", [("DenyPeer", None)]),
    "replace-b": ("", [("ReplacePeer", None)]),
    "next": ("next", [("SelectIfNeeded", None), ("ReleasePrior", None),
                      ("ContinueIfReady", None), ("SubmitIfRead", "NextResult")]),
    "finish": ("finish", [("Finish", "ReleaseStatus")]),
}


def profile(kind, start, begin):
    actions = {**HANDOFF, start: ("", [(begin, None)])}
    return Profile(RETAINED, kind, {"emails": 2}, {"Variant": "correct"}, "retained", "RetainedScopeTest",
                   ("A", "B", "C"), actions)


CHAIN = profile("chain", "batch", "BeginBatch")
PINNED = profile("pinned", "open", "BeginCallback")
CLUSTER = profile("cluster", "batch", "BeginCluster")


def cases():
    safe = "RetainedScope-Safety"
    return [
        Case("retained-recovery", safe, "OnlyUntouched", CHAIN, "batch recheck",
             "batch first recover next finish"),
        Case("retained-drain", safe, "OnlyUntouched", CHAIN, "batch drain",
             "batch first drain next finish"),
        Case("retained-draining-recheck", "RetainedScope-Drain", "DrainingKeepsAdmission", CHAIN, "batch failed-recheck drain",
             "batch first unavailable drain next finish"),
        Case("retained-drain-recovered", safe, "ReplacementReleased", CHAIN, "batch recover drain",
             "batch first recover drain next finish"),
        Case("retained-drain-during", safe, "ReplacementReleased", CHAIN, "batch recover during-setup",
             "batch first recover during next finish"),
        Case("retained-recheck-owner", "RetainedScope-Guard", "RecheckGuarded", CHAIN, "batch recover self-wait",
             "batch first recover self-close next finish"),
        Case("retained-disposal-failure", "RetainedScope-Lost", "ReplacementReleased", CHAIN, "cleanup suppressed",
             "batch first recover fail-release next finish"),
        Case("retained-pinned", "RetainedScope-Pinned", "CallbackStaysPinned", PINNED, "callback recover",
             "open first recover drain next finish"),
        Case("retained-busy", safe, "OriginalMembership", CLUSTER, "pool busy",
             "batch first busy-a next finish"),
        Case("retained-permission", safe, "OnlyUntouched", CLUSTER, "pool refusal",
             "batch first deny-b next finish"),
        Case("retained-replacement", "RetainedScope-Rebound", "OriginalMembership", CLUSTER, "pool replacement",
             "batch first replace-b next finish"),
    ]


def inputs_from_trace(case, trace):
    # The control supplies the events around the first email. Never tell
    # the Mailer which connection to retain, publish or release.
    schedules = {
        "RetainedScope-Guard": (
            ["Begin batch", "AcceptFirst", "Recover", "SelectNext", "TrySelfClose"],
            ["batch", "first", "recover", "self-close"]),
        "RetainedScope-Drain": (
            ["Begin batch", "AcceptFirst", "RecheckFails", "DrainMiddle", "SelectNext"],
            ["batch", "first", "unavailable", "drain"]),
        "RetainedScope-Pinned": (
            ["Begin callback", "AcceptFirst", "Recover", "SelectNext"],
            ["open", "first", "recover", "drain"]),
        "RetainedScope-Lost": (
            ["Begin batch", "AcceptFirst", "Recover", "FailRelease", "SelectNext", "ReleasePrior", "Finish"],
            ["batch", "first", "recover", "fail-release"]),
        "RetainedScope-Rebound": (
            ["Begin cluster", "AcceptFirst", "ReplacePeer", "SelectNext"],
            ["batch", "first", "replace-b"]),
    }
    require(case.source in schedules, f"unknown retained control {case.source}")
    actions, inputs = schedules[case.source]
    require(trace.actions == actions, f"{case.id}: changed handoff {trace.actions}")
    # Extend the pinning case with an external close in the application gap.
    return [*inputs, "next", "finish"]
