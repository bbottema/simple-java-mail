"""Observed results survive failures in optional history, terminal enrichment and alarm cancellation."""
from execution_trace import require
from scenarios import Case, Profile, Specification


def actions(*steps):
    return "", [(step, None) for step in steps]


CLEANUP = Specification("AttemptCleanup", ("ProviderEvidence", "AttemptCleanup"), "Begin", "allVars",
                        "[Next]_allVars", "BothReleases ReplayAuthorized RefusalPrimary HistoryIndependent")
HISTORY = Profile(CLEANUP, "correct", {"attempts": 2}, {"Attempts": 2, "Variant": "correct"},
                  "history", "HistoryDecisionTest", ("provider", "recorder"), {
                      "refuse": actions("Submit", 'Receive("451")'),
                      "accept": actions("Submit", 'Receive("ACCEPTED")'),
                      "fail-history": actions("Record(TRUE)"),
                      "release": actions('Retire("transport","allowance",FALSE)'),
                      "fail-close": actions('Retire("transport","allowance",TRUE)'),
                      "settle": ("decision", [('Retire("allowance","settle",FALSE)', None), ("Settle", "Decision")]),
                  })

PUBLICATION = Specification("TerminalPublication", ("ProviderEvidence", "TerminalPublication"), "Begin",
                            "allVars", "[Advance]_allVars", "OwnReceipt FreshEntry RetryOnlyRefusal KnownResult")
OUTCOME = Profile(PUBLICATION, "correct", {"attempts": 2}, {"Attempts": 2, "Variant": "correct"},
                  "terminal", "TerminalPublicationTest", ("provider", "reporter"), {
                      "accept": actions("Start", 'Receive("ACCEPTED")'),
                      "partial": actions("Start", 'Receive("PARTIALLY_ACCEPTED")'),
                      "unknown": actions("Start", 'Receive("UNKNOWN")'),
                      "refuse": actions("Start", 'Receive("451")'),
                      "release": actions("Cleanup(TRUE)"),
                      "fail-close": actions("Cleanup(FALSE)"),
                      "foreign": actions("Foreign"),
                      "fail-report": ("outcome", [("Report(TRUE)", "published")]),
                  })

STOP = Specification("RetryStopJoin", ("SendRetry", "RetryStopJoin"), "Begin", "allVars",
                     "[Advance]_allVars", "StillReportable StoppedOnce SingleDecision")
CANCEL = Profile(STOP, "correct", {"permits": 1},
                 {"Guard": "All", "StopOverridesAcceptance": False, "ReleaseBeforeReporting": False, "Fault": "none"},
                 "retry-stop", "RetryStopJoinTest", ("sender", "timer", "reporter"), {
                     "park": actions("Submit", "Upload", "Refuse", "Park"),
                     "cancel": actions("Stop"),
                     "fail-alarm": ("waiting", [("RetireAlarm(TRUE)", "Permit")]),
                     "retire": ("waiting", [("RetireAlarm(FALSE)", "Permit")]),
                     "late": actions("LateAlarm"),
                     "drain": actions("Drain"),
                     "report": ("result", [("Pickup", None), ("Notify", None), ("Complete", "Delivery")]),
                     "close": ("restored", [("Close", "Permit")]),
                 })


def cases():
    result = []
    for reply in ("accept", "refuse"):
        for cleanup in ("release", "fail-close"):
            source = "Veto" if (reply, cleanup) == ("refuse", "release") else "Safety"
            result.append(Case(f"history-{reply}-{cleanup}", "AttemptCleanup-" + source, "HistoryIndependent",
                               HISTORY, f"optional-history {reply} {cleanup}", f"{reply} fail-history {cleanup} settle"))
    for name, sequence in (("cleanup", "accept fail-close"), ("accepted", "accept release"),
                           ("partial", "partial release"), ("unknown", "unknown release"),
                           ("lookup", "refuse release foreign")):
        source = "Lose" if name == "cleanup" else "Safety"
        result.append(Case("terminal-" + name, "TerminalPublication-" + source, "KnownResult", OUTCOME,
                           f"report-failure {name}", sequence + " fail-report"))
    for name, action, source in (("failed", "fail-alarm", "Abandon"), ("normal", "retire", "Progress")):
        result.append(Case("stop-alarm-" + name, "RetryStopJoin-" + source, "StillReportable", CANCEL,
                           "stop late-alarm blocked-reporter", f"park cancel {action} late drain report close"))
    return result


def inputs_from_trace(case, trace):
    require(trace.loop is None, "unexpected loop in terminal control")
    if case.source == "AttemptCleanup-Veto":
        require(trace.actions == ["Submit", "Receive 451", "Record True", "Retire transport allowance False",
                                  "Retire allowance settle False", "Settle"], "unexpected history decision")
        return "refuse fail-history release settle".split()
    if case.source == "TerminalPublication-Lose":
        require(trace.actions == ["Start", "Receive ACCEPTED", "Cleanup False", "Report True"], "unexpected outcome")
        return "accept fail-close fail-report".split()
    require(case.source == "RetryStopJoin-Abandon"
            and trace.actions == ["Submit", "Upload", "Refuse", "Park", "Stop", "RetireAlarm True"], "unexpected stop")
    return "park cancel fail-alarm late drain report close".split()
