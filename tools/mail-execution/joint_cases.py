"""Compose the scheduling choices for shared Java owners. TLC supplies the outcomes."""
from dataclasses import replace

from execution_trace import require
from scenarios import Case, Profile, Specification


def steps(actions, checkpoint="", projection=None):
    """Stop only at observable boundaries after a group of model steps."""
    names = actions.split()
    return checkpoint, [(name, None) for name in names[:-1]] + [(names[-1], projection)]


RETRY = Specification("RetryWorkerJoin", ("SendRetry", "Admission", "WorkerReplacement", "RetryWorkerJoin"),
                      "Begin", "allVars", "[Advance]_allVars", "Safe RetryPlace", "SubmissionSafety")
RETRY_ACTIONS = {
    "park": steps("Submit Upload Refuse Park Fire", "parked", "ParkedRoom"),
    "block": steps("Busy Block Return QueueRetry", "queue", "AtQueue"),
    "idle": steps("Busy Block ExpireWorker Return ChargeRetry", "startup", "AtStartup"),
    "startup": steps("FailHandoff Detach"),
    "cancel": steps("CancelRetry Detach Crash"),
    "decline": steps("Crash Decline Detach"),
    "throw": steps("Crash Throw Detach"),
    "race": ("", [("Crash", None), (r"(CancelRetry \/ Decline)", None), ("Detach", None)]),
    "late": steps("Crash Decline Detach LateCancel"),
    "start": steps("Crash Start Accept Clean Report Notify Complete Leave"),
    "reserve": steps("Ask Reserve", "competitor", "AfterExit"),
    "send": steps("Compete Respond"),
    "finish": steps("Report Notify Complete Leave", "terminal", "Outcome"),
    "check": ("terminal", [("UNCHANGED allVars", "Outcome")]),
    "probe": ("restored", [("UNCHANGED allVars", "Restored")]),
}


def retry_cases():
    profile = Profile(RETRY, "correct", {"workers": 1, "queue": 1},
                      {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False,
                       "Fault": "none"}, "retry-worker", "RetryWorkerJoinTest",
                      ("borrower", "worker", "reporter", "competitor"), RETRY_ACTIONS)
    result = [Case("join-retry-startup", "RetryWorkerJoin-Safety", "RetryPlace", profile,
                   "parked worker-startup blocked-report competing-sender",
                   "park idle startup reserve send finish probe")]
    for mode in ("decline", "throw", "cancel", "late", "race", "start"):
        source = "Early" if mode == "decline" else "Safety"
        report = "check" if mode == "start" else "finish"
        result.append(Case("join-retry-" + mode, "RetryWorkerJoin-" + source, "RetryPlace", profile,
                           "parked worker-loss blocked-report competing-sender " + mode,
                           f"park block {mode} reserve send {report} probe"))
    return result


SELECTOR = Specification("SelectorRecoveryJoin", ("WatchLifetime", "Recovery", "Routing", "SelectorRecoveryJoin"),
                         "Begin", "allVars", "[Advance]_allVars", "Safe WakeSurvives WithdrawalWakes BothRetired")
SELECTOR_ACTIONS = {
    "wait": steps("Lease Outage Listen Wait", "waiting", "WaitingRoom"),
    "retire": steps("Retire", "subscriptions", "Detached"),
    "due": steps("Due"),
    "alarm": steps("Alarm", "wake", "Awake"),
    "signal": steps("Signal", "wake", "Awake"),
    "select": steps("Inspect Select Bind", "chosen", "Chosen"),
    "claim": steps("Claim Compete", "claim", "Exclusive"),
    "abandon": ("withdrawal successor", [("WaitAgain", None), ("Abandon", "Resumed"),
                                         ("TakeOver", None), ("Connect", "Exclusive")]),
    "connect": steps("Connect"),
    "restore": steps("Restore"),
    "late": steps("Late", "room", "Opening"),
}


