"""The caller controls worker creation. The executor decides who still owns each turn."""
from execution_trace import require
from scenarios import Case, Profile, Specification

WORKERS = Specification("WorkerReplacement", ("WorkerReplacement",), "Init", "vars", "[Next]_vars",
                        "SoleOwner NoStrandedTurn PreserveSubmission ReplacementAvailable", "WorkerEffects")
ACTIONS = {
    "occupy": ("", [("Occupy", None)]),
    "queue": ("queued", [("Queue", "Queued")]),
    "retry": ("queued", [("Retry", "Queued")]),
    "drain": ("draining", [("Drain", "Draining")]),
    "crash": ("", [("Crash", None)]),
    "startup-failed": ("", [("FailStartup", None)]),
    "decline": ("replacement", [("Decline", "Pending")]),
    "throw": ("replacement", [("Throw", "Pending")]),
    "start": ("", [("Start", None)]),
    "rescue": ("", [("Rescue", None)]),
    "pickup": ("", [("Pickup", None)]),
    "late-throw": ("handoff", [("LateThrow", "Running")]),
    "fail-direct": ("", [("FailDirect", None)]),
    "decline-direct": ("", [("DeclineDirect", None)]),
    "run-late": ("late", [("ReserveAgain", None), ("ReplayLate", "Late"), ("ReturnReservation", None)]),
    "restart": ("", [("Restart", None)]),
    "finish": ("result", [("Finish", "Result")]),
}


def profile(queue):
    return Profile(WORKERS, "correct", {"workers": 1, "queue": queue},
                   {"QueueSize": queue, "Variant": "correct"}, "replacement", "WorkerReplacementTest",
                   ("owner", "sender", "competitor"), ACTIONS)


def cases():
    cases = []
    for name, actions, source in (
            ("declined", "queue crash decline", "Stranded"),
            ("throw-drain", "queue drain crash throw", "Safety"),
            ("replaced", "queue crash start", "Safety"),
            ("rescued", "queue crash rescue", "Safety"),
            ("startup-throw", "queue startup-failed throw", "Safety"),
            ("startup-replaced", "queue startup-failed start", "Safety"),
            ("retry-declined", "retry crash decline", "Safety"),
            ("retry-throw", "retry crash throw", "Safety"),
            ("retry-drain", "retry drain crash start", "Safety")):
        rule = "PreserveSubmission" if actions.startswith("retry") else "NoStrandedTurn"
        cases.append(Case("replacement-" + name, "WorkerReplacement-" + source, rule, profile(1),
                          "buffered " + name, "occupy " + actions + " finish"))
    for name, actions, source in (
            ("late-throw", "pickup late-throw", "Late"),
            ("direct-throw", "fail-direct", "Direct"),
            ("withdrawn", "decline-direct run-late", "Direct"),
            ("idle", "restart", "Direct")):
        cases.append(Case("replacement-" + name, "WorkerReplacement-" + source, "SoleOwner", profile(0),
                          "direct " + name, actions + " finish"))
    return cases


def inputs_from_trace(case, trace):
    # Both controls stop before the caller can see the final receipt. Always
    # carry the accepted turn through completion in the corrected model.
    triggers = {
        "WorkerReplacement-Stranded": (["Occupy", "Enqueue none", "LoseWorker exit", "Decline"],
                                        ["occupy", "queue", "crash", "decline", "finish"]),
        "WorkerReplacement-Late": (["Pickup", "LateThrow"], ["pickup", "late-throw", "finish"]),
    }
    require(case.source in triggers and trace.loop is None, "expected a finite worker control")
    events, inputs = triggers[case.source]
    require(trace.actions == events, f"{case.id}: worker handoff changed {trace.actions}")
    return inputs
