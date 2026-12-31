"""Scheduled changes in a live cluster. Route decisions belong to the accepted model."""
from execution_trace import require
from scenarios import Case, Profile, Specification

ROUTING = Specification("Routing", ("Routing", "RoutingReplay"), "ClusterStart", "vars", "[Next]_vars",
                        "ChoosesAvailablePeer FiniteMembership OnlyOutagesAdvance RefusalPreserved PinnedSubmission CanConnect StoppedOutcome",
                        "MembershipStaysFrozen PinnedVisit SelectionDecisions SetupEvidence SetupAfterStop LiveConnection ReplyPreserved")

# At most two remaining visits (inspect, choose, bind, prepare, setup, release),
# one budget tick, a final stage check and a healthy outside relay.
FINISH = ("result", [("FinishRoute", None)] * 16 + [("ReadResult", "Result")])
BIND = [("SelectMember", None), ("BindMember", "route.chosen")]
INPUTS = {
    "inspect": ("eligibility", [("InspectEligibility", "Eligibility")]),
    "bind": ("bound", BIND),
    "select": ("bound", [("InspectEligibility", None), *BIND]),
    "replace-b": ("", [("ReplaceB", None)]),
    "join-c": ("", [("JoinC", None)]),
    "prepare": ("", [("PrepareForVisit", None)]),
    "connect": ("", [("UNCHANGED vars", None)]),
    "occupy-b": ("", [('ChangeRoom("B")', None)]),
    "refuse-a": ("", [('Setup("Outage")', None), ("ReleaseVisit", None)]),
    "cancel": ("", [("WaitForRoom", None), ("Cancel", None)]),
    "complete": FINISH,
    "no-room": FINISH,
    "retired": FINISH,
    "strict": FINISH,
}


def profile(variant, wait=4):
    pair = variant in ("pair", "selected")
    members = 2 if pair or variant == "late" else 3
    return Profile(ROUTING, variant, {"members": members, "waitSeconds": wait},
                   {"Members": members, "Denied": variant == "strict", "WaitBudget": int(wait > 0),
                    "BRegisteredFirst": variant == "selected", "StaleOrder": False, "ForgetExclusion": False},
                   "route-pair" if pair else "route", "RoutingConformanceTest",
                   ("sender", "A", "B", "outside") if pair else ("sender", "A", "B", "C", "outside"), INPUTS)


def cases():
    return [
        Case("route-busy-before", "Routing-Stale", "ChoosesAvailablePeer", profile("cold", 0),
             "room before-preparation zero-wait", "select occupy-b prepare connect refuse-a complete"),
        Case("route-busy-during", "Routing-Safety", "ChoosesAvailablePeer", profile("warm"),
             "room during-setup reused", "select prepare connect occupy-b refuse-a complete"),
        Case("route-late-join", "Routing-Safety", "FiniteMembership", profile("late", 0),
             "membership late-join zero-wait", "select prepare connect occupy-b join-c refuse-a no-room"),
        Case("route-cancel-wait", "Routing-Safety", "PinnedSubmission", profile("late"),
             "membership late-join cancellation", "select prepare connect occupy-b join-c refuse-a cancel complete"),
        Case("route-replaced-peer", "Routing-Safety", "FiniteMembership", profile("pair"),
             "same-session unchosen subsequent-send", "select replace-b prepare connect refuse-a complete"),
        Case("route-replaced-choice", "Routing-Safety", "PinnedVisit", profile("selected"),
             "same-session chosen subsequent-send", "select replace-b prepare retired"),
        Case("route-strict-inspect", "Routing-Forgotten", "RefusalPreserved", profile("strict"),
             "same-session refusal before-binding", "inspect replace-b bind prepare connect refuse-a strict"),
        Case("route-strict-bound", "Routing-Safety", "RefusalPreserved", profile("strict"),
             "same-session refusal after-binding", "select replace-b prepare connect refuse-a strict"),
    ]


def inputs_from_trace(case, trace):
    # The first inspection, binding and preparation are observable barriers.
    # After the first refusal keep only the external replies and their order.
    # The selected relay and permission to advance remain decisions for TLC.
    require(trace.states and trace.loop is None, "expected a finite route")
    first = trace.states[0]["pool"]
    require(set(first["members"]) == set(first["free"]) == {"A", "B", "C"}
            and first["cached"] is (case.source == "Routing-Forgotten"), "unexpected initial cluster")
    ordered = []
    replies = []
    for action in trace.actions:
        if action == "Setup Outage":
            replies.append(action)
        elif action in ("InspectEligibility", "SelectMember", "BindMember", "PrepareForVisit"):
            if not replies:
                ordered.append(action)
        elif action in ("ReplaceB", "ChangeRoom B"):
            require(not replies, "the change must precede the initial refusal")
            ordered.append(action)
        else:
            require(replies and action in ("ReleaseVisit", "AdvanceStage", "CheckStrictStage"),
                    f"unmapped routing event {action}")

    if case.source == "Routing-Stale":
        require(ordered == ["InspectEligibility", "SelectMember", "BindMember", "ChangeRoom B", "PrepareForVisit"]
                and len(replies) == 1 and trace.actions[-1] == "SelectMember",
                "the busy peer no longer filled before preparation")
        return ["select", "occupy-b", "prepare", "connect", "refuse-a", "complete"]
    if case.source == "Routing-Forgotten":
        require(ordered == ["InspectEligibility", "ReplaceB", "SelectMember", "BindMember", "PrepareForVisit"]
                and len(replies) == 2 and trace.actions[-2:] == ["AdvanceStage", "CheckStrictStage"],
                "the refused member no longer left between inspection and selection")
        return ["inspect", "replace-b", "bind", "prepare", "connect", "refuse-a", "strict"]
    raise ValueError(f"unmapped routing control {case.source}")
