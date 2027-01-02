"""Reviewed input schedules, coverage obligations and model checkpoints for ADR 0047."""
import json
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Callable

from execution_trace import Trace, parse_json, require, trigger
from scenario_model import histories

MODULES = Path(__file__).resolve().parents[2] / "modules"
FIXTURES = MODULES / "simple-java-mail/src/test/resources/mail-execution"
CLI_FIXTURES = MODULES / "cli-module/src/test/resources/daemon-execution"
RESOURCES = {"simple-java-mail": FIXTURES, "cli-module": CLI_FIXTURES}
SUITES = parse_json(Path(__file__).with_name("replay-suites.json").read_text(encoding="utf-8"))
OWNERS = {driver: module for module, drivers in SUITES.items() for driver in drivers}


def catalogs(inventory):
    require(SUITES.keys() == RESOURCES.keys() and len(OWNERS) == sum(map(len, SUITES.values())),
            "each replay driver needs a single owning module")
    result = {module: {} for module in RESOURCES}
    for key, case in inventory.items():
        driver = case.profile.driver
        require(driver in OWNERS, f"{key}: unregistered replay driver {driver}")
        module = OWNERS[driver]
        require(SUITES[module][driver] == dict(model=case.model, suite=case.profile.suite),
                f"{key}: wrong model or suite for {driver}")
        result[module][key] = case
    missing = OWNERS.keys() - {case.profile.driver for case in inventory.values()}
    require(not missing, f"missing drivers: {sorted(missing)}")
    return result


@dataclass(frozen=True)
class Specification:
    model: str
    modules: tuple[str, ...]
    initial: str
    variables: str
    relation: str
    invariants: str
    properties: str = ""


@dataclass(frozen=True)
class Profile:
    spec: Specification
    variant: str
    bounds: dict
    constants: dict
    driver: str
    suite: str
    actors: tuple[str, ...]
    actions: dict


@dataclass(frozen=True)
class Case:
    id: str
    source: str
    guarantee: str
    profile: Profile
    coverage: str
    inputs: str
    cycle: str = "none"
    project: Callable[["Case", Trace], list[str]] | None = None

    @property
    def model(self):
        return self.profile.spec.model

    def instructions(self):
        for key in self.inputs.split():
            require(key in self.profile.actions, f"{self.id}: unsupported input {key}")
            yield self.profile.actions[key]

    @property
    def steps(self):
        return [step for _, steps in self.instructions() for step in steps]

    @property
    def checkpoints(self):
        return [name for names, _ in self.instructions() for name in names.split()]


# Each input can stop at several barriers. A None projection groups unobservable
# steps into the next checkpoint. Race actions each consume their own enabling condition.
JOIN = [('Join("listener")', None), ('Allocate("listener")', None)]
RETURN_OR_CLOSE = r"(Close \/ Exit)"
DRAIN_OR_REJECT = r"(CloseGate \/ RejectAlarm)"
LISTENER_INPUTS = {
    "enter": ("entered", JOIN + [("Enter", "Listener")]),
    "close": ("closing", [("Close", "Listener")]),
    "submit": ("submitting", [('Consume("listener")', "Listener")]),
    "return": ("retired", [("Exit", None), ("Drain", "Listener")]),
    "reply": ("finished", [('Finish("listener")', "Listener")]),
    "race-return": ("first retired", [(RETURN_OR_CLOSE, "Listener"), (RETURN_OR_CLOSE, None), ("Drain", "Listener")]),
    "queue-callback": ("queued", [("UNCHANGED vars", "Listener")]),
    "hold-grant": ("installing", [JOIN[0], (JOIN[1][0], "Listener")]),
    "retire": ("retired", [("Close", None), ("Drain", "Listener")]),
    "run-late": ("detached", [("UNCHANGED vars", "Listener")]),
}

