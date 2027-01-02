"""Read TLC's JSON graph. Model-specific mappings decide which events Java can drive."""
import json
import re
from dataclasses import dataclass


def require(condition, message):
    if not condition:
        raise ValueError(message)


def parse_json(text):
    def unique(pairs):
        result = dict(pairs)
        require(len(result) == len(pairs), "duplicate JSON key")
        return result

    def reject_number(value):
        raise ValueError(f"invalid JSON number {value}")

    return json.loads(text, object_pairs_hook=unique, parse_constant=reject_number)


@dataclass
class Trace:
    states: list[dict]
    actions: list[str]
    loop: dict | None


# TLC exports sets and sequences as arrays. Only normalize fields that the
# specification declares as sets. In particular the admission queue is ordered.
SET_FIELDS = {
    "DaemonMailerRegistry": {"": {"lookup", "owned", "frozen", "completed", "active", "made", "started"}},
    "DaemonShutdown": {"": {"frozen", "completed", "replies"}},
    "Incident": {"": {"held"}},
    "Admission": {"": {"held", "admitted", "reporting", "spent", "requested"}},
    "SendRetry": {"send": {"owners", "entries", "entriesAtStop"}, "handoff": {"guards"}},
    "Routing": {"pool": {"members", "free"}, "route": {"captured", "visits", "failures"}},
}
SET_FIELDS["Inspection"] = {"": {"ready", "raising"}}
SET_FIELDS["ExecutionDependencies"] = {"": {"retained"}}
SET_FIELDS["RetainedPoolJoin"] = {"": {"held"}}
SET_FIELDS["RetryPoolJoin"] = SET_FIELDS["ExecutionDependencies"]
SET_FIELDS["PoolCallbackJoin"] = SET_FIELDS["ExecutionDependencies"]
SET_FIELDS["PooledDiagnostic"] = {"": {"retained", "leases"}}
SET_FIELDS["SessionClaim"] = {"": {"active"}}
SET_FIELDS["RegistryJoin"] = {"": {"pool", "sticky", "captured"}}
SET_FIELDS["WorkerWaitGraph"] = {"": {"entries"}}
SET_FIELDS["SharedClose"] = {"": {"closing", "permits"}}
SET_FIELDS["RetryStopJoin"] = SET_FIELDS["SendRetry"]
SET_FIELDS["AlarmInstallation"] = SET_FIELDS["Admission"]
SET_FIELDS["AdmissionHandoff"] = SET_FIELDS["Admission"]
SET_FIELDS["RetainedScope"] = {"scope": {"open"}}
SET_FIELDS["ReservationExpiry"] = SET_FIELDS["Admission"]
SET_FIELDS["RetryTurns"] = SET_FIELDS["SendRetry"]
SET_FIELDS["RetryWorkerJoin"] = {**SET_FIELDS["SendRetry"], "": {"held", "admitted", "reporting", "spent", "requested"}}
SET_FIELDS["SelectorRecoveryJoin"] = SET_FIELDS["Routing"]
SET_FIELDS["BatchRetryJoin"] = {**SET_FIELDS["RetainedScope"], "": {"guards"}}


def normalized(values, module):
    values = values.copy()
    for field, names in SET_FIELDS.get(module, {}).items():
        if field and field not in values:
            continue
        if field:
            require(isinstance(values[field], dict), f"invalid {field} record")
            values[field] = values[field].copy()
        record = values[field] if field else values
        for key in names & record.keys():
            members = record[key]
            kind = int if key in {"entries", "entriesAtStop", "permits"} else str
            require(isinstance(members, list) and all(type(item) is kind for item in members)
                    and len(members) == len(set(members)), f"invalid {key} set")
            record[key] = sorted(members)
    return values


def state(pair, names, module):
    require(isinstance(pair, list) and len(pair) == 2, "expected [number, state]")
    number, values = pair
    require(type(number) is int and number > 0, "invalid state number")
    require(isinstance(values, dict) and values.keys() == names, f"invalid state {number}")
    return number, normalized(values, module)


def commands(names, **arguments):
    return {name: arguments for name in names.split()}


