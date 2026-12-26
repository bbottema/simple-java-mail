----------------------------- MODULE SendRetry -----------------------------
\* Can an outbox stop while an executor handles a retry through A -> B -> C?
\* Start after admission but before enqueue. A is the caller, B the intermediate
\* failover Mailer and C the selected relay. D has no stake in this operation.
EXTENDS Naturals, FiniteSets

CONSTANT Guard, StopOverridesAcceptance, ReleaseBeforeReporting
Participants == {"A", "B", "C"}
\* The initial submission and two retries let a late response race a new turn.
LastTurn == 3
ASSUME Guard \in {"A", "Ends", "All"}

VARIABLES send, handoff, shutdown
vars == <<send, handoff, shutdown>>

\* The turn number identifies the owner of the executor place. Zero means free.
\* A waiting permit and an executor place have different lifetimes.
Init ==
    /\ send = [phase |-> "Publishing", turn |-> 1, place |-> 1, ticket |-> FALSE,
               workerOwed |-> TRUE, reportOwed |-> FALSE,
               entries |-> {}, cleanups |-> 0, cleanupFailed |-> FALSE, receipt |-> "None",
               stopped |-> FALSE, stoppedDuringCleanup |-> FALSE, entriesAtStop |-> {},
               result |-> "Open", decisions |-> 0, owners |-> Participants]
    /\ handoff = [active |-> FALSE, turn |-> 0, guards |-> {}, calledClose |-> "None",
                  blocked |-> FALSE, lateThrow |-> FALSE]
    /\ shutdown = "Open"

\* A competing lifecycle close begins draining. The send already owns its
\* participants, including when no worker is running during the delay.
BeginShutdown ==
    /\ shutdown = "Open" /\ send.phase # "Done"
    /\ shutdown' = "Draining"
    /\ UNCHANGED <<send, handoff>>

FinishShutdown ==
    /\ shutdown = "Draining" /\ send.owners = {} /\ send.place = 0
    /\ shutdown' = "Closed"
    /\ UNCHANGED <<send, handoff>>

\* Freeze the winner before scheduling reporting. A late cancellation must
\* leave a real refusal intact, even when the reporting worker is busy.
Decide(reason) ==
    [send EXCEPT !.phase = "Reporting", !.result = reason, !.decisions = @ + 1]

Publish(started) ==
    /\ send.phase = "Publishing"
    /\ send' = IF started THEN [send EXCEPT !.phase = "Queued"]
               ELSE [Decide("WorkerLost") EXCEPT !.reportOwed = TRUE]
    /\ UNCHANGED <<handoff, shutdown>>

PublishInitial == \E started \in BOOLEAN : Publish(started)

StopOrDeadline ==
    /\ ~send.stopped /\ send.result = "Open"
    /\ LET stopped == [send EXCEPT !.stopped = TRUE, !.stoppedDuringCleanup = send.phase = "Cleaning",
                            !.entriesAtStop = send.entries]
       IN send' = IF send.phase \in {"Submitting", "Cleaning"}
                  THEN stopped
                  ELSE [stopped EXCEPT !.phase = "Reporting", !.result = "Stopped",
                                       !.reportOwed = send.place # 0, !.decisions = @ + 1]
    /\ UNCHANGED <<handoff, shutdown>>

\* An executor can run the retry inline before returning from execute().
EnterProvider ==
    /\ send.phase \in {"Queued", "CallingExecutor"}
    /\ send' = [send EXCEPT !.phase = "Submitting", !.ticket = FALSE,
                             !.entries = @ \cup {send.turn}, !.receipt = "None"]
    /\ UNCHANGED <<handoff, shutdown>>

ReplyWith(reply) ==
    /\ send.phase = "Submitting"
    /\ send' = [send EXCEPT !.phase = "Cleaning", !.receipt = reply]
    /\ UNCHANGED <<handoff, shutdown>>

