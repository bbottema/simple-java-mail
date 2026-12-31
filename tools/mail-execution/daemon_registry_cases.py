"""Replay shutdown against actual registry entries, including a reused profile."""
from dataclasses import replace

from execution_trace import require
from scenarios import Case, Profile, Specification

REGISTRY = Specification("DaemonMailerRegistry", ("DaemonCleanup", "DaemonMailerRegistry"),
                         "Init", "vars", "[Next]_vars",
                         "UniqueFactory Capacity FrozenOwnership EntryIdentity StableJoin",
                         "EligibleBorrow EligibleRetirement ContinuedSearch")


def retire(entry):
    # Shutdown removes a pending factory too. A ready peer gets its own close.
    steps = [(f'(IF "{entry}" \\in lookup THEN Force("{entry}") ELSE UNCHANGED vars)', None)]
    if entry != "A":
        steps += [(f'(IF "{entry}" \\in made THEN {action}("{entry}") ELSE UNCHANGED vars)', None)
                  for action in ("Start", "Finish")]
    return steps


JOIN = ("UNCHANGED vars", 'IF Joined THEN "done" ELSE "waiting"')
PROFILE = Profile(REGISTRY, "correct", {"capacity": 2}, {"Fault": "none"},
                  "daemon-registry", "DaemonMailerRegistryReplayTest", ("command", "registry", "shutdown"), {
    "begin": ("pending", [('Register("A")', 'Lookup("A")')]),
    "shutdown": ("shutdown", [("Freeze", None)] + retire("A") + retire("B") + retire("R") + retire("C") + [JOIN]),
    "succeed": ("factory", [('Construct("A")', None), ('Start("A")', None),
                            ('Finish("A")', 'IF Ready("A") THEN "leased" ELSE "refused"')]),
    "fail": ("factory", [("Fail", 'IF "A" \\in made THEN "constructed" ELSE "failed"')]),
    "idle": ("", [('Register("A")', None), ('Construct("A")', None),
                  ('Acquire("A")', None), ('Release("A")', None)]),
    "interrupt": ("removed", [("Sweep", None), ('Start("A")', None), ('Interrupt("A")', 'Lookup("A")')]),
    "replace": ("replacement", [('Register("R")', None), ('Construct("R")', None),
                               ('Acquire("R")', 'Lookup("R")')]),
    "cleanup": ("afterCleanup", [('Finish("A")', 'IF stopping THEN "closed" ELSE Lookup("R")')]),
    "hold-peer": ("pending", [('Register("B")', 'Lookup("B")')]),
    "contend": ("removed peer", [("Snapshot", None), ("Search", None), ('Start("A")', 'Lookup("A")'),
                               ('Construct("B")', None), ('Acquire("B")', 'Lookup("B")')]),
    "interrupt-capacity": ("removed peer contender", [
        ("Snapshot", None), ("Search", None), ('Start("A")', None), ('Interrupt("A")', None),
        ("Reserve", None), ("Publish", 'Lookup("A")'), ('Construct("B")', None),
        ('Acquire("B")', 'Lookup("B")'), ('Construct("C")', None), ('Acquire("C")', None),
        ('Release("C")', 'Lookup("C")')]),
    "release": ("contender", [('Finish("A")', None), ("Reserve", None), ("Publish", "scan")]),
    "drain": ("drain closes", [("UNCHANGED vars", "Drain"), ("UNCHANGED vars", "Closes")]),
})

# Hold both factories until the registry has forced their removal. Fail
# the second close before letting the first factory return its Mailer.
EARLY_FAILURE = replace(PROFILE, actions={
    **PROFILE.actions, "fail-peer": ("", [('Register("B")', None)]),
    "shutdown": ("shutdown", [("Freeze", None), ('Force("A")', None), ('Force("B")', None),
                              ('Construct("B")', None), ('Start("B")', None), ("FailClose", None), JOIN]),
})


def cases():
    return [
        Case("registry-late", "DaemonMailerRegistry-LateReach", "EntryIdentity", PROFILE,
             "factory forced", "begin shutdown succeed drain"),
        Case("registry-failed", "DaemonMailerRegistry-FailedReach", "Capacity", PROFILE,
             "failure forced", "begin shutdown fail drain"),
        Case("registry-interrupted", "DaemonMailerRegistry-InterruptedReach", "FrozenOwnership", PROFILE,
             "interrupted detached", "idle interrupt replace shutdown cleanup drain"),
        Case("registry-replaced", "DaemonMailerRegistry-Replacement", "EntryIdentity", PROFILE,
             "interrupted replacement", "idle interrupt replace cleanup shutdown drain"),
        Case("registry-blocked", "DaemonMailerRegistry-BlockedReach", "Capacity", PROFILE,
             "blocked independent", "idle hold-peer contend shutdown release drain"),
        Case("registry-capacity", "DaemonMailerRegistry-CapacityReach", "FrozenOwnership", PROFILE,
             "interrupted capacity", "idle hold-peer interrupt-capacity shutdown cleanup drain"),
        Case("registry-early-failure", "DaemonMailerRegistry-EarlyFailure", "StableJoin", EARLY_FAILURE,
             "failed peer", "begin fail-peer shutdown succeed drain"),
    ]


def inputs_from_trace(case, trace):
    # TLC can find an idle entry immediately after construction. In Java
    # acquire and release the first lease to establish the same idle state.
    pending = ["Register A", "Freeze", "Force A"]
    old = ["Register A", "Construct A"]
    reused = old + ["Sweep", "Start A", "Interrupt A", "Register R", "Construct R", "Acquire R"]
    schedules = {
        "LateReach": (pending + ["Construct A", "Start A", "Finish A"], "begin shutdown succeed"),
        "FailedReach": (pending + ["Fail"], "begin shutdown fail"),
        "InterruptedReach": (reused + ["Freeze", "Force R", "Start R", "Finish R"],
                             "idle interrupt replace shutdown cleanup"),
        # Release the old cleanup, but never direct Java to close the new entry.
        "Replacement": (reused + ["Finish A"], "idle interrupt replace cleanup shutdown"),
        "BlockedReach": (old + ["Register B", "Snapshot", "Search", "Start A", "Construct B",
                                "Acquire B", "Freeze", "Force B", "Start B", "Finish B"],
                         "idle hold-peer contend shutdown release"),
        "CapacityReach": (old + ["Register B", "Snapshot", "Search", "Start A", "Interrupt A",
                                 "Reserve", "Publish", "Construct B", "Construct C", "Freeze"],
                          "idle hold-peer interrupt-capacity shutdown cleanup"),
        # Java lets shutdown remove both entries before the peer answers.
        # The disputed decision is whether its failure can abandon A.
        "EarlyFailure": (["Register A", "Register B", "Freeze", "Construct B", "Force B", "Start B", "FailClose"],
                         "begin fail-peer shutdown succeed"),
    }
    expected, inputs = schedules[case.source.split("-")[1]]
    require(trace.actions == expected, f"{case.id}: unexpected registry decisions {trace.actions}")
    return [*inputs.split(), "drain"]