# Compare each action with its defining module, including the closing edge.
# Order parameters by the specification, independently of JSON field order.
SIGNATURES = {
    "RouteActivation": commands("PrepareChild PrepareParent CheckRegistration RegisterChild Warm StartParent FailParent "
                                "Retire Drain Restore Release RestoreFails ClaimAgain"),
    "CoreDemand": {**commands("Check Claim Publish Reserve Recheck Commit Close Drain"), **commands("Answer", allowed=(False, True))},
    "PinRoute": {**commands("Dispose Decide"), **commands("Build", retry=(False, True), permit=(False, True)), **commands("Observe", verdict=("key", "outage", "unknown"))},
    "WorkerWaitGraph": {
        **commands("Ask Leave", i=(1, 2, 3, 4)),
        **commands("Interrupt", i=(1, 2)),
        **commands("Finish", j=(1, 2)),
        **commands("Transfer Other"),
    },
    "ReporterHandoff": {
        **commands("Place Reject Launch Join Late", i=(1, 2)),
        **commands("Start Fail Take Notify Complete Retire Shutdown Wake Assist Reset Drain"),
    },
    "OperationEntry": commands("Seal Retire Reuse Claim Enter Peek Get CloseSelf Proceed Release Publish"),
    "SessionClaim": commands("Reserve Reenter Write Configure Remove Restore CheckOwner Close Again"),
    "RegistryJoin": commands("Inspect Shutdown ReturnKey Register Reenter Publish Independent"),
    "DaemonAdmission": {
        **commands("Reserve Register Enqueue Reject Admit Reply Release", o=(1, 2, 3)),
        **commands("Begin Finish", i=(1, 2)),
        **commands("Stop Drain Disconnect Lose Change Evict Revisit Expire Control"),
    },
    "DaemonMailerRegistry": {
        **commands("Register Construct Acquire Release Force Start Finish Interrupt", e=("A", "B", "R", "C")),
        **commands("Compete Fail Sweep Snapshot Search CheckNext Reserve Publish Freeze FailClose"),
    },
    "DaemonShutdown": commands("Disconnect Observe QueueOriginal AuthStop JvmShutdown Seal Tick Finish Drain Freeze "
                               "ReplyRefused ReplyOriginal ReplyObserver Network Close Release Halt ControlReply"),
    "MixedListeners": commands("VisitOrders VisitBulk VisitAgain Sample Publish StartOrders StartBulk Check ReturnOrders ReturnBulk ReturnLease NotifyPeer Compete ChangeRoute"),
    "ListenerAlarm": commands("Tick Fire Replace Inspect Done"),
    "ListenerRotation": commands("Visit Add Retire Return"),
    "RetryPoolJoin": commands("Lifecycle Pool External Noise"),
    "ClaimSetup": commands("Stop Reserve Match Enter Finish Notify Pickup Dispose Return BorrowAgain"),
    "RatePoolJoin": commands("Miss Yield Register ServeHolder Return BeginPeer EndPeer Wake Reenter Decide Window Stale StopWaiting Resume Compete GiveBack Borrow Submit"),
    "PoolTime": commands("Pool Validate Miss Wake Reenter Rate Grant Resume Borrow Setup Accept Expire"),
    "RetainedPoolJoin": commands("Observe AnotherFailure Depart Start Select Lose Keep CheckA CheckB PeerFinishes BorrowPreferred CheckRoute Discard Adopt DuringRelease Complete Cancel"),
    "PoolCallbackJoin": commands("Enter Register QueueJob RunJob Request ChoosePool ChooseLocal Report Release "
                                 "BeginDrain LogicalDrain JoinA LeaveB Retire LeaveA"),
    "LeasePickup": commands("Stop Dispose ReadObject CancelBeforeEntry Send Accept Finish Return Borrow"),
    "PoolRegistration": commands("CancelPublisher StartPublisher ClaimSelected Reenter Replace Publish Fail "
                                 "RetireOld Borrow Wait Release"),
    "PoolRetirement": commands("StartOne Reject Publish Permission Stop Claim Invalidate Dispose Acknowledge FailDisposal "
                               "Retire CancelView Handoff CompletePool Forget"),
    "BatchCleanupLaunch": {
        **commands("Claim CallClose Reject Launch Escalate ReturnForce BeginRetirement Drain"),
        **commands("ReturnOperation Discard", i=(1, 2)),
    },
    "MailerShutdown": {
        **commands("Read Copy ReturnCallback Freeze ReaderClose Reject ReportFailure Retry Launch Drain Finish"),
        **commands("Claim", who=("callback", "external")),
        **commands("Reenter", kind=("join", "self", "independent")),
    },
    "PooledDiagnostic": commands("Open Reserve BeginSetup EndSetup Replace Retire Compete HealthDone Request TakeTurn Claim HandBack CheckAgain"),
    "ProbeSetup": commands("Interrupt Replace Reenter Return Authorize Dispose Decide"),
    "ProbeCapture": commands("Capture Acquire Verify Reenter Borrow Done Return EnterInner LeaveInner CheckAgain"),
    "ProbeStartup": {
        **commands("Reject Pickup Interrupt ReadSource RequestToken TokenFailure Translate TokenReady Connect Decide Exit "
                   "InspectDraft Invalid Discover BeginLocal VerifySession OpenRelay SetupReply SetupWrite Cleanup"),
        **commands("Callback", at=("capture", "settings", "address", "metadata", "support"),
                   next=("capture", "settings", "address", "metadata", "support", "localReady")),
    },
    "ProbeHandoff": commands("Interrupt Retire CloseMember RequestClose Drain Release Enter Receive Reset Close Consume Return CheckPeer Finish Publish"),
    "SharedClose": {
        **commands("Reject CheckOnly Wait Leave", i=(1, 2)),
        **commands("Admit Queue Start Finish", b=("B", "C")),
        **commands("Withdraw"),
    },
    "ExecutionDependencies": {
        **commands("Admit Enqueue Start Retain Accept Finish", s=("otherSend", "observed")),
        **commands("Park Due Resume CallClose Drain Terminate Return Other"),
    },
    "DispatchAdmissionJoin": {**commands("Visit Publish"), **commands("StartTask ReturnPlace", i=("Billing", "Orders"))},
    "LeaseHealth": {**commands("Send", outcome=("provider", "local", "success")), **commands("Borrow")},
    "Incident": {**commands("Fail", kind=("auth", "cert", "cleanup", "unknown", "outage")),
                 **commands("Inspect", p=("strict", "auth", "cert", "both")), **commands("Due FailAgain Late Recover NewOutage")},
    "RecheckVisit": commands("Refuse EndVisit Cancel Replace IndependentSuccess LateSuccess"),
    "BatchSwitch": {**commands("Acquire Publish Drain Release Borrow CheckNext Finish"),
                    **commands("Stop", reason=("cancelled", "deadline")), **commands("Settle", failed=bool)},
    "BatchRetryJoin": commands("Batch First CloseBetween ChooseNext Retain Read Enter Refuse Wait "
                               "CloseDuring Cancel Resume Accept Reject Release Report Leave"),
    "SelectorRecoveryJoin": commands("Lease Outage Listen Wait Retire Due Signal Alarm Inspect Select Bind "
                                     "Claim Compete WaitAgain Abandon TakeOver Connect Restore Late"),
    "AttemptCleanup": {**commands("Submit Settle"), **commands("Receive", code=("451", "ACCEPTED")),
                       **commands("Record", failed=bool),
                       **commands("Retire", resource=("transport", "allowance"), next=("allowance", "settle"), failed=bool)},
    "TerminalPublication": {**commands("Start Foreign"), **commands("Receive", code=("451", "ACCEPTED", "PARTIALLY_ACCEPTED", "UNKNOWN")),
                            **commands("Cleanup", clean=bool), **commands("Report", failed=bool)},
    "RetryStopJoin": {**commands("Submit Upload Refuse Park Stop LateAlarm Pickup Notify Complete Drain Close"),
                      **commands("RetireAlarm", failed=bool)},
    "RetryPermits": {**commands("Reserve Signal Withdraw Release", i=int), **commands("Dispatch")},
    "RetryWorkerJoin": commands("Submit Upload Refuse Park Fire Busy Block Return QueueRetry CancelRetry "
                                "ExpireWorker ChargeRetry FailHandoff Crash Decline Throw Detach "
                                "Start Accept Clean LateCancel Ready Report Notify "
                                "Complete Leave Ask Reserve Compete Respond"),
    "ReservationExpiry": commands("RequestTimed HoldTimed Install Elapse DeliverAlarm ClaimSuccessor ReturnSuccessor "
                                  "TryConsume ReturnGrant FinishSend RetireListener CloseGate BeginCallback EndCallback"),
    "WorkerReplacement": {
        **commands("Occupy FailStartup Crash Queue Retry Drain Decline Throw Start Finish Pickup "
                   "LateThrow FailDirect DeclineDirect Restart Rescue ReserveAgain ReplayLate ReturnReservation"),
        **commands("Enqueue", previous=("none", "451")),
        **commands("LoseWorker", reason=("startup", "exit")),
    },
    "RetryTurns": commands("QueueFirst Enter Refuse Park Due Handoff RunOldAlarm RunOldTask LateThrow ObsoleteTimer ObsoleteCommand"),
    "WatchLifetime": commands("Begin Recheck JoinPeer Retire Replace Answer SwitchRoute FailRead Recover"),
    "Recovery": {
        **commands("Outage Due CancelA BackgroundFailed BackgroundConnected Dispose RecheckFailed Independent"),
        **commands("Claim Connected", who=("a", "b")),
        **commands("Resolve", status=("cooling", "blocked", "ready")),
    },
    "RetainedScope": {
        **commands("Begin", mode=("batch", "callback", "cluster")),
        **commands("AcceptFirst Recover RecheckFails DrainMiddle DrainDuringSetup TrySelfClose FailRelease OccupyPrimary DenyPeer "
                   "ReplacePeer SelectNext ReleasePrior ReadNext AcceptNext Finish"),
    },
    "ProviderEvidence": {
        **commands("Limit Enter"),
        **commands("BeforeEntry", kind=("foreign", "reconnect", "cancel")),
        **commands("Reply", code=("451", "ACCEPTED", "PARTIALLY_ACCEPTED", "UNKNOWN", "none")),
        **commands("Release", clean=bool),
    },
    "Admission": {
        **commands("Join Allocate Withdraw Consume ReturnUnused Cancel Finish", c=("listener", "direct", "send", "retry")),
        **commands("Enter Exit Close Shutdown Drain"),
    },
    "AdmissionHandoff": commands("Occupy HoldFirst Inspect CoverSpare HoldSecond WaitBilling WaitDirect CloseBilling "
                                 "ReturnWorker TryNow ReturnSecond GrantNext ClaimWinner ReturnNext RegisterOrders "
                                 "EnterOrders JoinSibling ClaimSibling ReturnBilling CloseOffers"),
    "AlarmInstallation": commands("RequestTimed GrantTimed InstallAlarm RejectAlarm CloseGate ExpireTimed"),
    "Inspection": {**commands("Nudge Begin Visit EndEmpty Close"), **commands("Wake Post", i=("billing", "orders"))},
    "Dispatch": {
        **commands("Offer Wake Pause Resume Retire Opening PoolSignal"),
        **commands("Run Finish Decline", i=("Billing", "Orders")),
        **commands("Schedule Start Drain Reject FailCheck", s=int),
        **commands("End", s=int, empty=bool),
    },
    "PoolCheck": {**commands("Signal Wake Expire Empty Claim Release"), **commands("Answer", result=("room", "full", "failed"))},
    "Routing": {
        **commands("JoinC ReplaceB SelectMember WaitForRoom AdvanceStage CheckStrictStage Cancel "
                   "PrepareForVisit SetupReply ReleaseVisit EnterProvider ProviderReply InspectEligibility BindMember OutsideAccepted"),
        **commands("Setup", response=("Connected", "Outage", "Auth", "Capacity")),
        **commands("Reply", reply=("Accepted", "Partial", "Unknown", "Refused")),
        **commands("ChangeRoom", member=("A", "B", "C", "B2")),
    },
    "SendRetry": {
        **commands("TakeWrapper StartWrapper CacheTurn RemoveByPeer PeerWinsExit StarterWinsExit StarterLosesExit "
                   "StartupReturn CallerWinsAfterLoss RetirementCallback SkipStale SkipExit PhysicalReturn "
                   "StealExitOwnership ReuseStoppedRetry LoseSecondReturn StrandStoppedRetry DropPendingReport OmitRetryReport LoseDueStop"),
        **commands("BeginShutdown FinishShutdown StopOrDeadline PickUpInitial PickUpRetry ReleaseRetryTicket CheckStopped "
                   "StrandInitial StrandByPeer DeferRejection TranslateRejection EarlyStrandedReply KeepRetryTicket "
                   "EnterProvider TimerReply CallRetryExecutor "
                   "ExecutorReply WithdrawTurn TakeReport ReportResult FinishCompletion WorkerExit StopQueued PrematureWithdrawal PrematureInitialStop"),
        **commands("TimerResponds", fired=bool),
        **commands("ExecutorResponds", accepted=bool),
        **commands("Publish", started=bool),
        **commands("RejectInitial", cause=("Factory", "Capacity")),
        **commands("ReplyWith", reply=("Accepted", "Partial", "Uncertain", "Temporary")),
        **commands("ReleaseWith", cleanupOK=bool, permit=bool),
        **commands("ReenterClose", who=("A", "B", "C", "D")),
    },
}


