"""Who can enter after a registration changes and who should hear a late pool reply?"""
from execution_trace import require
from scenarios import Case, Profile, Specification

LIFETIME = Specification("WatchLifetime", ("WatchLifetime",), "Init", "watchVars", "[Next]_watchVars",
                         "SubscriptionsLive AnswerEnabled", "NoRetiredReply WatchDelivery")
WATCH = Profile(LIFETIME, "correct", {"watches": 2}, {"Variant": "correct"}, "watch", "WatchLifetimeTest",
                ("owner", "peer", "replacement"), {
                    "inspect": ("", [("Begin", None)]),
                    "refresh": ("", [("Begin", None), ("Recheck", None)]),
                    "join": ("opening", [("JoinPeer", "watch.peer")]),
                    "retire": ("detached", [("Retire", "Detached")]),
                    "replace": ("replacement", [("Replace", "Available")]),
                    "respond": ("old", [("Answer", "watch.answer")]),
                    "switch": ("", [("Begin", None), ("Answer", None), ("SwitchRoute", None)]),
                    "failure": ("", [("FailRead", None)]),
                    "recover": ("recovery", [("Recover", "watch.recovery")]),
                })

PUBLISH = Specification("Dispatch", ("Dispatch", "PublicationReplay"), "Init", "v", "[Act]_v",
                        "Bounded NoLateEntry WakeRestoresDemand", "NoLostWake RejectionWaitsForSignal FailureNeedsPool "
                        "EmptyNeedsWake ResumeRechecks CurrentEmptyParks WithdrawnStaysOut")


def run(slot, label):
    return label, [(f"RunOrDrain({slot})", f"Entry({slot})"), (f"ReturnIfEntered({slot})", None)]


# Until application entry the dispatcher sees an outstanding offer.
# Java places this offer on the FIFO, in alarm installation or in a pool read.
ACTIONS = {
    "schedule": ("", [("Schedule(1)", None)]),
    "sibling": ("", [("Schedule(2)", None)]),
    "pause": ("", [("Pause", None)]),
    "resume": ("", [("Resume", None)]),
    "wake": ("", [("Wake", None)]),
    "close": ("retirement", [("Retire", "Retirement")]),
    "run-old": run(1, "old"),
    "run-sibling": run(2, "sibling"),
    "empty": run(1, "old"),
    "install": ("", [("UNCHANGED v", None)]),
    "recheck": ("", [("UNCHANGED v", None)]),
    "fifo": ("", [("UNCHANGED v", None)]),
    "answer": run(1, "answered"),
    "hold": ("", [("Start(1)", None)]),
    "exit": ("returned", [("End(1,TRUE)", "Returned")]),
    "probe": ("probe", [("TryOffer", "Probe")]),
}


def lifecycle(name, inputs):
    limit = 2 if "sibling" in inputs else 1
    profile = Profile(PUBLISH, "current", {"places": limit}, {"Limit": limit, "Variant": "current"},
                      "publication", "ListenerPublicationTest", ("callback", "sibling", "successor"), ACTIONS)
    return Case("publication-" + name, "Dispatch-Parallel", "NoLateEntry", profile, "withdraw " + name,
                "schedule " + inputs + " probe")


def cases():
    cases = [
        lifecycle("pause", "pause resume probe run-old"),
        lifecycle("close", "close run-old"),
        lifecycle("empty", "sibling empty wake run-sibling"),
        lifecycle("siblings", "sibling pause resume run-old run-sibling"),
        lifecycle("entered-close", "hold close exit"),
        lifecycle("entered-pause", "hold pause resume exit"),
        Case("watch-retirement", "WatchLifetime-Late", "NoRetiredReply", WATCH,
             "retire reading", "inspect retire respond"),
        Case("watch-replacement", "WatchLifetime-Safety", "NoRetiredReply", WATCH,
             "refresh replace", "refresh retire replace respond join"),
        Case("watch-first", "WatchLifetime-Safety", "SubscriptionsLive", WATCH,
             "membership initial", "inspect join respond retire"),
        Case("watch-second", "WatchLifetime-Safety", "SubscriptionsLive", WATCH,
             "membership refresh", "refresh join respond retire"),
        Case("watch-failed-switch", "WatchLifetime-Lost", "SubscriptionsLive", WATCH,
             "fallback membership", "switch failure join recover retire"),
        Case("watch-recovery", "WatchLifetime-Safety", "SubscriptionsLive", WATCH,
             "fallback primary", "switch failure recover retire"),
    ]
    for block in ("fifo", "install", "recheck"):
        cases.append(lifecycle(block + "-pause", block + " pause resume answer"))
        cases.append(lifecycle(block + "-close", block + " close answer"))
    return cases


def inputs_from_trace(case, trace):
    # A missing subscription is visible at the next membership change.
    # A retired watch's reply must not publish the stale availability.
    require(trace.loop is None, "expected a finite observation")
    if case.source == "WatchLifetime-Late":
        require(trace.actions == ["Begin", "Retire", "Answer"], "expected retirement during the first read")
        return ["inspect", "retire", "respond"]
    require(case.source == "WatchLifetime-Lost"
            and trace.actions == ["Begin", "Answer", "SwitchRoute", "FailRead"], "expected failed fallback check")
    return ["switch", "failure", "join", "recover", "retire"]
