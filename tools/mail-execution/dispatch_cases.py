"""Grant expiry, unavailable pool readings and competing callback generations."""
from execution_trace import require, trigger
from scenarios import Case, Profile, Specification

POOL = Specification("PoolCheck", ("PoolCheck", "PoolReplay"), "PoolInit", "poolVars", "[PoolNext]_poolVars",
                     "GrantOwnership InspectionInputs", "RefreshAfterChange EnterWithValidPlace WakeSurvivesExpiry "
                     "ExpiryParksWithoutWake FailedCheckNeedsSignal FullRetainsDemand ValidEntry SuccessorKeepsPlace")


def read_after(*actions):
    """Offer room if the listener asks again. The model decides whether that happens."""
    return [(step, None) for step in actions] + [
        ("PositiveRead", None), ("PositiveRead", "Called"), ("FinishRead", None)
    ]


POOL_INPUTS = {
    "inspect": ("final-check", [('Answer("room")', "Checked")]),
    "expire": ("successor", [("Expire", None), ("Claim", "Claimed")]),
    "signal": ("", [("Signal", None)]),
    "wake": ("", [("Wake", None)]),
    "room": ("reply", [('Answer("room")', "AtReply"), ("FinishRead", None)]),
    "full": ("reply", [('Answer("full")', "AtReply")]),
    "failure": ("reply", [('Answer("failed")', "AtReply")]),
    "shared-full": ("reply", [('Answer("full")', "AtReply")]),
    "shared-failure": ("reply", [('Answer("failed")', "AtReply")]),
    "release": ("released", read_after("Release")),
    "opening": ("opening", read_after("Claim", "Release")),
    "recover": ("recovery", read_after("NotifyPool")),
    "restart": ("restart", read_after("Wake")),
}
RECHECK = Profile(POOL, "current", {"places": 1}, {"Variant": "current"}, "pool-recheck", "PoolRecheckTest",
                  ("listener", "successor"), POOL_INPUTS)


def rechecks():
    # Keep both orders of wake and expiry, including every position of the pool signal.
    for order in ("e", "we", "ew", "se", "es", "sew", "swe", "wes", "wse", "esw", "ews"):
        events = " ".join({"e": "expire", "w": "wake", "s": "signal"}[key] for key in order)
        source = "PoolCheck-LostWake" if order == "we" else "PoolCheck-Safety"
        rule = "WakeSurvivesExpiry" if "w" in order else "ExpiryParksWithoutWake"
        yield Case("pool-expiry-" + order, source, rule, RECHECK, "expiry final " + order,
                   f"inspect {events} room release restart")

    # The handler returns WAIT_FOR_WORK when it enters. A failed check
    # never reached the outbox, so the same wake must prompt another turn.
    for answer, rule in (("room", "ValidEntry"), ("failure", "RefreshAfterChange")):
        yield Case("pool-wake-" + answer, "PoolCheck-Safety", rule, RECHECK, "wake final " + answer,
                   f"inspect wake {answer} opening recover restart")

    for kind, rule in (("full", "FullRetainsDemand"), ("failure", "FailedCheckNeedsSignal")):
        yield Case("pool-final-" + kind, "PoolCheck-Safety", rule, RECHECK, "final " + kind,
                   f"inspect {kind} opening recover restart")
        yield Case("pool-shared-" + kind, "PoolCheck-Safety", "RefreshAfterChange", RECHECK, "shared " + kind,
                   f"shared-{kind} opening recover restart")
        yield Case("pool-expired-" + kind, "PoolCheck-Safety", rule, RECHECK, "expiry final " + kind,
                   f"inspect expire {kind} release restart")
        yield Case("pool-signal-" + kind, "PoolCheck-Safety", "RefreshAfterChange", RECHECK, "signal final " + kind,
                   f"inspect signal {kind} opening restart")


OVERLAP = Specification("Dispatch", ("Dispatch", "CallbackReplay"), "Init", "v", "[Act]_v",
                        "Bounded NoLateEntry WakeRestoresDemand", "NoLostWake RejectionWaitsForSignal FailureNeedsPool "
                        "EmptyNeedsWake ResumeRechecks CurrentEmptyParks WithdrawnStaysOut")


def probe_after(*events):
    # A probe offers an immediate empty read only if the model has demand.
    return [(event, None) for event in events] + [
        ("ProbeOffer", None), ("ProbeEntry", "ProbeResult"), ("ProbeReturn", None)
    ]


CALLBACK_INPUTS = {
    "pause": ("", [("Pause", None)]),
    "resume": ("", [("Resume", None)]),
    "start": ("first", [("Schedule(1)", None), ("Start(1)", "Running")]),
    "wake": ("", [("Wake", None)]),
    "overlap": ("overlap", [("Schedule(2)", None), ("Start(2)", "Running")]),
    "offer": ("", [("Schedule(2)", None)]),
    "reject": ("refused", [("Reject(2)", "Running")]),
    "fail-check": ("refused", [("FailCheck(2)", "Running")]),
    "probe": ("probe", probe_after()),
    "opening": ("opening", probe_after("Opening")),
    "recover": ("recovery", probe_after("PoolSignal")),
    "restart": ("restart", probe_after("Wake")),
}
for actor, slot in (("old", 1), ("fresh", 2)):
    for result in ("empty", "throw", "continue"):
        # Throwing has the same demand effect as finding no work.
        empty = "FALSE" if result == "continue" else "TRUE"
        CALLBACK_INPUTS[f"{actor}-{result}"] = (f"{actor}-left", [(f"End({slot},{empty})", "Running")])

