"""Late executor effects, retry competition and delegated shutdown ownership."""
from dataclasses import replace

from execution_trace import require
from scenarios import Case, Profile, Specification, WORKER


BASE = {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False}
TURNS = replace(WORKER, model="RetryTurns", modules=("SendRetry", "RetryTurns", "RetryReplay"),
                initial="TurnInit", variables="turnVars", relation="[TurnNext]_turnVars",
                invariants=WORKER.invariants + " ObsoleteAlarm ObsoleteTask")
GUARDS = replace(WORKER, modules=("SendRetry", "RetryGuard"))

SUBMIT = [("Publish(TRUE)", None), ("EnterProvider", None)]
REFUSAL = [('ReplyWith("Temporary")', None), ("ReleaseWith(TRUE, TRUE)", None)]
RETRY = [("TimerResponds(TRUE)", None), ("CallRetryExecutor", None)]
ACCEPT = [("EnterProvider", None), ('ReplyWith("Accepted")', None), ("ReleaseWith(TRUE, FALSE)", None)]
REPORT = [("TakeReport", None), ("ReportResult", None), ("FinishCompletion", None)]
TERMINAL = ("terminal", [("UNCHANGED vars", "Terminal")])

INITIAL = ("first", SUBMIT + [REFUSAL[0], (REFUSAL[1][0], "Ticket")])
AGAIN = ("second", RETRY + [("EnterProvider", None), REFUSAL[0], (REFUSAL[1][0], "Ticket")])
CLAIM = ("claim", [("UNCHANGED vars", "Admission")])
FINAL = ("", RETRY + ACCEPT + REPORT + [("WorkerExit", None), ("ExecutorResponds(TRUE)", None)])


def turns(name, source, rule, actions, sequence):
    scheme = Profile(TURNS, name, {"attempts": 3, "waiting": 1}, {**BASE, "Fault": "none"},
                     "retry-turn", "RetryTurnTest", ("sender", "timer", "executor", "competitor"),
                     {"start": INITIAL, "finish": TERMINAL, **actions})
    return Case("retry-" + name, "RetryTurns-" + source, rule, scheme, "retry " + name,
                "start " + sequence + " finish")


def stale(name, source, rule):
    return turns(name, source, rule, {
        "repeat": AGAIN,
        "old-alarm": ("stale-alarm", [("ObsoleteTimer", "Ticket")]),
        "late-throw": ("", [("ExecutorResponds(FALSE)", None), RETRY[1]]),
        "fire": ("", [RETRY[0]]),
        "old-task": ("stale-task", [("ObsoleteCommand", "Ticket")]),
        "accept": ("", ACCEPT + REPORT + [("WorkerExit", None), ("ExecutorResponds(TRUE)", None)]),
    }, "repeat old-alarm fire late-throw old-task accept" if source == "OldAlarm"
       else "repeat fire late-throw old-task accept")


def compete(name, order):
    # The competing reservation holds the only worker across timer delivery.
    # A rejected handoff and a stopped parked send retain the same 451.
    return turns(name, "Safety", "StopAndReceipt", {
        "reserve": CLAIM,
        "reject": ("", RETRY + [("ExecutorResponds(FALSE)", None), ("WithdrawTurn", None)]),
        "cancel": ("", [("AfterDecision", None)]),
        "fire": ("", [("UNCHANGED vars", None)]),
        "finish": ("terminal", REPORT + [("UNCHANGED vars", "Terminal")]),
    }, "reserve " + order)