def valid_argument(value, allowed):
    if allowed is bool:
        return type(value) is bool
    if allowed is int:
        return type(value) is int and value > 0
    # Python treats True and 1.0 as 1. A TLC participant identifier must keep its declared type.
    return any(type(value) is type(candidate) and value == candidate for candidate in allowed)


def action(info, module):
    require(isinstance(info, dict), "missing action")
    name = info.get("name")
    require(isinstance(name, str) and name.isidentifier() and name != "Action", f"ambiguous action {name}")
    parameters, context = info.get("parameters", []), info.get("context", {})
    require(isinstance(parameters, list) and all(isinstance(p, str) for p in parameters)
            and isinstance(context, dict) and len(parameters) == len(context)
            and set(parameters) == context.keys(), f"bad arguments for {name}")
    location = info.get("location")
    require(isinstance(location, dict) and location.get("module"), f"missing location for {name}")
    origin = location["module"]
    require(module is None or module == origin, f"unexpected module {origin}")
    if origin == "Scenario":
        require(not parameters and re.fullmatch(r"Step[0-9]+", name), f"unexpected scenario action {name}")
        return name

    require(isinstance(origin, str) and origin in SIGNATURES, f"unknown module {origin}")
    signature = SIGNATURES[origin].get(name)
    require(signature is not None, f"unknown action {origin}.{name}")
    require(signature.keys() == context.keys(), f"missing or unexpected arguments for {name}")
    for key, allowed in signature.items():
        require(valid_argument(context[key], allowed), f"invalid {key} for {name}")
    return " ".join([name, *(str(context[p]) for p in signature)])