FIFO_INPUTS = {
    "occupy": ("", [('Join("send")', None), ('Allocate("send")', None)]),
    "queue-listener": ("", [('Join("listener")', None)]),
    "queue-direct": ("", [('Join("direct")', None)]),
    "withdraw": ("", [('Withdraw("listener")', None)]),
    "release-worker": ("first", [('Finish("send")', None), ("AllocateNext", "Winner")]),
    "release-first": ("second", [("ReturnNext", None), ("AllocateNext", "Winner")]),
    "release-last": ("released", [("ReturnNext", "NoHolds")]),
}

TIMER_INPUTS = {
    "queue-timed": ("waiting", [("RequestTimed", "Reserved")]),
    "request": ("installing", [("RequestTimed", None), ("GrantTimed", "Reserved")]),
    "shutdown": ("closed", [("CloseGate", "Balance")]),
    "install": ("installed", [("InstallAlarm", "AlarmState")]),
    "expire": ("expired", [("ExpireTimed", "AlarmState")]),
    "reject": ("rejection settled", [("RejectAlarm", "Reply"), ("UNCHANGED timerVars", "Balance")]),
    "race-reject": ("decision rejection settled", [
        (DRAIN_OR_REJECT, "FirstDecision"), (DRAIN_OR_REJECT, "Reply"), ("UNCHANGED timerVars", "Balance")
    ]),
}

ACCEPTED = [("Publish(TRUE)", None), ("EnterProvider", None), ('ReplyWith("Accepted")', None),
            ("ReleaseWith(TRUE,FALSE)", None), ("TakeReport", "WorkerStatus")]
COMPLETION = {
    "complete": ("continuation", [("ReportResult", "WorkerStatus")]),
    "exit": ("released", [("FinishCompletion", None), ("WorkerExit", "WorkerStatus")]),
}

# Only accepted specifications can predict histories. In particular, never
# import a constant from the configuration used to find the triggering trace.
ADMISSION = Specification("Admission", ("Admission", "AlarmInstallation", "Replay"), "TimerInit", "timerVars",
                          r"[Next]_vars /\ UNCHANGED alarm", "Conservation RetirementReturnsGrants Fifo RetryEligible ReportAvailable",
                          "AdmissionEffects")
ALARM = replace(ADMISSION, model="AlarmInstallation", relation="[TimerNext]_timerVars",
                properties="AlarmRejection AlarmOwnership")
WORKER = Specification("SendRetry", ("SendRetry", "WorkerReplay"), "Init", "vars", "[Next]_vars",
                       "CannotWaitOnSelf OneCleanupPerEntry WorkerHeldThroughCompletion StopAndReceipt "
                       "AcceptedOutcome TurnOwnership SingleDecision", "StaleReplyIsHarmless SubmissionSafety")


def admission(spec, driver, suite, actors, actions, places=1):
    return Profile(spec, "correct", {"places": places}, {"Places": places, "Variant": "correct"},
                   driver, suite, actors, actions)


def worker(variant, queue, actions):
    return Profile(WORKER, variant, {"workers": 1, "queue": queue},
                   {"Workers": 1, "QueueCapacity": queue, "Guard": "All",
                    "ReleaseBeforeReporting": False, "StopOverridesAcceptance": False},
                   "worker", "WorkerReleaseTest", ("sender", "competitor"), actions)


LISTENER = admission(ADMISSION, "listener", "AdmissionConformanceTest", ("listener",), LISTENER_INPUTS)
FIFO = admission(ADMISSION, "fifo", "AdmissionConformanceTest", ("send", "listener", "direct"), FIFO_INPUTS)
TIMER = admission(ALARM, "timer", "AlarmInstallationConformanceTest", ("direct",), TIMER_INPUTS)
INLINE = worker("inline", 0, {**COMPLETION, "accept": ("observer", ACCEPTED)})
BUFFERED = worker("inline", 1, INLINE.actions)
DEFERRED = worker("deferred", 0, {**COMPLETION, "handoff": ("handoff", ACCEPTED),
                                 "notify": ("observer", [("UNCHANGED vars", "WorkerStatus")])})