ProviderReply ==
    \E reply \in {"Accepted", "Partial", "Uncertain", "Temporary"} : ReplyWith(reply)

\* Only a confirmed temporary whole-message refusal permits another attempt.
\* A parked turn includes returning the worker before activating its timer.
\* On a terminal turn, transport cleanup alone cannot free the worker.
ReleaseWith(cleanupOK, permit) ==
    /\ send.phase = "Cleaning"
    /\ LET retry == cleanupOK /\ permit /\ ~send.stopped
                    /\ send.receipt = "Temporary" /\ send.turn < LastTurn
           stopWins == (send.stopped /\ send.receipt # "Accepted")
                       \/ (StopOverridesAcceptance /\ send.stoppedDuringCleanup)
           reason == CASE stopWins -> "Stopped"
                       [] ~stopWins /\ ~cleanupOK -> "CleanupFailed"
                       [] OTHER -> "Result"
           next == IF retry
                   THEN [send EXCEPT !.phase = "Parked", !.ticket = TRUE, !.turn = @ + 1]
                   ELSE Decide(reason)
           returned == retry \/ (ReleaseBeforeReporting /\ cleanupOK
                                  /\ send.receipt = "Accepted" /\ ~send.stopped)
       IN send' = [next EXCEPT !.place = IF returned THEN 0 ELSE @, !.workerOwed = ~returned,
                                !.cleanups = @ + 1, !.cleanupFailed = ~cleanupOK]
    /\ UNCHANGED <<handoff, shutdown>>

ReleaseAttempt == \E cleanupOK, permit \in BOOLEAN : ReleaseWith(cleanupOK, permit)

\* The timer can reject the request. Delay is represented by event order.
TimerResponds(fired) ==
    /\ send.phase = "Parked"
    /\ send' = IF fired THEN [send EXCEPT !.phase = "Due"] ELSE Decide("ResumeFailed")
    /\ UNCHANGED <<handoff, shutdown>>

TimerReply == \E fired \in BOOLEAN : TimerResponds(fired)

Guards == CASE Guard = "A" -> {"A"}
            [] Guard = "Ends" -> {"A", "C"}
            [] OTHER -> send.owners

\* A returning turn can enter during graceful drain. The previous place
\* must have been returned before it competes for the next one.
CallRetryExecutor ==
    /\ send.phase = "Due" /\ send.place = 0 /\ ~handoff.active
    /\ send' = [send EXCEPT !.phase = "CallingExecutor", !.place = send.turn,
                             !.workerOwed = TRUE]
    /\ handoff' = [handoff EXCEPT !.active = TRUE, !.turn = send.turn,
                   !.calledClose = "None", !.guards = Guards]
    /\ UNCHANGED shutdown

\* A rejection handler, thread factory or inline task can call close().
\* Closing a retained owner would wait on the very call making the request.
ReenterClose(who) ==
    /\ handoff.active /\ handoff.calledClose = "None"
    /\ handoff' = [handoff EXCEPT !.calledClose = who,
                    !.blocked = who \in send.owners /\ who \notin handoff.guards]
    /\ UNCHANGED <<send, shutdown>>

\* Returning after inline execution or withdrawal cannot reject the turn
\* that has already started, publish a second result or erase its receipt.
ExecutorResponds(accepted) ==
    /\ handoff.active /\ ~handoff.blocked
    /\ send' = IF handoff.turn # send.turn \/ send.phase # "CallingExecutor" THEN send
               ELSE IF accepted THEN [send EXCEPT !.phase = "Queued"]
               ELSE [Decide("ResumeFailed") EXCEPT !.reportOwed = TRUE]
    /\ handoff' = [handoff EXCEPT !.active = FALSE, !.guards = {},
                   !.lateThrow = @ \/ (~accepted /\ handoff.turn # send.turn
                                       /\ send.phase = "Parked")]
    /\ UNCHANGED shutdown

