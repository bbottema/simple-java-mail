"""Let the owner spend a grant, the deadline pass and the old alarm run separately."""
from execution_trace import require
from scenarios import Case, Profile, Specification

SPEC = Specification("ReservationExpiry", ("Admission", "ReservationExpiry"), "ExpiryInit", "expiryVars",
                     "[ExpiryNext]_expiryVars", "Conservation SuccessorOwnsPlace LiveGrantUsable",
                     "TimeLimitsConsumption TimeLimitsEntry NoLateEntry ExpiryWins ReservationDecision")
COMMON = {
    "request": ("installing", [("RequestTimed", None), ("HoldTimed", "Room")]),
    "elapse": ("", [("Elapse", None)]),
    "fire": ("alarm", [("DeliverAlarm", "Room")]),
    "claim": ("successor", [("ClaimSuccessor", "Room")]),
    "release": ("released", [("ReturnSuccessor", "Room")]),
    "consume": ("transfer", [("TryConsume", "transfer")]),
    "finish": ("finished", [("FinishSend", "Room")]),
    "shutdown": ("shutdown", [("CloseGate", "Room")]),
}


def profile(callback, actions):
    return Profile(SPEC, "callback" if callback else "direct", {"places": 1},
                   {"Places": 1, "Variant": "correct", "Callback": callback},
                   "expiry", "ReservationExpiryTest", ("owner", "timer", "successor"), {**COMMON, **actions})


DIRECT = profile(False, {
    "install": ("installation", [("Install", "Installation")]),
    "return": ("returned", [("ReturnGrant", "Room")]),
})
CALLBACK = profile(True, {
    "install": ("installation", [("Install", None), ("BeginCallback", "Installation")]),
    "retire": ("registration", [("RetireListener", "Retirement")]),
    "exit": ("exit", [("EndCallback", "Room")]),
})


def cases():
    policies = [
        ("direct-late", DIRECT, "Elapsed", "TimeLimitsConsumption", "install elapse consume claim fire release"),
        ("install-late", DIRECT, "Safety", "TimeLimitsConsumption", "elapse claim install consume fire release"),
        ("old-alarm", DIRECT, "Stale", "SuccessorOwnsPlace", "elapse claim fire install consume release"),
        ("returned", DIRECT, "Safety", "SuccessorOwnsPlace", "install return claim elapse fire release"),
        ("fired", DIRECT, "Safety", "TimeLimitsConsumption", "install elapse fire claim consume release"),
        ("revoked", DIRECT, "Safety", "Conservation", "install shutdown consume elapse fire"),
        ("before-drain", DIRECT, "Safety", "ExpiryWins", "install elapse fire shutdown consume"),
        ("delayed-alarm", DIRECT, "Safety", "Conservation", "install elapse shutdown fire consume"),
        ("spent", DIRECT, "Safety", "Conservation", "install consume elapse fire finish claim release"),
        ("callback-late", CALLBACK, "Callback", "TimeLimitsConsumption", "install elapse consume exit claim fire release"),
        ("no-probe", CALLBACK, "Callback", "TimeLimitsEntry", "elapse install claim fire release"),
        ("before-entry", CALLBACK, "Callback", "TimeLimitsEntry", "elapse claim install fire release"),
        ("withdrawn", CALLBACK, "Detached", "NoLateEntry", "retire install claim elapse fire release"),
        ("early-reuse", CALLBACK, "Callback", "NoLateEntry", "retire claim install elapse fire release"),
        ("entered", CALLBACK, "Callback", "Conservation", "install retire consume exit elapse fire finish claim release"),
        ("unused", CALLBACK, "Callback", "SuccessorOwnsPlace", "install exit claim elapse fire release"),
        ("drain", CALLBACK, "Callback", "Conservation", "install shutdown consume exit elapse fire"),
    ]
    return [Case("expiry-" + name, "ReservationExpiry-" + control, rule, owner, owner.variant + " " + name,
                 "request " + events) for name, owner, control, rule, events in policies]


def inputs_from_trace(case, trace):
    # The control ends at the incorrect decision. Extend it to check the original
    # caller's response and the ability to reuse one, and only one, place.
    schedules = {
        "ReservationExpiry-Elapsed": ("Install Elapse TryConsume", "install elapse consume claim fire release"),
        "ReservationExpiry-Stale": ("Elapse ClaimSuccessor DeliverAlarm", "elapse claim fire install consume release"),
        "ReservationExpiry-Detached": ("RetireListener Install BeginCallback", "retire install claim elapse fire release"),
    }
    require(case.source in schedules, f"unknown expiry control {case.source}")
    actions, inputs = schedules[case.source]
    require(trace.actions == ["RequestTimed", "HoldTimed", *actions.split()], f"{case.id}: changed expiry order")
    return ["request", *inputs.split()]