def selector_cases():
    profile = Profile(SELECTOR, "correct", {"members": 2, "watches": 2}, {"Fault": "none"},
                      "selector-recovery", "SelectorRecoveryJoinTest", ("listener", "selector", "peer"),
                      SELECTOR_ACTIONS)
    return [Case("join-selector-" + name, "SelectorRecoveryJoin-" + control,
                 "WithdrawalWakes" if answer.startswith("abandon") else "WakeSurvives", profile,
                 "retirement busy-peer due-recheck " + name, f"wait {wake} select claim {answer} late")
            for name, control, wake, answer in (
                ("early", "Safety", "retire due alarm", "connect"),
                ("due", "Safety", "due retire alarm", "connect"),
                ("signal", "Shared", "retire due signal", "connect"),
                ("withdrawal", "Silent", "retire due signal", "abandon restore"),
                ("abandon", "Safety", "due retire alarm", "abandon restore"))]


BATCH = Specification("BatchRetryJoin", ("RetainedScope", "ProviderEvidence", "BatchRetryJoin"),
                      "BeginJoin", "allVars", "[Advance]_allVars", "Safe MiddleGuard RetainedOwners")
BATCH_ACTIONS = {
    "first": steps("Batch First", "gap", "AtGap"),
    "drain": steps("CloseBetween"),
    "wait": steps("ChooseNext Retain Read Enter Refuse Wait", "worker", "Guarded"),
    "close": steps("CloseDuring"),
    "cancel": steps("Cancel"),
    "accept": steps("Resume Accept Release"),
    "refuse": steps("Resume Reject Release"),
    "report": steps("Report"),
    "finish": ("draining result", [("UNCHANGED allVars", "Closing"), ("Leave", "Terminal")]),
}


def batch_cases():
    profile = Profile(BATCH, "correct", {"emails": 2, "attempts": 2},
                      {"Variant": "correct", "Fault": "none"}, "batch-retry", "BatchRetryJoinTest",
                      ("initiator", "middle", "destination"), BATCH_ACTIONS)
    return [Case("join-batch-" + name, "BatchRetryJoin-" + control, "MiddleGuard", profile,
                 "retained second-email close " + name, f"first {order} finish")
            for name, control, order in (
                ("between", "Safety", "drain wait accept report"),
                ("waiting", "Ends", "wait close accept report"),
                ("observer", "Safety", "wait accept report close"),
                ("cancelled", "Safety", "wait close cancel report"),
                ("refused", "Safety", "wait close refuse report"))]


def rate_cases():
    rate = Specification("RatePoolJoin", ("RatePoolJoin",), r'Init /\ holder = "returning"', "vars",
                         "[Next]_vars", "TurnKept NoStrandedPeer", "RateGrants StoppedStaysOut")
    actions = {
        "miss": steps("Miss Yield Register"),
        "peer": steps("BeginPeer", "preparing", "turn"),
        "return": steps("Return", "after-return", "turn"),
        "finish": steps("Wake Reenter EndPeer Window Resume", "resumed", "turn"),
        "delay": steps("Wake EndPeer Decide", "second", "second"),
        "continue": steps("Reenter Window Resume", "resumed", "turn"),
        "lose": steps("Compete Miss Yield Register GiveBack Wake Reenter Resume", "again", "turn"),
        "send": steps("Borrow Submit", "released", "turn"),
    }
    profile = Profile(rate, "correct", {"places": 1, "turns": 1}, {"Fault": "none"},
                      "rate-pool", "RatePoolJoinTest", ("sender", "holder", "peer"), actions)
    return [Case("rate-pool-turn", "RatePoolJoin-Progress", "TurnKept", profile,
                 "reentry current-grant", "miss peer return finish send"),
            Case("rate-pool-repeat", "RatePoolJoin-Progress", "TurnKept", profile,
                 "reentry current-grant second-miss", "miss peer return finish lose send"),
            Case("rate-pool-delayed", "RatePoolJoin-Delayed", "TurnKept", profile,
                 "reentry published-room delayed-thread", "miss peer return delay continue send")]


