"""Terminal worker and cancellation handoffs. Leave one place in play for the selected turn."""
from dataclasses import replace

from execution_trace import require
from scenarios import Case, Profile, WORKER


SPEC = replace(WORKER, modules=(*WORKER.modules, "ExecutionHandoff"))

# The environment supplies a successful SMTP reply or a temporary refusal,
# a successful release, the timer firing and the executor accepting the retry.
START = [("Publish(TRUE)", None), ("EnterProvider", None)]
ACCEPT = [*START, ('ReplyWith("Accepted")', None), ("ReleaseWith(TRUE,FALSE)", None),
          ("TakeReport", "ExecutionStatus")]
RETRY = [*START, ('ReplyWith("Temporary")', None), ("ReleaseWith(TRUE,TRUE)", None),
         ("TimerResponds(TRUE)", None), ("CallRetryExecutor", "ExecutionStatus")]
STOP = [("StopOrDeadline", None), ("TakeReport", "ExecutionStatus")]
FINISH = [("ReportResult", None), ("FinishCompletion", "ExecutionStatus")]

REMOVED = {
    "queue": ("queued", [("Publish(TRUE)", "ExecutionStatus")]),
    "remove": ("removed", [("StopOrDeadline", None), ("WithdrawTurn", "ExecutionStatus")]),
    "report": ("reporting", [("TakeReport", "ExecutionStatus")]),
    "finish": ("finished", FINISH),
}
PICKED = {
    "queue": ("assigned", [("Publish(TRUE)", "ExecutionStatus")]),
    "cancel": ("reporting", STOP),
    "pickup": ("exited", [("WithdrawTurn", "ExecutionStatus")]),
    "finish": ("finished", FINISH),
}
RETURNING = {
    "retry": ("resuming", RETRY),
    "cancel": ("reporting", STOP),
    "pickup": ("exited", [("ExecutorResponds(TRUE)", None), ("WithdrawTurn", "ExecutionStatus")]),
    "finish": ("finished", FINISH),
}


def profile(variant, actions, workers=1, queue=0):
    return Profile(SPEC, variant, {"workers": workers, "queue": queue},
                   {"Workers": workers, "QueueCapacity": queue, "OtherPlaces": workers + queue - 1,
                    "Guard": "All", "ReleaseBeforeReporting": False, "StopOverridesAcceptance": False},
                   "execution", "ExecutionHandoffTest", ("sender", "reporter", "competitor"), actions)


def success(variant):
    actions = {
        variant: ("reporting", ACCEPT),
        "complete": ("continuation", [("ReportResult", "ExecutionStatus")]),
        "exit": ("exited", [("FinishCompletion", None), ("WorkerExit", "ExecutionStatus")]),
    }
    return Case(f"execution-{variant}", "SendRetry-Safety", "WorkerHeldThroughCompletion",
                profile(variant, actions), f"accepted {variant} continuation", f"{variant} complete exit")


def cases():
    return [
        success("reject"), success("borrow"), success("batch"),
        Case("execution-removal", "SendRetry-EarlyStop", "TurnOwnership", profile("removal", REMOVED, queue=1),
             "queued removed blocked-reporter", "queue remove report finish"),
        Case("execution-removal-pickup", "SendRetry-Safety", "TurnOwnership", profile("overlap", REMOVED, queue=1),
             "queued pickup-during-removal blocked-reporter", "queue remove report finish"),
        Case("execution-pickup", "SendRetry-Safety", "TurnOwnership", profile("pickup", PICKED),
             "queued reporting worker-exit", "queue cancel pickup finish"),
        Case("execution-finished-before-pickup", "SendRetry-Safety", "TurnOwnership", profile("late-pickup", PICKED),
             "queued reported worker-exit", "queue cancel finish pickup"),
        Case("execution-retry-reported", "SendRetry-Safety", "StopAndReceipt", profile("late-retry", RETURNING, workers=2),
             "refused before-publication reported worker-exit", "retry cancel finish pickup"),
        Case("execution-retry", "SendRetry-Safety", "StopAndReceipt", profile("retry", RETURNING, workers=2),
             "refused before-publication reporting worker-exit", "retry cancel pickup finish"),
    ]


def inputs_from_trace(case, trace):
    # The control frees a cancelled turn during removal. Preserve the order
    # of queueing, cancellation and removal, then let the real reporter run.
    require(case.source == "SendRetry-EarlyStop" and trace.loop is None
            and trace.actions == ["Publish True", "StopQueued", "PrematureWithdrawal"],
            f"{case.id}: expected a queued stop before removal, got {trace.actions}")
    return ["queue", "remove", "report", "finish"]
