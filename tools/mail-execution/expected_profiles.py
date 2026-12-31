"""Reviewed ordinary model inputs. A different bound can leave every named assertion green."""

import json
from typing import NamedTuple


class Inputs(NamedTuple):
    specification: str
    constants: dict
    deadlock: bool = True


def inputs(specification, *, deadlock=True, **constants):
    # The TLC parser distinguishes strings from booleans and integers.
    values = {key: ("TRUE" if value else "FALSE") if isinstance(value, bool) else json.dumps(value)
              for key, value in constants.items()}
    return Inputs(specification, values, deadlock)


# A drain check permits legitimate terminal states. Where deadlock checking is
# disabled, the promise names the return or progress obligation separately.
EXECUTION = {
    "Self": "self", "Independent": "separate", "Accepted": "accepted",
    "BorrowedAsync": "borrowed", "RetryAsync": "retry", "Guarded": "borrowed",
    "Overlap": "overlap", "Idle": "idle", "Worker": "owner",
    "Operation": "borrowerSelf", "WorkerAsync": "owner",
}
POOL_CALLBACK = {
    "Protected": "late", "Draining": "retiring", "Reciprocal": "reciprocal",
    "Finished": "finished", "Independent": "independent", "Async": "late",
    "Publication": "publication", "PublicationAsync": "publication",
}
LIFETIME = {
    **{"ExecutionDependencies-" + name:
       inputs("Run", Arrangement=arrangement, CloseMode="async" if name.endswith("Async") else "wait",
              OtherWork=name in {"BorrowedAsync", "RetryAsync"}, Fault="none")
       for name, arrangement in EXECUTION.items()},
    **{"SharedClose-" + name: inputs("Run", Mode=mode, Fault="none")
       for name, mode in (("Same", "same"), ("Siblings", "siblings"), ("Sync", "sync"),
                          ("Interrupted", "interrupt"), ("Withdraw", "withdraw"), ("Race", "race"),
                          ("Draining", "draining"), ("Callbacks", "callbacks"))},
    "MailerShutdown-Progress": inputs("Run", Fault="none"),
    "WorkerWaitGraph-Progress": inputs("Run", Rule="correct"),
    "ReporterHandoff-Progress": inputs("Run", Fault="none"),
    "OperationEntry-Progress": inputs("Run", Fault="none"),
    "SessionClaim-Progress": inputs("Run", deadlock=False, Rule="correct"),
    "RegistryJoin-Progress": inputs("Run", deadlock=False, Rule="correct"),
    "ClaimSetup-Safe": inputs("Run", deadlock=False, Fault="none"),
    "LeasePickup-Safe": inputs("Spec", deadlock=False, Attempts=1, Defect="none", Variant="correct"),
    **{"PoolCallbackJoin-" + name:
       inputs("Check", deadlock=False, Arrangement="separate", CloseMode="async" if name.endswith("Async") else "wait",
              OtherWork=False, Fault="none", Rule="protected", Scenario=scenario)
       for name, scenario in POOL_CALLBACK.items()},
    "PoolRegistration-Safe": inputs("Run", deadlock=False, Defect="none"),
    "PoolRetirement-Progress": inputs("Run", deadlock=False, Defect="none"),
    "BatchCleanupLaunch-Progress": inputs("Run", GuardLauncher=True, KeepFailure=True, SealForce=True),
}

ADMISSION = {
    "Admission-Safety": inputs("Spec", Variant="correct", Places=2),
    "Admission-Progress": inputs("Spec", Variant="correct", Places=1),
    "AdmissionHandoff-Safety": inputs("Handoff", Variant="correct", Places=1),
    "AdmissionHandoff-Spare": inputs("Handoff", Variant="correct", Places=2),
    "AlarmInstallation-Safety": inputs("TimedReservation", Variant="correct", Places=1),
    "ReservationExpiry-Safety": inputs("Expiry", Variant="correct", Places=1, Callback=False),
    "ReservationExpiry-Callback": inputs("Expiry", Variant="correct", Places=1, Callback=True),
    "WorkerReplacement-Safety": inputs("Replacement", Variant="correct", QueueSize=1),
    "WorkerReplacement-Direct": inputs("Replacement", Variant="correct", QueueSize=0),
    "WorkerReplacement-Progress": inputs("FairReplacement", Variant="correct", QueueSize=1),
}

