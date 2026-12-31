-------------------------- MODULE RetryWorkerJoin --------------------------
\* A blocked completion thread keeps a queued cancellation or worker loss from
\* finishing. Who owns the retry's place after the executor removes its task?
EXTENDS SendRetry, Sequences
CONSTANT Fault
ASSUME Fault \in {"none", "early", "startup", "report", "lost"}

VARIABLES queue, held, admitted, reporting, registration, callback, draining,
          requested, spent, jumped, phase, receipt, entries, workerHeld,
          workerDrain, replacement, queued, reporter, competing, releases
Gate == INSTANCE Admission WITH Places <- 2, Variant <- "correct"
Worker == INSTANCE WorkerReplacement WITH QueueSize <- 1, Variant <- "correct",
                                        held <- workerHeld, draining <- workerDrain
gateVars == <<queue, held, admitted, reporting, registration, callback, draining, requested, spent, jumped>>
workerVars == <<phase, receipt, entries, workerHeld, workerDrain, replacement, queued>>
local == <<reporter, competing, releases>>
allVars == <<vars, gateVars, workerVars, local>>

Begin ==
    /\ Init /\ Gate!Init /\ Worker!Init
    /\ reporter = "idle" /\ competing = 0 /\ releases = 0

\* Follow the first turn through a real temporary refusal. We start measuring
\* the two available places when that turn parks and gives its worker back.
Submit == Publish(TRUE) /\ UNCHANGED <<gateVars, workerVars, local>>
Upload == send.turn = 1 /\ EnterProvider /\ UNCHANGED <<gateVars, workerVars, local>>
Refuse == send.turn = 1 /\ ReplyWith("Temporary") /\ UNCHANGED <<gateVars, workerVars, local>>
Park == send.turn = 1 /\ ReleaseWith(TRUE, TRUE) /\ UNCHANGED <<gateVars, workerVars, local>>
Fire == TimerResponds(TRUE) /\ UNCHANGED <<gateVars, workerVars, local>>
Busy ==
    /\ send.phase = "Due" /\ Worker!Occupy /\ Gate!Join("send")
    /\ UNCHANGED <<vars, local>>
Block ==
    /\ phase = "occupied" /\ Gate!Allocate("send") /\ reporter' = "blocked"
    /\ UNCHANGED <<vars, workerVars, competing, releases>>
\* The task blocking the worker leaves and the idle worker expires.
\* The earlier cancelled email still occupies the completion thread.
ExpireWorker ==
    /\ reporter = "blocked" /\ send.phase = "Due" /\ phase = "occupied"
    /\ Gate!Finish("send") /\ phase' = "idle"
    /\ UNCHANGED <<vars, receipt, entries, workerHeld, workerDrain, replacement, queued, local>>
Return ==
    /\ reporter = "blocked" /\ CallRetryExecutor /\ Gate!Join("retry")
    /\ UNCHANGED <<workerVars, local>>
QueueRetry ==
    /\ ExecutorResponds(TRUE) /\ Gate!Allocate("retry") /\ Worker!Retry
    /\ UNCHANGED local

\* Admission can succeed even when execute() subsequently throws while
\* creating the first thread. No worker has taken or queued the retry.
ChargeRetry ==
    /\ phase = "idle" /\ handoff.active /\ Gate!Allocate("retry")
    /\ entries' = 1 /\ receipt' = "451"
    /\ UNCHANGED <<vars, phase, workerHeld, workerDrain, replacement, queued, local>>
FailHandoff ==
    /\ phase = "idle" /\ "retry" \in admitted /\ ExecutorResponds(FALSE)
    /\ Gate!Cancel("retry") /\ Worker!Retire /\ UNCHANGED local

\* Remove the queued task on cancellation. It still owes its report.
CancelRetry ==
    /\ phase \in {"waiting", "replacing"} /\ StopOrDeadline /\ Worker!Retire
    /\ Gate!Cancel("retry") /\ UNCHANGED local
Crash ==
    /\ ("send" \in admitted) /\ (Worker!Crash \/ (phase \in {"withdrawn", "done"} /\ UNCHANGED workerVars))
    /\ Gate!Finish("send") /\ UNCHANGED <<vars, local>>
Lose(step) ==
    /\ step /\ send' = [Decide("ResumeFailed") EXCEPT !.reportOwed = TRUE]
    /\ Gate!Cancel("retry") /\ UNCHANGED <<handoff, shutdown, local>>
Decline == phase = "replacing" /\ Lose(Worker!Decline)
Throw == phase = "replacing" /\ Lose(Worker!Throw)
Detach ==
    /\ phase \in {"withdrawn", "done"} /\ WithdrawTurn
    /\ IF (~send.reportOwed /\ Fault # "lost") \/ (send.result = "ResumeFailed" /\
           ((Fault = "early" /\ replacement = "exit") \/ (Fault = "startup" /\ replacement = "none")))
       THEN Gate!Finish("retry") /\ releases' = releases + 1
       ELSE UNCHANGED <<gateVars, releases>>
    /\ UNCHANGED <<workerVars, reporter, competing>>
Start ==
    /\ Worker!Start /\ EnterProvider /\ UNCHANGED <<gateVars, local>>
Accept == phase = "running" /\ ReplyWith("Accepted") /\ UNCHANGED <<gateVars, workerVars, local>>
Clean == phase = "running" /\ ReleaseWith(TRUE, FALSE) /\ UNCHANGED <<gateVars, workerVars, local>>
\* The completion worker can return independently of the competing sender.
Ready ==
    /\ reporter = "blocked" /\ phase = "withdrawn" /\ send.phase = "Reporting"
    /\ reporter' = "free" /\ UNCHANGED <<vars, gateVars, workerVars, competing, releases>>