CALLBACKS = Profile(OVERLAP, "current", {"places": 2, "parallelism": 2}, {"Limit": 2, "Variant": "current"},
                    "callbacks", "CallbackOverlapTest", ("old", "fresh"), CALLBACK_INPUTS)


def callbacks():
    # A wake after both reads began supersedes both empty answers.
    for name, events, rule in (
            ("quiet", "start overlap", "CurrentEmptyParks"),
            ("wake", "start overlap wake", "WakeRestoresDemand")):
        yield Case("callbacks-two-reads-" + name, "Dispatch-Parallel", rule, CALLBACKS,
                   "two-reads " + name, events + " old-empty fresh-empty probe opening recover restart")

    for name, inputs in (
            ("reject", "offer reject pause resume"),
            ("fail-check", "offer fail-check pause resume"),
            ("empty", "start old-empty pause resume"),
            ("overlap", "start overlap pause resume fresh-empty old-continue"),
            ("wake", "start pause wake resume old-empty")):
        rule = "ResumeRechecks" if name in ("reject", "fail-check") else "EmptyNeedsWake"
        yield Case("callbacks-resume-" + name, "Dispatch-Parallel", rule, CALLBACKS,
                   "resume " + name, inputs + " probe")

    for name, exits in (
            ("old-first", "old-empty fresh-continue"),
            ("fresh-first", "fresh-continue old-empty"),
            ("old-throw", "old-throw fresh-continue"),
            ("fresh-throw", "fresh-throw old-continue"),
            ("new-empty", "fresh-empty old-continue"),
            ("both-empty", "old-empty fresh-empty"),
            ("new-wake", "old-empty wake fresh-empty")):
        yield Case("callbacks-" + name, "Dispatch-Reach", "NoLostWake", CALLBACKS, "overlap " + name,
                   f"start wake overlap {exits} probe opening recover restart")

    for name, source, rule, events in (
            ("wake", "Lost", "NoLostWake", "start wake old-empty"),
            ("rejection", "Rejected", "RejectionWaitsForSignal", "offer reject"),
            ("late-rejection", "Parallel", "NoLostWake", "offer wake reject"),
            ("failed-pool", "Failed", "FailureNeedsPool", "offer fail-check"),
            ("pool-and-return", "Parallel", "FailureNeedsPool", "start wake offer fail-check old-continue"),
            ("pool-and-empty", "Parallel", "EmptyNeedsWake", "start offer fail-check old-empty")):
        yield Case("callbacks-" + name, "Dispatch-" + source, rule, CALLBACKS, "demand " + name,
                   events + " probe opening recover restart")


def inputs_from_trace(case, trace):
    if case.model == "PoolCheck":
        return trigger(case.source, trace)

    # TLC can choose any idle slot. Bind by the order of offers and demand
    # that each entry, rejection or return refers to the same physical slot.
    slots = {}
    events = []
    for action in trace.actions:
        verb, *params = action.split()
        if verb == "Wake" and not params:
            events.append("wake")
            continue
        require(verb in {"Schedule", "Start", "Reject", "FailCheck", "End"} and params,
                f"{case.id}: unsupported callback event {action}")
        slot = params[0]
        if verb == "Schedule":
            require(slot not in slots, f"{case.id}: repeated slot {slot}")
            slots[slot] = len(slots) + 1
        require(slot in slots, f"{case.id}: unknown callback slot {slot}")
        events.append(" ".join([verb, str(slots[slot]), *params[1:]]))

    if case.source == "Dispatch-Reach":
        require(events == ["Schedule 1", "Start 1", "wake", "Schedule 2", "Start 2"],
                f"{case.id}: changed overlap trigger {events}")
        # The witness stops with both reads active. Each case then supplies
        # its own callback outcomes, exit order and subsequent opportunities.
        return ["start", "wake", "overlap", *case.inputs.split()[3:]]

    schedules = {
        "Dispatch-Lost": (["Schedule 1", "Start 1", "wake", "End 1 True"], ["start", "wake", "old-empty"]),
        "Dispatch-Rejected": (["Schedule 1", "Reject 1"], ["offer", "reject"]),
        "Dispatch-Failed": (["Schedule 1", "FailCheck 1"], ["offer", "fail-check"]),
    }
    require(case.source in schedules, f"unsupported callback control {case.source}")
    expected, inputs = schedules[case.source]
    require(events == expected, f"{case.id}: changed trigger {events}")
    return [*inputs, "probe", "opening", "recover", "restart"]


def cases():
    return [*rechecks(), *callbacks()]