def guard(name, owner, reject=False):
    scheme = Profile(GUARDS, name, {"attempts": 3}, BASE, "retry-guard", "RetryTurnTest", ("A", "B", "C", "D"), {
        "start": ("", SUBMIT + REFUSAL + RETRY),
        "attempt-close": ("handoff", [(f'ReenterClose("{owner}")', "CloseStatus")]),
        "accept": ("", ACCEPT + REPORT + [("WorkerExit", None)]),
        "after-close": ("after", [("UNCHANGED vars", "AfterClose")]),
        "reject": ("", [("ExecutorResponds(FALSE)", None)]),
        "finish": ("result", ([("WithdrawTurn", None)] + REPORT if reject else []) + [("UNCHANGED vars", "GuardResult")]),
    })
    return Case("retry-guard-" + name, "SendRetry-Ends" if reject else "SendRetry-Safety",
                "CannotWaitOnSelf", scheme, "retry close " + name,
                "start attempt-close " + ("" if reject else "accept after-close ") + "reject finish")


PERMITS = Specification("RetryPermits", ("RetryPermits",), "Init", "vars", "[Next]_vars", "Balanced SameReady")
TICKETS = Profile(PERMITS, "correct", {"tickets": 3, "permits": 2}, {"Capacity": 2, "Variant": "correct"},
                  "retry-permits", "RetryPermitTest", ("first", "second", "third"), {
                      "fill": ("initial", [("Reserve(1)", None), ("Reserve(2)", "Room")]),
                      "fire": ("", [("Signal(1)", None)]),
                      "dispatch": ("", [("Dispatch", None)]),
                      "withdraw": ("waiting", [("Withdraw(1)", "Room")]),
                      "report": ("released", [("Release(1)", "Room")]),
                      "replace": ("", [("Reserve(3)", None)]),
                      "repeat": ("replacement", [("Release(1)", "Room")]),
                      "finish": ("drained", [("Release(2)", None), ("Release(3)", "Room")]),
                  })


def cases():
    return [
        Case("permits-early", "RetryPermits-Safety", "Balanced", TICKETS, "ready withdrawn reporting",
             "fill fire withdraw report replace repeat finish"),
        Case("permits-double", "RetryPermits-Safety", "Balanced", TICKETS, "dispatched withdrawal repeated-close",
             "fill fire dispatch withdraw report replace repeat finish"),
        stale("late-alarm", "OldAlarm", "ObsoleteAlarm"),
        stale("late-task", "OldTask", "ObsoleteTask"),
        turns("drain", "Safety", "TurnOwnership", {
            "reserve": CLAIM,
            "drain": ("draining", [("BeginShutdown", "DrainStatus")]),
            "repeat": AGAIN,
            "accept": ("", [("ExecutorResponds(TRUE)", None), *FINAL[1], ("FinishShutdown", None)]),
        }, "reserve drain repeat accept"),
        compete("competition", "reject"),
        compete("stop-first", "cancel fire"),
        compete("reject-first", "reject cancel"),
        guard("initiator", "A"),
        guard("middle", "B"),
        guard("destination", "C"),
        guard("unrelated", "D"),
        guard("rejected", "B", True),
    ]


def inputs_from_trace(case, trace):
    require(trace.loop is None, "expected one bounded handoff")
    if case.source == "SendRetry-Ends":
        require(trace.actions == ["Publish True", "EnterProvider", "ReplyWith Temporary", "ReleaseWith True True",
                                  "TimerResponds True", "CallRetryExecutor", "ReenterClose B"], "changed owner or retry")
        return ["start", "attempt-close", "reject", "finish"]

    require(trace.actions[:9] == ["QueueFirst", "Enter", "Refuse", "Park", "Due", "Handoff", "Enter", "Refuse", "Park"],
            "expected two temporary refusals")
    suffix = trace.actions[9:]
    if case.source == "RetryTurns-OldAlarm":
        require(suffix == ["ObsoleteTimer"], "unexpected alarm delivery")
        return ["start", "repeat", "old-alarm", "fire", "late-throw", "old-task", "accept", "finish"]
    require(case.source == "RetryTurns-OldTask" and suffix == ["Due", "LateThrow", "Handoff", "ObsoleteCommand"],
            "expected early timer delivery before the prior executor returned")
    return ["start", "repeat", "fire", "late-throw", "old-task", "accept", "finish"]