def decode(raw, module=None):
    require(isinstance(raw, dict) and isinstance(raw.get("counterexample"), dict), "missing counterexample")
    graph = raw["counterexample"]
    variables = raw.get("vars")
    require(isinstance(variables, list) and variables and all(isinstance(v, str) for v in variables)
            and len(variables) == len(set(variables)), "invalid trace variables")
    names = set(variables)
    require(isinstance(graph.get("state"), list) and graph["state"] and isinstance(graph.get("action"), list),
            "missing states or actions")
    if module is None and graph["action"]:
        first = graph["action"][0]
        require(isinstance(first, list) and len(first) == 3 and isinstance(first[1], dict), "invalid first edge")
        location = first[1].get("location")
        require(isinstance(location, dict) and isinstance(location.get("module"), str), "missing first module")
        module = location["module"]
    nodes = {}
    for pair in graph["state"]:
        index, values = state(pair, names, module)
        require(index not in nodes, f"duplicate state {index}")
        nodes[index] = values
    last = len(nodes)
    require(nodes.keys() == set(range(1, last + 1)), "non-contiguous states")

    edges = {}
    loop = None
    for edge in graph["action"]:
        require(isinstance(edge, list) and len(edge) == 3, "invalid edge")
        before, info, after = edge
        start, previous = state(before, names, module)
        end, following = state(after, names, module)
        # JSON types matter here. Python compares False equal to 0.
        require(json.dumps(nodes.get(start), sort_keys=True) == json.dumps(previous, sort_keys=True)
                and json.dumps(nodes.get(end), sort_keys=True) == json.dumps(following, sort_keys=True),
                f"inconsistent edge {start}->{end}")
        label = action(info, module)
        if start == last:
            require(loop is None and end <= last, "invalid cycle")
            # TLC can label a stutter with the preceding action. Never perform it twice.
            loop = {"kind": "stutter" if start == end else "cycle", "from": start, "target": end}
            if start != end:
                loop["action"] = label
        else:
            require(start not in edges and end == start + 1, f"ambiguous edge {start}->{end}")
            edges[start] = label
    require(len(edges) == last - 1, "disconnected trace")
    return Trace([nodes[i] for i in range(1, last + 1)], [edges[i] for i in range(1, last)], loop)


