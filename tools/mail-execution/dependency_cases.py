"""Drive two public sends through lifecycle entry, executor handoff and shutdown."""
from execution_trace import require
from joint_cases import steps
from scenarios import Case, Profile, Specification


SPEC = Specification("ExecutionDependencies", ("ExecutionDependencies",), "Init", "vars", "[Advance]_vars",
                     "Safe CorrectLifetime CloseMeansDrained WorkerTerminated ProperRefusal DrainedBeforeTermination",
                     "CloseDecision")
PEER = 'Admit("otherSend") Enqueue("otherSend")'
RUN_PEER = PEER + ' Start("otherSend")'
FINISH_PEER = 'Accept("otherSend") Finish("otherSend")'
OBSERVE = 'Admit("observed") Enqueue("observed") Start("observed") Accept("observed")'
REPORT = 'Start("observed") Retain("observed") Accept("observed")'
LEAVE = 'Return Finish("observed")'
QUEUE_RETRY = 'Resume Enqueue("otherSend")'

ACTIONS = {
    "observe": steps(OBSERVE),
    "borrow": steps(PEER, "peer", "PeerState"),
    "independent": steps(RUN_PEER, "peer", "PeerState"),
    "prior": steps(RUN_PEER + " " + FINISH_PEER, "peer", "PeerState"),
    "guard": steps("CallClose", "close", "CloseResult"),
    "delegate": steps(RUN_PEER + ' Retain("otherSend") Admit("observed") Enqueue("observed")'),
    "refuse": steps("Park " + REPORT + " Due " + QUEUE_RETRY, "peer", "PeerState"),
    "timer": steps("Park " + REPORT, "peer", "PeerState"),
    "due": steps("Park " + REPORT + " Due", "peer", "PeerState"),
    "fire": steps("Due"),
    "queue": steps(QUEUE_RETRY),
    "accept": steps(FINISH_PEER + " " + REPORT, "peer", "PeerState"),
    "async": steps("CallClose", "close", "CloseResult"),
    "wait": steps("CallClose"),
    "release": steps(FINISH_PEER),
    "drain": steps("Drain Terminate", "close", "CloseResult"),
    "resume": steps(LEAVE + ' Start("otherSend") Retain("otherSend")', "provider", "CloseResult"),
    "finish": steps(FINISH_PEER + " Drain Terminate"),
    "settle": steps(LEAVE + ' Start("otherSend") ' + FINISH_PEER + " Drain Terminate"),
    "continue": steps(LEAVE + ' Start("otherSend") ' + FINISH_PEER),
    "return": steps(LEAVE),
    "terminate": steps("Drain " + LEAVE + " Terminate"),
    "check": ("result", [("UNCHANGED vars", "FinalState")]),
}


def cases():
    yield from shared_close_cases()
    for name, arrangement, source, inputs in (
            ("self", "self", "Self", "observe independent guard release return"),
            ("independent", "separate", "Independent", "observe independent wait release drain return"),
            ("accepted", "accepted", "Accepted", "delegate accept wait drain return"),
            ("borrowed-async", "borrowed", "Borrowed", "observe borrow async settle"),
            ("borrowed", "borrowed", "Guarded", "observe borrow guard continue"),
            ("owner", "owner", "Worker", "prior observe guard return"),
            ("borrower", "borrowerSelf", "Operation", "prior observe guard return"),
            ("idle", "idle", "Idle", "prior observe wait drain return"),
            ("owner-async", "owner", "WorkerAsync", "prior observe async terminate"),
            ("retry-async", "retry", "Retry", "delegate refuse async resume finish"),
            ("retry-timer", "retry", "RetryAsync", "delegate timer async fire queue resume finish"),
            ("retry-due", "retry", "RetryAsync", "delegate due async queue resume finish")):
        settings = {"Arrangement": arrangement, "CloseMode": "async" if "async" in inputs.split() else "wait",
                    "Fault": "none", "OtherWork": False}
        profile = Profile(SPEC, arrangement, {"workers": 1, "queue": 1, "emails": 2}, settings, "close",
                          "ExecutionDependenciesTest", ("initiator", "participant", "observer"), ACTIONS)
        cycle = "stutter" if source in {"Borrowed", "Retry"} else "none"
        yield Case("close-" + name, "ExecutionDependencies-" + source, "ObserverReturns", profile,
                   "inline " + arrangement, inputs + " check", cycle)


def shared_close_cases():
    shared = Specification("SharedClose", ("SharedClose",), "Init", "vars", "[Move]_vars",
                           "NoLostPermit", "NoUnnecessaryRefusal WorkerOutcome AdmissionOrder")
    actions = {
        "same": steps('Queue("B")'),
        "siblings": steps('Queue("B") Queue("C")'),
        "first": steps("Wait(1)", "first", "FirstCaller"),
        "second": steps("Reject(2)", "second", "SecondCaller"),
        "run-b": steps('Start("B") Finish("B") Leave(1)'),
        "run-c": steps('Start("C") Finish("C")'),
        "check": ("result", [("UNCHANGED vars", "BothDone")]),
    }
    for mode in ("same", "siblings", "draining"):
        targets = 1 if mode == "same" else 2
        profile = Profile(shared, mode, {"workers": 2, "queue": 2, "targets": targets},
                          {"Mode": mode, "Fault": "none"}, "shared-close", "SharedCloseTest",
                          ("first", "second", "executor"), actions)
        inputs = "same first second run-b check" if mode == "same" else "siblings first second run-b run-c check"
        yield Case("close-shared-" + mode, "SharedClose-" + mode.title(), "Settles", profile,
                   "inline competing " + mode, inputs)


def inputs_from_trace(case, trace):
    """Keep the original arrivals. Replay asynchronous close without waiting in the callback."""
    require(trace.loop and trace.loop["kind"] == "stutter", "expected a blocked callback")
    end = trace.states[-1]
    require(end["observer"] == "waiting" and end["shutdown"] == "draining" and end["queue"] == ["otherSend"],
            "missing the queued dependency")
    if case.source == "ExecutionDependencies-Borrowed":
        require(trace.actions == ["Admit observed", "Enqueue observed", "Start observed", "Accept observed",
                                  "Admit otherSend", "Enqueue otherSend", "CallClose"]
                and end["executorB"] == "A", "expected the peer on the observer's worker")
        return "observe borrow async settle check".split()
    if case.source == "ExecutionDependencies-Retry":
        # The first queued turn belongs to the original send. Only the second is a retry.
        before, after = trace.actions[:6], trace.actions[6:]
        handoff = ["Due", "Resume", "Enqueue otherSend"]
        require(before == ["Admit otherSend", "Enqueue otherSend", "Start otherSend", "Retain otherSend",
                           "Admit observed", "Enqueue observed"] and after and after[0] == "Park"
                and [a for a in after if a in handoff] == handoff
                and [a for a in after if a not in handoff] == ["Park", "Start observed", "Retain observed",
                                                               "Accept observed", "CallClose"]
                and after.index("Start observed") < after.index("Enqueue otherSend")
                and end["executorB"] == "B" and end["retained"] == ["otherSend"], "expected a retained retry")
        # This historical replay holds the callback until queue entry. The timer and due
        # variants above exercise the other shutdown orders as independent schedules.
        return "delegate refuse async resume finish check".split()
    raise ValueError(f"{case.id}: unknown shutdown control")