ExecutorReply == \E accepted \in BOOLEAN : ExecutorResponds(accepted)

\* Removal and the completion worker can arrive in either order. The second
\* acknowledgement frees the place. Only reporting releases a retry permit.
CanWithdraw ==
    /\ send.turn \notin send.entries
    /\ send.phase \in {"Reporting", "Notifying", "Completing", "Done"} /\ send.workerOwed
    /\ ~handoff.active

WithdrawTurn ==
    /\ CanWithdraw
    /\ send' = [send EXCEPT !.workerOwed = FALSE, !.place = IF send.reportOwed THEN @ ELSE 0]
    /\ UNCHANGED <<handoff, shutdown>>

\* Ordinary sends release delegated scopes before notifying. The initiating
\* Mailer remains responsible until synchronous completion callbacks return.
TakeReport ==
    /\ send.phase = "Reporting"
    /\ send' = [send EXCEPT !.phase = "Notifying", !.owners = {"A"}, !.ticket = FALSE,
                !.reportOwed = FALSE, !.place = IF send.workerOwed THEN @ ELSE 0]
    /\ UNCHANGED <<handoff, shutdown>>

ReportResult ==
    /\ send.phase = "Notifying"
    /\ send' = [send EXCEPT !.phase = "Completing"]
    /\ UNCHANGED <<handoff, shutdown>>

FinishCompletion ==
    /\ send.phase = "Completing"
    /\ send' = [send EXCEPT !.phase = "Done", !.owners = {}]
    /\ UNCHANGED <<handoff, shutdown>>

\* An executed turn gives back its place in afterExecute. An unstarted turn
\* still uses WithdrawTurn and TakeReport, which can arrive in either order.
WorkerExit ==
    /\ send.phase = "Done" /\ send.turn \in send.entries /\ send.workerOwed
    /\ send' = [send EXCEPT !.place = 0, !.workerOwed = FALSE]
    /\ UNCHANGED <<handoff, shutdown>>

Finished == send.phase = "Done" /\ send.place = 0 /\ ~handoff.active /\ shutdown # "Draining"
Next ==
    \/ BeginShutdown
    \/ FinishShutdown
    \/ PublishInitial
    \/ StopOrDeadline
    \/ EnterProvider
    \/ ProviderReply
    \/ ReleaseAttempt
    \/ TimerReply
    \/ CallRetryExecutor
    \/ \E who \in Participants \cup {"D"} : ReenterClose(who)
    \/ ExecutorReply
    \/ WithdrawTurn
    \/ TakeReport
    \/ ReportResult
    \/ FinishCompletion
    \/ WorkerExit
    \/ Finished /\ UNCHANGED vars

Send == Init /\ [][Next]_vars

\* Negative control only. A queued task has been removed while the reporter
\* is busy. Giving the place back here would admit another send too soon.
PrematureWithdrawal ==
    /\ CanWithdraw /\ send.stopped /\ send.reportOwed
    /\ send' = [send EXCEPT !.workerOwed = FALSE, !.place = 0]
    /\ UNCHANGED <<handoff, shutdown>>

StopQueued == send.phase = "Queued" /\ StopOrDeadline
EarlyStop == Init /\ [][Publish(TRUE) \/ StopQueued \/ PrematureWithdrawal]_vars

\* Capacity returns to a due retry, timers and executors run or explicitly
\* reject work, and provider, cleanup and reporting calls eventually return.
\* No fairness is required of shutdown, re-entry or the user's stop request.
FairSend ==
    /\ Send
    /\ WF_vars(PublishInitial)
    /\ WF_vars(FinishShutdown)
    /\ WF_vars(TimerReply)
    /\ WF_vars(CallRetryExecutor)
    /\ WF_vars(ExecutorReply)
    /\ WF_vars(EnterProvider)
    /\ WF_vars(ProviderReply)
    /\ WF_vars(ReleaseAttempt)
    /\ WF_vars(WithdrawTurn)
    /\ WF_vars(TakeReport)
    /\ WF_vars(ReportResult)
    /\ WF_vars(FinishCompletion)
    /\ WF_vars(WorkerExit)