PIN_ROUTE = Profile(
    Specification("PinRoute", ("PinRoute",), "Init", "vars", "[Next]_vars",
                  "Preflight OriginalEvidence Returned KeyPermission Available Answered DecisionMatches PolicySelection ReceivedVerdict", "KeepVerdict"),
    "correct", {"relays": 2}, {"Fault": "none"}, "pin-route", "PinRouteTest", ("sender", "A", "B"),
    {"incompatible": ("build", [("Build(TRUE, FALSE)", "phase")]),
     "strict": ("build", [("Build(FALSE, FALSE)", "phase")]),
     "permitted": ("build", [("Build(FALSE, TRUE)", "phase")]),
     "key": ("", [('Observe("key")', None)]),
     "outage": ("", [('Observe("outage")', None)]),
     "unknown": ("", [('Observe("unknown")', None)]),
     "dispose": ("disposal", [("Dispose", "DisposalState")]),
     "route": ("visit", [("Decide", "visit")])})

CORE_DEMAND = Profile(
    Specification("CoreDemand", ("CoreDemand",), "CoreStart", "vars", "[Next]_vars",
                  "ReservationReturned CallbackReturned",
                  "OnlyNeeded AskWhenNeeded AskBeforeCommit RoomRemains FirstPermission FinalPermission ReserveWhenNeeded PublishWhenAllowed PreserveClaim ForegroundPublication FinalEntry"),
    "correct", {"core": 1}, {"Fault": "none"}, "core-demand", "CoreDemandTest", ("worker", "owner"),
    {"first": ("callback", [("Check", "CapacityState")]),
     "last": ("callback", [("Check", None), ("Answer(TRUE)", None), ("Reserve", None), ("Recheck", "CapacityState")]),
     "close": ("session", [("Close", "ReleaseState")]),
     "return": ("", [("Answer(FALSE)", None), ("(Reserve \\/ Commit)", None)]),
     "reuse": ("session", [("Drain", "ReleaseState")])})