def rotation_inputs(path):
    # A cycle can end on either the offer or its refusal. Check the actual
    # closing edge before extracting one repetition for a finite driver.
    loop = path.loop
    require(loop and loop["kind"] == "cycle" and loop["target"] > 1
            and loop["from"] - loop["target"] == 1, "expected one repeated offer")
    edges = [*path.actions, loop["action"]]
    require(len(edges) == len(path.states) == loop["from"], "incomplete rotation")
    offered = path.states[1].get("last")
    require(offered in ("Billing", "Orders"), "unknown listener")
    for index, edge in enumerate(edges):
        destination = index + 1 if index < len(path.actions) else loop["target"] - 1
        expected = "Offer" if index % 2 == 0 else f"Decline {offered}"
        require(edge == expected and path.states[destination].get("last") == offered, "unexpected rotation")
    # Decline the actual offer. Which listener got it is an observation.
    return ["offer", "decline-offered", "offer"]


def listener_events(actions):
    # A caller that joins and withdraws without ever winning a place can
    # vary between witnesses. A live competitor or a grant changes the case.
    other = {"direct", "send", "retry"}
    waiting = set()
    events = []
    for action in actions:
        verb, _, actor = action.partition(" ")
        if actor in other and verb == "Join":
            require(actor not in waiting, f"duplicate join by {actor}")
            waiting.add(actor)
        elif actor in other and verb == "Withdraw":
            require(actor in waiting, f"unexpected withdrawal by {actor}")
            waiting.remove(actor)
        else:
            events.append(action)
    require(not waiting, f"unexpected live competitors {waiting}")
    return events