def pool_cases():
    # Project actual pool time at each re-entry. A rate tick affects only the total deadline.
    timing = Specification("PoolTime", ("PoolTime",), "Init /\\ ~immediate", "vars", "[Next]_vars",
                           "TimeKept LiveBorrow LiveReentry Immediate ExpiryReason CanGrant CanAccept",
                           "StartWithTime RejoinWithTime GrantWithTime")
    actions = {
        "miss": steps("Validate", "missed", "Remaining"),
        "wait": steps("Miss Pool Wake Reenter Rate Grant Resume", "resumed", "Remaining"),
        "delayed": steps("Miss Pool Wake Reenter Rate Grant Pool Resume", "resumed", "Remaining"),
        "borrow": steps("Validate Borrow Setup Accept", "borrowed", "Remaining"),
        "measure": ("timing", [("UNCHANGED vars", "Measured")]),
    }
    clock = Profile(timing, "correct", {"pool": 3, "deadline": 5}, {"Fault": "none"},
                    "pool-time", "PoolTimeTest", ("sender", "holder"), actions)
    retained = Specification("RetainedPoolJoin", ("BatchSwitch", "Incident", "RetainedPoolJoin"),
                             "Initial", "allVars", "[Step]_allVars",
                             "NoReadAfterStop ReleasedOnce PrefixChecked RemainderSent ClaimAvailable NoLateAcceptance RetainedCancellation",
                             "StopBeforeRead")
    refuse_a = ("", [(r"""Observe /\ incident' = "A" """, None)])
    refuse_b = ("", [(r"""Observe /\ incident' = "B" """, None)])
    recover = {
        "middle": ("selected", [("Start", None), ("PeerFinishes", None),
                                (r"""Select /\ target' = "B" """, "Destination")]),
        "deny": refuse_a,
        "discard": steps("BorrowPreferred CheckRoute Discard Complete", "result", "Settlement"),
        "adopt": steps("BorrowPreferred CheckRoute Adopt"),
        "late": steps("DuringRelease Complete Settle(FALSE) Complete Complete", "result", "Settlement"),
        "ready": steps("Start PeerFinishes Select", "selected", "Destination"),
        "compete": steps("Lose"),
        "busy": steps("Start", "selected", "Destination"),
        "refuse": refuse_b,
        "stop": steps("Keep CheckA CheckB Complete", "result", "Destination"),
        "keep": steps("Keep CheckA CheckB Complete Complete", "result", "Destination"),
        "checked-a": steps("Keep CheckA"),
        "refuse-a": refuse_a,
        "refuse-b": refuse_b,
        "check-b": steps("CheckB"),
        # Termination takes one more step when the second email was read.
        # Let the model decide which outcome follows the incident.
        "settle": ("result", [("Complete", None),
                              (r'(Complete \/ (phase = "done" /\ UNCHANGED allVars))', "Destination")]),
    }
    batch = Profile(retained, "correct", {"emails": 2, "places": 1}, {"Variant": "correct", "Fault": "none"},
                    "retained-pool", "RetainedPoolJoinTest", ("batch", "borrower"), recover)
    strict = replace(retained, initial=r'Initial /\ strict = "B" /\ ~shared')
    refused = replace(batch, spec=strict)
    both = replace(batch, spec=replace(retained, initial=r'Initial /\ strict = "both" /\ ~shared'))
    switch = replace(batch, spec=replace(retained, initial=r'Initial /\ strict = "A" /\ ~shared'))
    return [
        Case("pool-time-miss", "PoolTime-Bounded", "TimeKept", clock,
             "borrow rate-wait resumed", "miss wait borrow"),
        Case("pool-time-twice", "PoolTime-Bounded", "TimeKept", clock,
             "borrow rate-wait repeated-miss", "miss wait miss wait borrow"),
        Case("pool-time-after-grant", "PoolTime-Bounded", "TimeKept", clock,
             "borrow rate-wait grant delayed-worker", "miss delayed borrow measure"),
        Case("retained-pool-after-a", "RetainedPoolJoin-Revisit", "RemainderSent", both,
             "recovery busy after-primary-check", "busy checked-a refuse-a check-b settle"),
        Case("retained-pool-before-b", "RetainedPoolJoin-EarlyB", "PrefixChecked", both,
             "recovery busy before-middle-check", "busy checked-a refuse-b check-b settle"),
        Case("retained-pool-switch-refused", "RetainedPoolJoin-Skip", "PrefixChecked", switch,
             "recovery middle strict-primary", "middle deny discard"),
        Case("retained-pool-switch-late", "RetainedPoolJoin-Reopen", "RemainderSent", switch,
             "recovery middle retiring", "middle adopt late"),
        Case("retained-pool-race", "RetainedPoolJoin-LostReach", "ReleasedOnce", batch,
             "recovery selected lost-place", "ready compete keep"),
        Case("retained-pool-refusal", "RetainedPoolJoin-First", "PrefixChecked", refused,
             "recovery busy strict-middle", "busy refuse stop"),
    ]


