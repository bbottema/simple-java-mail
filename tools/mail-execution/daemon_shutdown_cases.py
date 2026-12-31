"""Observe stop authority and the join of command, reply and Mailer lifetimes."""
from execution_trace import require
from scenarios import Case, Profile, Specification

SHUTDOWN = ("DaemonAdmissionDecision", "DaemonCleanup", "DaemonShutdown")


def profile(variant, actions):
    mode = "standalone" if variant == "standalone" else "~standalone"
    spec = Specification("DaemonShutdown", SHUTDOWN, rf"Init /\ {mode}", "vars", "[Next]_vars",
                         "OriginalDeadline NetworkBudget SingleCommand AcceptedWork CloseRetained LockRetained "
                         "ExitAuthority ControlIndependent",
                         "ResultStable")
    return Profile(spec, variant, {"grace": 1, "deadline": 2}, {"Fault": "none"},
                   "daemon-shutdown", "DaemonShutdownReplayTest", ("command", "observer", "control", "cleanup"),
                   actions)


CLOCK = {
    "authenticate": ("", [("AuthStop", None)]),
    "jvm": ("", [("JvmShutdown", None)]),
    "grace": ("", [("Tick", None)]),
    "repeat": ("grace remaining", [("AuthStop", 'IF GraceExpired THEN "expired" ELSE "open"'),
                                   ("UNCHANGED vars", 'IF start + 2 = now + 1 THEN "one" ELSE "reset"')]),
    "deadline": ("deadline", [("Tick", 'IF Expired THEN "expired" ELSE "open"')]),
    "watchdog": ("termination", [("(IF armed THEN Halt ELSE UNCHANGED vars)",
                                  'IF phase = "halted" THEN "halt" ELSE "none"')]),
}

SERVER = profile("embedded", {
    # Two active workers and one queued identity represent cohorts at Java's real capacities.
    "saturate": ("", [("Disconnect", None), ("Observe", None), ("QueueOriginal", None)]),
    "stop": ("control", [("AuthStop", None), ("Seal", None),
                         ("ControlReply", 'IF phase = "grace" THEN "success" ELSE "busy"')]),
    "respond": ("", [("Finish", None), ("Drain", None), ("Freeze", None)]),
    "replies": ("accepted queued commands", [("ReplyOriginal", None), ("ReplyObserver", "result"),
                                             ("ReplyRefused", "other"),
                                             ("Network", 'IF commands = 1 THEN "one" ELSE "many"')]),
    "held": ("lock", [("UNCHANGED vars", 'IF ENABLED Release THEN "free" ELSE "held"')]),
    "release": ("instance", [("Close", None), ("Release", "phase")]),
})

OVERRUN = profile("embedded", {
    **SERVER.actions,
    "grace": ("", [("Tick", None), ("Drain", None), ("Freeze", None)]),
    "release": ("command instance", [("Close", 'IF ENABLED Release THEN "free" ELSE "held"'),
                                     ("Finish", None), ("Release", "phase")]),
})


def cases():
    return [
        Case("daemon-shutdown-disconnect", "DaemonShutdown-Twice", "SingleCommand", SERVER,
             "saturation retained close", "saturate stop respond replies held release"),
        Case("daemon-shutdown-ambiguous", "DaemonShutdown-Progress", "LockRetained", OVERRUN,
             "ambiguous late-command", "saturate stop grace replies held release"),
        Case("daemon-shutdown-repeat", "DaemonShutdown-Extended", "OriginalDeadline", profile("standalone", CLOCK),
             "duplicate deadline", "authenticate grace repeat deadline watchdog"),
        Case("daemon-shutdown-jvm", "DaemonShutdown-Progress", "ExitAuthority", profile("standalone", CLOCK),
             "signal first", "jvm authenticate grace repeat deadline watchdog"),
        Case("daemon-shutdown-control", "DaemonShutdown-Progress", "ExitAuthority", profile("standalone", CLOCK),
             "control first", "authenticate jvm grace repeat deadline watchdog"),
        Case("daemon-shutdown-embedded", "DaemonShutdown-Progress", "ExitAuthority", profile("embedded", CLOCK),
             "embedded deadline", "authenticate grace repeat deadline watchdog"),
    ]


def inputs_from_trace(case, trace):
    if case.source == "DaemonShutdown-Twice":
        require(trace.actions == ["Disconnect", "Observe"], "expected a duplicate after response loss")
        # Let the retained observer and the competing identity run through stop in Java.
        return ["saturate", "stop", "respond", "replies", "held", "release"]
    require(case.source == "DaemonShutdown-Extended" and trace.actions == ["AuthStop", "Tick", "AuthStop"],
            "expected a repeated stop after time passed")
    return ["authenticate", "grace", "repeat", "deadline", "watchdog"]