def trigger(case, path):
    """Project the observed schedule. Never copy a faulty outcome or tell Java who wins."""
    actions = path.actions
    if case == "Dispatch-Fixed":
        return rotation_inputs(path)
    if case in {"Admission-Wait", "Admission-Split", "Admission-Reach"}:
        actions = listener_events(actions)
    if case == "Admission-Wait":
        require(path.loop and path.loop["kind"] == "stutter", "expected abandoned task")
        require(actions == ["Close"], "unexpected listener activity")
        return ["queue-callback", "retire", "run-late"]

    require(path.loop is None, f"{case} needs a finite schedule")
    if case == "SendRetry-EarlyRelease":
        # The waiting-permit decision has no effect after acceptance.
        require(actions[:3] == ["Publish True", "EnterProvider", "ReplyWith Accepted"]
                and actions[3:] in (["ReleaseWith True True"], ["ReleaseWith True False"]),
                f"expected successful submission and cleanup, got {actions}")
        return ["accept", "complete", "exit"]

    if case == "Admission-Jump":
        require(len(actions) == 3 and actions[0].startswith("Join ") and actions[1].startswith("Join ")
                and actions[2] == "Allocate " + actions[1].split()[1], "expected two requests and an overtaking")
        actors = [step.split()[1] for step in actions[:2]]
        require(len(set(actors)) == 2 and set(actors) <= {"listener", "direct", "send", "retry"}, "invalid clients")
        return ["queue-" + actor for actor in actors]

    # Join/Allocate happen in one immediate Java request. Enter and Drain are barriers.
    schedules = {
        "Admission-Reach": (["Join listener", "Allocate listener", "Enter", "Close", "Consume listener", "Exit", "Drain"],
                            ["enter", "close", "submit", "return", "reply"]),
        "Admission-Split": (["Join listener", "Allocate listener", "Close", "Drain"], ["hold-grant", "retire"]),
        "PoolCheck-LostWake": (["Answer room", "Wake", "Expire", "Answer room"],
                               ["inspect", "wake", "expire", "room", "release", "restart"]),
        "AlarmInstallation-Revoked": (["RequestTimed", "GrantTimed", "CloseGate", "RejectAlarm"],
                                      ["request", "shutdown", "reject"]),
    }
    require(case in schedules, f"no Java mapping for {case}")
    sequence, inputs = schedules[case]
    require(actions == sequence, f"{case}: unrecognized event order {actions}")
    return inputs
