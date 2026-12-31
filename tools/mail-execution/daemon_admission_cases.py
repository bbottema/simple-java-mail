"""Replay authenticated daemon handoffs. An observer never supplies a command result."""
from execution_trace import require
from scenarios import Case, Profile, Specification

ADMISSION = Specification("DaemonAdmission", ("DaemonAdmissionDecision", "DaemonAdmission"),
                          "Init", "vars", "[Next]_vars",
                          "OriginalOnly AcceptedSurvives Accounting Disposition ClosedDisposition CapturedOutput",
                          "ObserverReadOnly")
ORIGINAL = ["Reserve 1", "Register 1", "Enqueue 1", "Admit 1"]
TRANSFER = [("Reserve(1)", None), ("Register(1)", None), ("Enqueue(1)", None),
            ("Admit(1)", None), ("Begin(1)", "job[1]")]
OTHER = [("Reserve(2)", None), ("Register(2)", None), ("Enqueue(2)", None)]
DUPLICATE = [("Reserve(3)", None), ("Register(3)", None), ("Enqueue(3)", None)]
EVICT = [("Reply(1)", None), ("Release(1)", None), ("Evict", None)]
RESUME = [("Admit(3)", None), ("Reply(3)", "owner[3].reply"), ("Release(3)", None)]


def profile(*, spare=False, duplicate=False, other=False, queued=False, held=False, disconnected=False):
    slots, workers = (3, 2) if spare else (2, 1)
    # A queued reply waits for the sole worker to return. A queued application
    # already belongs to that executor and must run after stop.
    # In the pressure case the server returns the original slot before the
    # paused duplicate can run. The client reads that buffered response last.
    replies = ([("UNCHANGED vars", "owner[1].reply")] if held else
               [("Reply(1)", None if disconnected else "owner[1].reply"), ("Release(1)", None)])
    labels = [] if disconnected else ["originalReply"]
    if other:
        if queued:
            replies.append(("Admit(2)", None))
        else:
            if not spare:
                replies.append(("Begin(2)", None))
            replies.append(("Finish(2)", None))
        replies.extend([("Reply(2)", "owner[2].reply"), ("Release(2)", None)])
        labels.append("otherReply")
    if duplicate and not held:
        replies.extend([("Reply(3)", "owner[3].reply"), ("Release(3)", None)])
        labels.append("duplicateReply")
    replies.extend([("UNCHANGED vars", 'IF job[2] # "none" THEN "two" ELSE "one"'),
                    ("UNCHANGED vars", 'IF Held = {} /\\ free = Slots THEN "free" ELSE "held"')])
    actions = {
        "original": ("application", TRANSFER),
        "duplicate": ("shared", DUPLICATE + [("Admit(3)", "result[1]")]),
        "disconnect": ("client", [("Disconnect", 'IF 1 \\in Held THEN "held" ELSE "released"')]),
        "queue-reply": ("other", OTHER + [("UNCHANGED vars", "owner[2].phase")]),
        "overflow": ("capacity control", [("Reserve(3)", "owner[3].reply"),
                                           ("Control", 'IF control THEN "ready" ELSE "blocked"')]),
        "change": ("content", [("Reserve(3)", None), ("Change", "owner[3].reply")]),
        "other": ("other", OTHER + ([("Admit(2)", None), ("Begin(2)", "job[2]")] if spare
                                    else [("Admit(2)", "job[2]")])),
        "reject": ("duplicateRejection newRejection retained",
                   DUPLICATE[:2] + [("Reject(3)", "owner[3].reply")] +
                   OTHER[:2] + [("Reject(2)", "result[2]"), ("UNCHANGED vars", "result[1]")]),
        "stop": ("atStop", [("Stop", "result[1]")]),
        # Both sockets reach intake before STOP, their frames arrive after it.
        "prepare": ("", [("UNCHANGED vars", None)]),
        "late": ("lateDuplicate lateOriginal", [("Reserve(3)", "owner[3].reply"),
                                                ("Reserve(2)", "owner[2].reply")]),
        "finish": ("", [("Finish(1)", None)]),
        "lost": ("worker", [("Lose", "result[1]")]),
        "drain": ("afterDrain", [("Drain", "result[1]")]),
        "hold-duplicate": ("captured", DUPLICATE + [("UNCHANGED vars", "owner[3].phase")]),
        "evict": ("earlier", EVICT + RESUME),
        "revisit": ("later", [("Revisit", "later")]),
        # Inspect the ledger directly while the only reply worker is paused.
        "pressure": ("", EVICT),
        "inspect": ("later", [("Revisit", "later")]),
        "resume": ("earlier", RESUME),
        "expire": ("retention", [("Expire", "retained")]),
        "replies": (" ".join(labels + ["commands", "owners"]), replies),
    }
    return Profile(ADMISSION, "correct", {"replies": slots, "workers": workers, "waiting": 1},
                   {"Slots": slots, "Workers": workers, "Fault": "none"},
                   "daemon-admission", "DaemonAdmissionReplayTest",
                   ("original", "duplicate", "other", "control"), actions)