\* A caller never waits for itself or blocks an unrelated Mailer.
CannotWaitOnSelf ==
    /\ ~handoff.blocked
    /\ handoff.guards \subseteq Participants
    /\ (~handoff.active => handoff.guards = {})

\* Every submission has exactly one cleanup, still owed while it is active.
OneCleanupPerEntry ==
    Cardinality(send.entries) = send.cleanups +
        (IF send.phase \in {"Submitting", "Cleaning"} THEN 1 ELSE 0)

\* A successful result can already be visible while the worker remains occupied.
WorkerHeldThroughCompletion ==
    (send.phase \in {"Reporting", "Notifying", "Completing"} /\ send.turn \in send.entries)
        => send.place = send.turn

\* Cleanup failure can coexist with acceptance, even under a late stop.
AcceptedOutcome ==
    (send.receipt = "Accepted" /\ send.result # "Open")
        => send.result = (IF send.cleanupFailed THEN "CleanupFailed" ELSE "Result")

\* No stopped operation restarts. A failed resumption keeps the first refusal.
StopAndReceipt ==
    /\ (send.stopped => send.entries = send.entriesAtStop)
    /\ (send.result = "ResumeFailed" => send.receipt = "Temporary")
    /\ (send.turn > 1 /\ send.turn \notin send.entries => send.receipt = "Temporary")
    /\ (send.phase = "Done" /\ send.entries # {} => send.receipt # "None")

\* Only the current turn owns a place. A parked operation keeps all owners.
TurnOwnership ==
    /\ send.place \in {0, send.turn}
    /\ (send.place # 0 <=> send.workerOwed \/ send.reportOwed)
    /\ (send.reportOwed => send.phase = "Reporting")
    /\ (send.phase \in {"Publishing", "Queued", "CallingExecutor", "Submitting", "Cleaning"} => send.place = send.turn)
    /\ (send.phase \in {"Parked", "Due"} => send.place = 0 /\ send.ticket)
    /\ (send.ticket <=> send.turn > 1 /\ send.turn \notin send.entries
                        /\ send.phase \notin {"Notifying", "Completing", "Done"})
    /\ (send.owners = CASE send.phase = "Done" -> {}
                        [] send.phase \in {"Notifying", "Completing"} -> {"A"}
                        [] OTHER -> Participants)
    /\ (shutdown = "Closed" => send.owners = {} /\ send.place = 0)
    /\ (send.phase = "Done" => send.owners = {} /\ ~send.ticket)

SingleDecision ==
    send.decisions = (IF send.phase \in {"Reporting", "Notifying", "Completing", "Done"} THEN 1 ELSE 0)

\* Rejection of an earlier handoff leaves the new turn and its permit intact.
StaleReplyIsHarmless ==
    [][(handoff.active /\ ~handoff'.active /\ handoff.turn # send.turn) => send' = send]_vars

\* No retry after partial, uncertain or confirmed acceptance, even if cleanup
\* failed. No later callback can alter the decision or its receipt.
SubmissionSafety ==
    [][/\ (send'.entries # send.entries =>
                ~send.stopped /\ (send.turn = 1 \/ send.receipt = "Temporary"))
       /\ (send.result # "Open" => send'.result = send.result /\ send'.receipt = send.receipt)]_vars

EventuallyDone == <>Finished

\* A retry runs inline and parks a successor before execute throws. The
\* successor guards B, reaches acceptance and lets the Mailers finish closing.
NoInlineRetryWitness ==
    ~(Finished /\ shutdown = "Closed" /\ handoff.calledClose = "B" /\ handoff.lateThrow
      /\ send.receipt = "Accepted" /\ send.result = "Result")
=============================================================================