Report ==
    /\ phase \in {"running", "withdrawn"} /\ TakeReport
    /\ IF phase = "withdrawn"
       THEN /\ reporter = "free"
            /\ IF send.workerOwed /\ Fault # "report"
               THEN /\ reporting' = reporting \ {"retry"}
                    /\ UNCHANGED <<queue, held, admitted, registration, callback, draining,
                                   requested, spent, jumped, releases>>
               ELSE Gate!Finish("retry") /\ releases' = releases + 1
       ELSE UNCHANGED <<gateVars, releases>>
    /\ UNCHANGED <<workerVars, reporter, competing>>
Notify == ReportResult /\ UNCHANGED <<gateVars, workerVars, local>>
Complete == FinishCompletion /\ UNCHANGED <<gateVars, workerVars, local>>
Leave ==
    /\ send.phase = "Done" /\ Worker!Finish
    /\ IF phase = "running"
       THEN WorkerExit /\ Gate!Finish("retry") /\ releases' = releases + 1
       ELSE UNCHANGED <<vars, gateVars, releases>>
    /\ UNCHANGED <<reporter, competing>>

\* A competing sender can reserve the old worker's place and send while the
\* earlier cancellation observer is blocked. It cannot consume two places.
Ask ==
    /\ "send" \notin admitted /\ (phase = "done" \/ (phase = "withdrawn" /\ ~send.workerOwed))
    /\ Gate!Join("direct") /\ UNCHANGED <<vars, workerVars, local>>
Reserve == Gate!Allocate("direct") /\ UNCHANGED <<vars, workerVars, local>>
Compete ==
    /\ Gate!Consume("direct") /\ competing' = competing + 1
    /\ UNCHANGED <<vars, workerVars, reporter, releases>>
\* A later stop cannot change an already decided refusal. Replay it as a stutter.
LateCancel == send.result = "ResumeFailed" /\ UNCHANGED allVars
Respond ==
    /\ Gate!Finish("direct") /\ reporter' = "free"
    /\ UNCHANGED <<vars, workerVars, competing, releases>>

Settled == phase = "done" /\ reporter = "free" /\ Finished /\ Gate!Free = 2 /\ competing = 1
Advance ==
    \/ Submit \/ Upload \/ Refuse \/ Park \/ Fire \/ Busy \/ Block \/ Return \/ QueueRetry
    \/ ExpireWorker \/ ChargeRetry \/ FailHandoff
    \/ CancelRetry \/ Crash \/ Decline \/ Throw \/ Detach \/ Start \/ Accept \/ Clean
    \/ LateCancel \/ Ready \/ Report \/ Notify \/ Complete \/ Leave \/ Ask \/ Reserve \/ Compete \/ Respond
    \/ Settled /\ UNCHANGED allVars
Run == Begin /\ [][Advance]_allVars /\ WF_allVars(Advance)
ReturnsBoth == <>Settled
RetryPlace ==
    /\ (send.turn = 2 /\ ~handoff.active => ("retry" \in admitted <=> send.place = 2))
    /\ ("retry" \in reporting <=> send.reportOwed)
    /\ (send.phase = "Done" /\ phase = "done" => releases = IF send.workerOwed THEN 0 ELSE 1)
    /\ releases <= 1 /\ competing <= 1
Safe ==
    /\ Gate!Conservation /\ Worker!SoleOwner /\ TurnOwnership /\ StopAndReceipt
    /\ SingleDecision /\ OneCleanupPerEntry /\ WorkerHeldThroughCompletion
    /\ (entries = 2 => send.entries = {1, 2})
    /\ (Settled => competing = 1 /\ entries = Cardinality(send.entries))

ParkedRoom == IF Gate!Free = 2 /\ send.ticket THEN "two" ELSE "held"
AtStartup == IF "retry" \in admitted /\ send.workerOwed THEN "charged" ELSE "free"
AtQueue == IF queued /\ Gate!Free = 0 THEN "full" ELSE "open"
AfterExit ==
    (IF "retry" \in reporting THEN "pending/" ELSE "none/")
    \o (IF Gate!Free = 0 THEN "busy" ELSE "free")
Outcome ==
    (CASE send.stopped -> "cancelled-451" [] send.receipt = "Temporary" -> "451" [] OTHER -> "accepted")
    \o (IF competing + Cardinality(send.entries) = 2 THEN "/2" ELSE "/3")
Restored == IF Settled THEN "two" ELSE "held"

\* Reachability checks keep the newly represented acknowledgement orders.
NoReportFirstWitness ==
    ~(send.result = "ResumeFailed" /\ send.phase = "Notifying" /\ send.workerOwed
      /\ "retry" \in admitted /\ "retry" \notin reporting /\ releases = 0)
NoCompletedReportFirstWitness ==
    ~(send.result = "ResumeFailed" /\ send.phase = "Done" /\ phase = "done"
      /\ send.workerOwed /\ "retry" \in admitted /\ releases = 0)
NoReportFirstReleaseWitness ==
    [][~(send.result = "ResumeFailed" /\ send.phase = "Notifying" /\ send.workerOwed
         /\ ~send'.workerOwed /\ send'.place = 0 /\ releases' = 1)]_allVars
=============================================================================