def cases():
    return [
        Case("daemon-admission-shared", "DaemonAdmission-Duplicate", "OriginalOnly",
             profile(duplicate=True, disconnected=True), "disconnect duplicate accepted",
             "original duplicate disconnect stop finish replies"),
        Case("daemon-admission-refused", "DaemonAdmission-RefusedReach", "AcceptedSurvives",
             profile(other=True, queued=True), "reply-queue full control",
             "original queue-reply overflow stop finish replies"),
        Case("daemon-admission-queued", "DaemonAdmission-Overwrite", "AcceptedSurvives",
             profile(other=True), "application-queue submitted",
             "original other stop finish replies"),
        Case("daemon-admission-changed", "DaemonAdmission-Spare", "OriginalOnly",
             profile(other=True, spare=True), "content spare-worker",
             "original change other stop finish replies"),
        Case("daemon-admission-rejected", "DaemonAdmission-Progress", "Accounting",
             profile(), "enqueue rejection",
             "original reject stop finish replies"),
        Case("daemon-admission-late", "DaemonAdmission-Progress", "Disposition",
             profile(), "accepted-channels closed-gate",
             "original prepare stop late finish replies"),
        Case("daemon-admission-ambiguous", "DaemonAdmission-Progress", "Disposition",
             profile(duplicate=True), "incomplete drain",
             "original duplicate lost stop drain replies"),
        Case("daemon-admission-evicted", "DaemonAdmission-Progress", "CapturedOutput",
             profile(held=True), "retained output expiry",
             "original hold-duplicate finish evict revisit expire stop replies"),
        Case("daemon-admission-expired", "DaemonAdmission-Progress", "CapturedOutput",
             profile(held=True), "captured tombstone expiry",
             "original hold-duplicate finish pressure inspect expire resume stop replies"),
    ]


def inputs_from_trace(case, trace):
    # The faults stop at the violating decision. Hold the Java worker inside
    # the handler, add the competing participant, and observe through cleanup.
    if case.source == "DaemonAdmission-Duplicate":
        require(trace.actions == ORIGINAL + ["Reserve 3", "Register 3", "Enqueue 3", "Admit 3"],
                "unexpected duplicate submission")
        return ["original", "duplicate", "disconnect", "stop", "finish", "replies"]
    if case.source == "DaemonAdmission-Overwrite":
        require(trace.actions == ORIGINAL + ["Stop"], "unexpected stop contest")
        return ["original", "other", "stop", "finish", "replies"]
    require(case.source == "DaemonAdmission-RefusedReach" and
            trace.actions == ORIGINAL + ["Begin 1", "Reserve 2", "Register 2", "Enqueue 2",
                                         "Reserve 3", "Control", "Stop"], "unexpected reply pressure")
    return ["original", "queue-reply", "overflow", "stop", "finish", "replies"]