CAPACITY = {
    "Dispatch-Safety": inputs("Contention", Limit=1, Variant="fifo"),
    "Dispatch-Progress": inputs("Contention", Limit=1, Variant="fifo"),
    "Dispatch-Rotation": inputs("Rotation", Limit=1, Variant="rotate"),
    "Dispatch-Parallel": inputs("Parallel", Limit=2, Variant="current"),
    "ListenerAlarm-Due": inputs("Run", Empty=False, Later=False, Fault="none"),
    "ListenerAlarm-Later": inputs("Run", Empty=False, Later=True, Fault="none"),
    "ListenerAlarm-Empty": inputs("Run", Empty=True, Later=True, Fault="none"),
    "ListenerRotation-Paused": inputs("Run", Fault="none", Paused=True),
    "ListenerRotation-Active": inputs("Run", Fault="none", Paused=False),
    "MixedListeners-Progress": inputs("Run", Outside=False, Stall=False, Fault="none"),
    "MixedListeners-Stalled": inputs("Run", Outside=False, Stall=True, Fault="none"),
    "MixedListeners-Full": inputs("Run", Outside=True, Stall=False, Fault="none"),
    "MixedListeners-Safety": inputs("Safety", Outside=False, Stall=False, Fault="none"),
    "PoolCheck-Safety": inputs("Pool", Variant="current"),
    "Inspection-Safety": inputs("Spec", Variant="correct"),
    "WatchLifetime-Safety": inputs("Watch", Variant="correct"),
    "DispatchAdmissionJoin-Progress": inputs("RunJoin", Fault="none", Limit=1, Variant="fifo"),
}

SEND = dict(Guard="All", ReleaseBeforeReporting=False, StopOverridesAcceptance=False)
EXECUTION_AND_RESULTS = {
    "SendRetry-Safety": inputs("Send", **SEND),
    "SendRetry-Progress": inputs("FairSend", **SEND),
    "RetryPermits-Safety": inputs("FairDispatch", Capacity=2, Variant="correct"),
    "RetryTurns-Safety": inputs("Turns", Fault="none", **SEND),
    "RetryWorkerJoin-Safety": inputs("Run", Fault="none", **SEND),
    "RetryStopJoin-Progress": inputs("Run", Fault="none", **SEND),
    "ProviderEvidence-Safety": inputs("Evidence", Attempts=3, Variant="correct"),
    "AttemptCleanup-Safety": inputs("Run", Attempts=2, Variant="correct"),
    "LeaseHealth-Safety": inputs("Spec", Variant="correct"),
    "TerminalPublication-Safety": inputs("Run", Attempts=2, Variant="correct"),
}

ROUTE = dict(BRegisteredFirst=False, ForgetExclusion=False, StaleOrder=False, WaitBudget=1)
FAILOVER_AND_LIMITS = {
    "Routing-Safety": inputs("Route", **ROUTE),
    "Routing-Progress": inputs("FairRoute", **ROUTE),
    "Recovery-Safety": inputs("Spec", Variant="correct"),
    "Incident-Safety": inputs("Spec", Variant="correct"),
    "RecheckVisit-Safety": inputs("Spec", Variant="correct"),
    "SelectorRecoveryJoin-Safety": inputs("Run", Fault="none"),
    "RetainedScope-Safety": inputs("Scope", Variant="correct"),
    "BatchSwitch-Safety": inputs("Spec", Variant="correct"),
    "BatchRetryJoin-Safety": inputs("Run", Fault="none", Variant="correct"),
    "RatePoolJoin-Progress": inputs("Run", deadlock=False, Fault="none"),
    "RetainedPoolJoin-Progress": inputs("Run", deadlock=False, Fault="none", Variant="correct"),
    "PoolTime-Bounded": inputs("Run", deadlock=False, Fault="none"),
    **{"RetryPoolJoin-" + name:
       inputs("Check", deadlock=False, Arrangement="retry", CloseMode="async", OtherWork=True,
              Fault="none", Rule=rule)
       for name, rule in (("Progress", "none"), ("Success", "success"))},
}

DAEMON = {
    "DaemonAdmission-Progress": inputs("Run", Fault="none", Slots=2, Workers=1),
    "DaemonAdmission-Spare": inputs("Run", Fault="none", Slots=3, Workers=2),
    "DaemonMailerRegistry-Progress": inputs("Run", Fault="none"),
    "DaemonMailerRegistry-Held": inputs("Held", Fault="none"),
    "DaemonShutdown-Progress": inputs("Run", Fault="none"),
}

ORDINARY = {**LIFETIME, **ADMISSION, **CAPACITY, **EXECUTION_AND_RESULTS, **FAILOVER_AND_LIMITS, **DAEMON}
