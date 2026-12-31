"""ADR 0029. Let callers observe the connection and permissions that survive a handoff."""
from execution_trace import require
from scenarios import Case, Profile, Specification


def profile(model, driver, suite, actors, bounds, invariants, actions, properties=""):
    spec = Specification(model, (model,), "Init", "vars", "[Next]_vars", invariants, properties)
    return Profile(spec, "correct", bounds, {"Variant": "correct"}, driver, suite, actors, actions)


LEASE = profile("LeaseHealth", "lease-health", "LeaseHealthTest", ("callback", "borrower"), {"emails": 2},
                "NeverRehabilitate PreserveReuse", {
                    "provider": ("", [('Send("provider")', None)]),
                    "local": ("", [('Send("local")', None)]),
                    "success": ("", [('Send("success")', None)]),
                    "borrow": ("transport", [("Borrow", "borrower")]),
                })

INCIDENT = profile("Incident", "incident", "IncidentTest", ("first", "second", "caller"), {"observations": 2},
                   "NoBypass PermitAuthorized CleanRecovery KindsRetained ReadyAfterRecovery", {
                       **{kind: ("", [(f'Fail("{kind}")', None)])
                          for kind in ("auth", "cert", "cleanup", "unknown", "outage")},
                       **{f"ask-{policy}": ("decision", [(f'Inspect("{policy}")', "answer")])
                          for policy in ("strict", "auth", "cert", "both")},
                       "due": ("", [("Due", None)]),
                       "failed": ("", [("FailAgain", None)]),
                       "late": ("", [("Late", None)]),
                       "new": ("", [("NewOutage", None)]),
                       "recover": ("", [("Recover", None)]),
                   })

VISIT = profile("RecheckVisit", "visit", "RecheckVisitTest", ("owner", "independent", "replacement"),
                {"attempts": 2, "interval": 10}, "SingleBackoff LocalCancellation ReplacementOwns", {
                    "refuse": ("", [("Refuse", None)]),
                    "end": ("before", [("EndVisit", "Eligibility(34)")]),
                    "due": ("next", [("UNCHANGED vars", "Eligibility(35)")]),
                    "cancel": ("retired", [("Cancel", "State")]),
                    "replace": ("replacement", [("Replace", "State")]),
                    "late": ("late", [("LateSuccess", "State")]),
                    "independent": ("independent", [("IndependentSuccess", "State")]),
                }, properties="VisitAndGeneration")

SWITCH = profile("BatchSwitch", "switch", "BatchSwitchTest", ("A", "B", "C", "borrower"),
                 {"emails": 2, "leases": 2}, "NoReadAfterStop ReleaseBoth KeepMiddle FenceBorrower AfterRetirement CleanupReply", {
                     "acquire": ("", [("Acquire", None)]),
                     "publish": ("room", [("Publish", "Room")]),
                     "drain": ("middle", [("Drain", "drained")]),
                     "cancel": ("", [('Stop("cancelled")', None)]),
                     "deadline": ("", [('Stop("deadline")', None)]),
                     "release": ("", [("Release", None)]),
                     "borrow": ("", [("Borrow", None)]),
                     "cancel-late": ("borrower", [('Stop("cancelled")', "borrower")]),
                     "settle": ("", [("Settle(FALSE)", None), ("CheckNext", None)]),
                     "fail": ("", [("Settle(TRUE)", None)]),
                     "finish": ("result", [("Finish", "Terminal")]),
                 }, properties="StopBeforeRead")