def reference_cases():
    retirement = "RetirementReturnsGrants"
    return [
        Case("pin-route-incompatible", "PinRoute-Progress", "Preflight", PIN_ROUTE, "implicit fallback", "incompatible"),
        Case("pin-route-strict", "PinRoute-Progress", "KeyPermission", PIN_ROUTE, "key strict", "strict key dispose route"),
        Case("pin-route-permitted", "PinRoute-Progress", "Available", PIN_ROUTE, "key permitted", "permitted key dispose route"),
        Case("pin-route-outage", "PinRoute-Progress", "Available", PIN_ROUTE, "outage strict", "strict outage dispose route"),
        Case("pin-route-outage-permitted", "PinRoute-Progress", "Answered", PIN_ROUTE, "outage permitted", "permitted outage dispose route"),
        Case("pin-route-unknown", "PinRoute-Progress", "ReceivedVerdict", PIN_ROUTE, "unknown strict", "strict unknown dispose route"),
        Case("pin-route-unknown-permitted", "PinRoute-Progress", "KeepVerdict", PIN_ROUTE, "unknown permitted", "permitted unknown dispose route"),
        Case("core-demand-close", "CoreDemand-Progress", "CallbackReturned", CORE_DEMAND, "initial shutdown", "first close return reuse"),
        Case("core-demand-final", "CoreDemand-Progress", "CallbackReturned", CORE_DEMAND, "reserved shutdown", "last close return reuse"),
        Case("listener-transfer", "Admission-Reach", retirement, LISTENER, "transfer retirement",
             "enter close submit return reply"),
        Case("listener-return-race", "Admission-Safety", retirement, LISTENER, "unused retirement",
             "enter race-return"),
        Case("listener-granted-close", "Admission-Split", retirement, LISTENER, "pre-entry retirement",
             "hold-grant retire"),
        Case("listener-abandoned", "Admission-Wait", "EventuallyRetired", LISTENER, "stuttering late-task",
             "queue-callback retire run-late", cycle="stutter"),
        Case("fifo-live", "Admission-Jump", "Fifo", FIFO, "competition",
             "occupy queue-listener queue-direct release-worker release-first release-last"),
        Case("fifo-withdraw", "Admission-Jump", "Fifo", FIFO, "withdrawal",
             "occupy queue-listener queue-direct withdraw release-worker release-last"),
        Case("alarm-closed", "AlarmInstallation-Safety", "Conservation", TIMER, "shutdown before-request",
             "shutdown"),
        Case("alarm-waiting", "AlarmInstallation-Safety", "Conservation", TIMER, "shutdown before-grant",
             "queue-timed shutdown"),
        Case("alarm-revoked", "AlarmInstallation-Revoked", "AlarmRejection", TIMER, "rejection shutdown",
             "request shutdown reject"),
        Case("alarm-open", "AlarmInstallation-Safety", "AlarmRejection", TIMER, "rejection open",
             "request reject shutdown"),
        Case("alarm-race", "AlarmInstallation-Safety", "AlarmRejection", TIMER, "rejection shutdown",
             "request race-reject"),
        Case("alarm-installed-late", "AlarmInstallation-Safety", "Conservation", TIMER, "installation revoke",
             "request shutdown install"),
        Case("alarm-installed-first", "AlarmInstallation-Safety", "Conservation", TIMER, "installation cancel",
             "request install shutdown"),
        Case("alarm-expired", "AlarmInstallation-Safety", "Conservation", TIMER, "expiry late-alarm",
             "request install expire shutdown"),
        Case("worker-inline", "SendRetry-EarlyRelease", "WorkerHeldThroughCompletion", INLINE,
             "accepted inline continuation", "accept complete exit"),
        Case("worker-buffered", "SendRetry-Safety", "WorkerHeldThroughCompletion", BUFFERED,
             "accepted spare-place continuation", "accept complete exit"),
        Case("worker-deferred", "SendRetry-Safety", "WorkerHeldThroughCompletion", DEFERRED,
             "accepted handoff continuation deferred", "handoff complete exit notify"),
    ]


def domains():
    # Keep one explicit inventory. A deleted domain or renamed import must
    # fail the checks even if its entire family of fixtures also disappears.
    import admission_cases
    import completion_cases
    import daemon_admission_cases
    import daemon_registry_cases
    import daemon_shutdown_cases
    import dependency_cases
    import dispatch_cases
    import evidence_cases
    import execution_cases
    import expiry_cases
    import failover_cases
    import inspection_cases
    import joint_cases
    import probe_cases
    import publication_cases
    import recovery_cases
    import replacement_cases
    import retained_cases
    import retry_cases
    import routing_cases
    return (admission_cases, expiry_cases, replacement_cases, dispatch_cases, inspection_cases, publication_cases,
            execution_cases, evidence_cases, retry_cases, routing_cases, recovery_cases, retained_cases, joint_cases,
            failover_cases, completion_cases, dependency_cases, probe_cases, daemon_admission_cases,
            daemon_registry_cases, daemon_shutdown_cases)


def cases():
    schedule = reference_cases()
    for domain in domains():
        schedule.extend(replace(case, project=domain.inputs_from_trace) for case in domain.cases())
    require(len({case.id for case in schedule}) == len(schedule), "duplicate scenario ID")
    return {case.id: case for case in schedule}


def propose(case, histories):
    profile = case.profile
    return dict(version=2, id=case.id, model=case.model, variant=profile.variant, bounds=profile.bounds,
                constants=profile.constants, source=case.source, guarantee=case.guarantee, driver=profile.driver,
                suite=profile.suite, actors=list(profile.actors), cycle=case.cycle, coverage=case.coverage.split(),
                inputs=case.inputs.split(), checkpoints=case.checkpoints, histories=histories)