def cases():
    return retry_cases() + selector_cases() + batch_cases() + pool_cases() + rate_cases()


def inputs_from_trace(case, trace):
    require(trace.loop is None, "unexpected loop in joined control")
    if case.source in ("RetainedPoolJoin-Skip", "RetainedPoolJoin-Reopen"):
        state = trace.states[-1]
        require(state["target"] == "B" and state["strict"] in ("A", "both") and not state["shared"],
                "unexpected intermediary")
        if case.source == "RetainedPoolJoin-Skip":
            require(trace.actions == "Start PeerFinishes Select Observe BorrowPreferred CheckRoute".split()
                    and state["incident"] == "A", "unexpected refusal before handoff")
            return "middle deny discard".split()
        require(trace.actions == ("Start PeerFinishes Select BorrowPreferred CheckRoute Adopt DuringRelease "
                                  "Complete Complete Complete Complete").split() and state["late"],
                "unexpected refusal after handoff")
        return "middle adopt late".split()
    if case.source in ("RetainedPoolJoin-Revisit", "RetainedPoolJoin-EarlyB"):
        owner = "A" if case.source == "RetainedPoolJoin-Revisit" else "B"
        actions = "Start Keep CheckA Observe CheckB Complete".split()
        if owner == "B":
            actions.append("Complete")
        require(trace.actions == actions, "unexpected order of retained owner checks")
        state = trace.states[-1]
        require(state["target"] == "C" and state["peer"] == "holding" and not state["shared"]
                and state["atA"] == "none" and state["strict"] == "both" and state["atB"] == state["incident"] == owner,
                "unexpected owner of refusal between checks")
        return ("busy checked-a refuse-a check-b settle" if owner == "A" else "busy checked-a refuse-b check-b settle").split()
    if case.source == "RetainedPoolJoin-First":
        require(trace.actions == "Start Observe Keep CheckA CheckB Complete Complete".split()
                and trace.states[-1]["strict"] in ("B", "both") and trace.states[-1]["incident"] == "B"
                and not trace.states[-1]["shared"], "unexpected skipped stage")
        return "busy refuse stop".split()
    if case.source == "RatePoolJoin-Delayed":
        require(trace.actions in [seq.split() for seq in (
            "Miss Yield Register BeginPeer Return Wake EndPeer Decide", "Miss Yield Register BeginPeer Return EndPeer Wake Decide",
            "Miss Yield BeginPeer Return Register EndPeer Decide", "Miss Yield BeginPeer Return EndPeer Register Decide")], "unexpected second grant")
        return "miss peer return delay continue send".split()
    if case.source == "RetainedPoolJoin-LostReach":
        require(trace.actions == "Start PeerFinishes Select Lose Keep CheckA CheckB Complete Complete".split(),
                "unexpected race between selection and borrowing")
        return "ready compete keep".split()
    if case.source == "RetryWorkerJoin-Early":
        require(trace.actions == "Submit Upload Refuse Park Fire Busy Block Return QueueRetry Crash Decline Detach".split(),
                "unexpected retry handoff")
        return "park block decline reserve send finish probe".split()
    if case.source == "SelectorRecoveryJoin-Shared":
        require(trace.actions == "Lease Outage Listen Wait Retire Due Signal".split(), "unexpected recovery wake")
        return "wait retire due signal select claim connect late".split()
    if case.source == "SelectorRecoveryJoin-Silent":
        require(trace.actions == ("Lease Outage Listen Wait Retire Due Signal Inspect Select Bind "
                                  "Claim Compete WaitAgain Abandon").split(), "unexpected recheck withdrawal")
        return "wait retire due signal select claim abandon restore late".split()
    if case.source == "BatchRetryJoin-Ends":
        require(trace.actions == "Batch First ChooseNext Retain Read Enter Refuse Wait".split(), "unexpected batch wait")
        return "first wait close accept report finish".split()
    raise ValueError(f"{case.id}: unexpected control")