def cases():
    for name, source, rule, actions in (
            ("provider-local", "Last", "NeverRehabilitate", "provider local"),
            ("local", "Poison", "PreserveReuse", "local"),
            ("local-provider", "Safety", "NeverRehabilitate", "local provider"),
            ("provider-success", "Safety", "NeverRehabilitate", "provider success"),
            ("local-success", "Safety", "PreserveReuse", "local success")):
        yield Case("lease-" + name, "LeaseHealth-" + source, rule, LEASE, "pinned " + name, actions + " borrow")

    for name, source, actions in (
            ("auth-cert", "Last", "auth cert ask-cert"),
            ("cert-auth", "Safety", "cert auth ask-auth"),
            ("auth-outage", "Safety", "auth outage ask-strict"),
            ("outage-auth", "Safety", "outage auth ask-strict"),
            ("cert-outage", "Safety", "cert outage ask-auth"),
            ("both", "Safety", "cert auth ask-both"),
            ("cleanup", "Safety", "cleanup outage ask-both"),
            ("unknown", "Safety", "unknown outage ask-both"),
            ("checking", "Forget", "auth due ask-cert"),
            ("failed", "Recheck", "auth due failed ask-cert"),
            ("late", "Late", "auth due late ask-cert"),
            ("new", "Carry", "auth due recover new ask-strict"),
            ("recovered", "Safety", "auth cert due recover ask-strict")):
        rule = {"both": "PermitAuthorized", "recovered": "CleanRecovery", "new": "CleanRecovery"}.get(name, "NoBypass")
        yield Case("incident-" + name, "Incident-" + source, rule, INCIDENT, "policy " + name, actions)

    yield Case("visit-two-failures", "RecheckVisit-Twice", "SingleBackoff", VISIT, "retry timing",
               "refuse refuse end due")
    yield Case("visit-independent", "RecheckVisit-CancelAll", "LocalCancellation", VISIT, "cancel independent",
               "refuse cancel independent")
    yield Case("visit-replacement", "RecheckVisit-Stale", "ReplacementOwns", VISIT, "cancel replace late",
               "refuse cancel replace late independent")

    for name, source, rule, inputs in (
            ("cancel", "Read", "NoReadAfterStop", "publish cancel release settle"),
            ("deadline", "Safety", "NoReadAfterStop", "publish drain deadline release settle"),
            ("cleanup", "Lost", "ReleaseBoth", "publish release fail"),
            ("drain", "Early", "KeepMiddle", "drain publish release settle"),
            ("borrower", "Stale", "FenceBorrower", "publish release borrow cancel-late settle"),
            ("cancel-cleanup", "Safety", "ReleaseBoth", "publish drain cancel release fail")):
        yield Case("switch-" + name, "BatchSwitch-" + source, rule, SWITCH, "replacement " + name,
                   "acquire " + inputs + " finish")


def inputs_from_trace(case, trace):
    # An external caller supplies failures and stops. A subsequent borrow
    # or visit probes the effect after the counterexample has ended.
    schedules = {
        "LeaseHealth-Last": ("Send provider|Send local|Borrow", "provider local borrow"),
        "LeaseHealth-Poison": ("Send local|Borrow", "local borrow"),
        "Incident-Last": ("Fail auth|Fail cert|Inspect cert", "auth cert ask-cert"),
        "Incident-Forget": ("Fail auth|Due|Inspect cert", "auth due ask-cert"),
        "Incident-Recheck": ("Fail auth|Due|FailAgain|Inspect cert", "auth due failed ask-cert"),
        "Incident-Late": ("Fail auth|Due|Late|Inspect cert", "auth due late ask-cert"),
        "Incident-Carry": ("Fail auth|Due|Recover", "auth due recover new ask-strict"),
        "RecheckVisit-Twice": ("Refuse|Refuse|EndVisit", "refuse refuse end due"),
        "RecheckVisit-CancelAll": ("Refuse|Cancel", "refuse cancel independent"),
        "RecheckVisit-Stale": ("Refuse|Cancel|Replace|LateSuccess", "refuse cancel replace late independent"),
        "BatchSwitch-Read": ("Acquire|Publish|Stop cancelled|Release|Settle False|CheckNext",
                             "acquire publish cancel release settle finish"),
        "BatchSwitch-Lost": ("Acquire|Publish|Release|Settle True|Finish", "acquire publish release fail finish"),
        "BatchSwitch-Early": ("Acquire|Drain", "acquire drain publish release settle finish"),
        "BatchSwitch-Stale": ("Acquire|Publish|Release|Borrow|Stop cancelled",
                              "acquire publish release borrow cancel-late settle finish"),
    }
    require(case.source in schedules, f"unknown failover control {case.source}")
    actions, inputs = schedules[case.source]
    require(trace.actions == actions.split("|"), f"{case.id}: changed trigger {trace.actions}")
    return inputs.split()