def compare(expected, actual):
    require(isinstance(actual, dict) and actual.keys() == expected.keys(), "wrong scenario fields")
    for key, value in expected.items():
        found = actual[key]
        if key == "histories":
            require(isinstance(found, list) and all(isinstance(row, list) and all(isinstance(v, str) for v in row)
                                                    for row in found), "invalid observation histories")
            found = sorted(found)
        require(json.dumps(found, sort_keys=True) == json.dumps(value, sort_keys=True),
                f"{expected['id']} {key}: expected {value}, found {found}")


def validate_inventory(directory, ids, expected):
    require(isinstance(ids, list) and ids and all(isinstance(item, str) for item in ids)
            and len(ids) == len(set(ids)) and set(ids) == expected, "missing, unknown or duplicate scenario IDs")
    present = {p.relative_to(directory).as_posix() for p in directory.rglob("*.json")}
    require(present == {"manifest.json"} | {name + ".json" for name in ids}, "missing or orphaned fixtures")


def render(value):
    # Keep one schedule or alternative per line in review diffs.
    if isinstance(value, list):
        return json.dumps(value, indent=2) + "\n"
    fields = [f'  "{key}": {json.dumps(item)}' for key, item in value.items() if key != "histories"]
    rows = ",\n".join("    " + json.dumps(row) for row in value["histories"])
    return "{\n" + ",\n".join(fields) + ',\n  "histories": [\n' + rows + "\n  ]\n}\n"


def from_trace(case, trace):
    cycle = trace.loop["kind"] if trace.loop else "none"
    require(cycle == case.cycle, f"{case.id}: expected {case.cycle}, found {cycle}")
    inputs = case.project(case, trace) if case.project else trigger(case.source, trace)
    if case.source == "Admission-Jump":
        # The control finds a jump with a free gate. Occupy it first, then let
        # actual waiters compete. Only the two arrivals come from the trace.
        inputs = ["occupy", *inputs, *case.inputs.split()[3:]]
    require(inputs == case.inputs.split(), f"{case.id}: triggering inputs changed: {inputs}")
    return replace(case, inputs=" ".join(inputs))


def scenarios(jar, reports, check, propose_to=None):
    inventory = catalogs(cases())
    if propose_to:
        directory = propose_to.resolve()
        require(all(not directory.is_relative_to(path.resolve()) for path in RESOURCES.values()),
                "propose outside the reviewed fixtures")
        directory.mkdir(parents=True, exist_ok=True)
        require(not any(directory.iterdir()), f"choose an empty proposal directory: {directory}")
    for owner, catalog in inventory.items():
        directory = RESOURCES[owner]
        if propose_to:
            directory = propose_to.resolve() / directory.name
            directory.mkdir()
            (directory / "manifest.json").write_text(render(sorted(catalog)), encoding="utf-8")
        else:
            ids = parse_json((directory / "manifest.json").read_text(encoding="utf-8"))
            validate_inventory(directory, ids, set(catalog))
        verify_catalog(jar, reports, check, catalog, directory, bool(propose_to))


def verify_catalog(jar, reports, check, catalog, directory, proposing):
    from check import EXPECTED
    traces = {}
    total = 0
    for case in catalog.values():
        if case.source not in traces:
            traces[case.source] = check(jar, *case.source.split("-"), reports)
        trace = traces[case.source]
        require((trace is not None) == (case.source in EXPECTED), f"{case.id}: unexpected trace availability")
        if trace is not None:
            case = from_trace(case, trace)
        permitted = histories(jar, case, reports)
        fixture = propose(case, permitted)
        target = directory / (case.id + ".json")
        if proposing:
            target.write_text(render(fixture), encoding="utf-8")
        else:
            compare(fixture, parse_json(target.read_text(encoding="utf-8")))
        total += len(permitted)
        print(f"{case.id}: {len(permitted)} complete histories", flush=True)
    print(f"{len(catalog)} scenarios, {total} histories {'proposed' if proposing else 'verified'}", flush=True)
