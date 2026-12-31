----------------------------- MODULE SendRetry -----------------------------
\* Can an outbox stop while an executor handles a retry through A -> B -> C?
\* Start after admission but before enqueue. A is the caller, B the intermediate
\* failover Mailer and C the selected relay. D has no stake in this operation.
EXTENDS Naturals, FiniteSets, WorkerHandoff

CONSTANT Guard, StopOverridesAcceptance, ReleaseBeforeReporting
Participants == {"A", "B", "C"}
\* The initial submission and two retries let a late response race a new turn.
LastTurn == 3
ASSUME Guard \in {"A", "Ends", "All"}

VARIABLES send, shutdown
vars == <<send, handoff, shutdown>>

\* The turn number identifies the owner of the executor place. Zero means free.
\* A waiting permit and an executor place have different lifetimes.
Init ==
    /\ send = [phase |-> "Publishing", turn |-> 1, place |-> 1, ticket |-> FALSE,
               workerOwed |-> TRUE, reportOwed |-> FALSE, started |-> FALSE,
               entries |-> {}, cleanups |-> 0, cleanupFailed |-> FALSE, receipt |-> "None",
               stopped |-> FALSE, stoppedDuringCleanup |-> FALSE, entriesAtStop |-> {},
               result |-> "Open", decisions |-> 0, owners |-> Participants]
    /\ handoff = [active |-> FALSE, turn |-> 0, guards |-> {}, calledClose |-> "None",
                  blocked |-> FALSE, lateThrow |-> FALSE, initialPending |-> TRUE,
                  initialFailure |-> "None", physical |-> "Idle", lostExit |-> FALSE]
    /\ shutdown = "Open"

\* A competing lifecycle close begins draining. The send already owns its
\* participants, including when no worker is running during the delay.
BeginShutdown ==
    /\ shutdown = "Open" /\ send.phase # "Done"
    /\ shutdown' = "Draining"
    /\ UNCHANGED <<send, handoff>>

\* Observe the joint drain of owners and this executor place. A borrower can
\* finish closeAsync when its owners drain, before a supplier returns the place.
FinishShutdown ==
    /\ shutdown = "Draining" /\ send.owners = {} /\ send.place = 0
    /\ shutdown' = "Closed"
    /\ UNCHANGED <<send, handoff>>

\* Freeze the winner before scheduling reporting. A late cancellation must
\* leave a real refusal intact, even when the reporting worker is busy.
Decide(reason) ==
    [send EXCEPT !.phase = "Reporting", !.result = reason, !.decisions = @ + 1]

\* Idle permits the original uninterrupted handoffs. Once the executor
\* takes or removes this task, only the winner can return its place.
InTransfer == send.phase \in {"Publishing", "CallingExecutor"}
Claimable == InTransfer \/ send.phase = "Queued"
\* A stop retires the turn under the operation lock, before removing its
\* wrapper. The worker can beat removal. Removal can also miss a retry
\* before enqueue. Its starter can then fail even after the reporter exits.
StoppedWithWrapper ==
    /\ send.result = "Stopped" /\ handoff.initialFailure = "None"
    /\ send.workerOwed /\ ~send.started
StoppedInFlight == StoppedWithWrapper /\ handoff.active /\ handoff.turn = send.turn
TakeWrapper == (Claimable \/ StoppedWithWrapper) /\ WorkerTakes /\ UNCHANGED <<send, shutdown>>
RemoveByPeer == (Claimable \/ StoppedWithWrapper) /\ PeerRemoves /\ UNCHANGED <<send, shutdown>>
StartWrapper == WorkerStarts /\ UNCHANGED <<send, shutdown>>
CacheTurn == ReadOperation(Claimable) /\ UNCHANGED <<send, shutdown>>
PeerWinsExit == ClaimPeerExit /\ UNCHANGED <<send, shutdown>>
\* The initial direct failure uses RejectInitial. A retry starter calls
\* the operation before returning even an uncontested wrapper.
StarterWinsExit ==
    /\ InTransfer \/ StoppedInFlight
    /\ ClaimStartupExit(send.turn > 1) /\ UNCHANGED <<send, shutdown>>
StarterLosesExit ==
    /\ InTransfer \/ StoppedInFlight
    /\ MissStartupExit /\ UNCHANGED <<send, shutdown>>

\* The initial caller freezes rejection only after giving back the place
\* when it won exit. If it lost, that worker or peer still owes the place.
StartupReturn ==
    /\ Physical = "Starter" /\ send.phase = "Publishing"
    /\ send' = [send EXCEPT !.phase = "Rejecting", !.place = 0, !.workerOwed = FALSE]
    /\ handoff' = [ClearPhysical EXCEPT !.initialFailure = "Factory"]
    /\ UNCHANGED shutdown
CallerWinsAfterLoss ==
    /\ handoff.lostExit /\ send.phase = "Publishing"
    /\ send' = Decide("Rejected")
    /\ handoff' = [handoff EXCEPT !.initialPending = FALSE, !.lostExit = FALSE,
                      !.initialFailure = IF Physical = "Peer" THEN "LostPeer" ELSE "LostWorker"]
    /\ UNCHANGED shutdown

\* A peer must recheck the operation after winning physical retirement.
\* A retry startup failure posts reporting before leftExecutor. Its caller
\* can still have an active handoff while the reporter finishes.
RetirementCallback ==
    /\ Physical = "Peer" \/ (Physical = "Starter" /\ send.turn > 1)
    /\ send' = IF ~Claimable THEN send
               ELSE [Decide(IF send.turn = 1 THEN IF send.stopped THEN "Stopped" ELSE "WorkerLost"
                            ELSE "ResumeFailed") EXCEPT !.reportOwed = TRUE]
    /\ handoff' = [AfterCallback EXCEPT !.initialFailure = IF Claimable /\ send.turn = 1 THEN "PeerStranded" ELSE @]
    /\ UNCHANGED shutdown

\* Read before retirement does not authorize submission after retirement.
SkipStale == ~Claimable /\ DiscardCached /\ UNCHANGED <<send, shutdown>>
SkipExit == ClaimWorkerExit /\ UNCHANGED <<send, shutdown>>
LeftExecutor == [send EXCEPT !.workerOwed = FALSE, !.place = IF send.reportOwed THEN @ ELSE 0]
PhysicalReturn ==
    /\ ReturnWrapper /\ send' = LeftExecutor
    /\ UNCHANGED shutdown

\* The direct path abbreviates the uncontested exit and leftExecutor.
RejectInitial(cause) ==
    /\ Physical = "Idle"
    /\ send.phase = "Publishing" /\ handoff.initialPending
    /\ send' = [send EXCEPT !.phase = "Rejecting", !.place = 0, !.workerOwed = FALSE]
    /\ handoff' = [handoff EXCEPT !.initialFailure = cause]
    /\ UNCHANGED shutdown

\* A null factory can leave a buffered task accepted without any worker.
\* The thread that removes it calls workerUnavailable before leftExecutor.
\* A separate reporter can complete the entire operation in between.
RetireInitial(origin) ==
    /\ Physical = "Idle"
    /\ send' = [Decide(IF send.stopped THEN "Stopped" ELSE "WorkerLost")
                EXCEPT !.reportOwed = TRUE]
    /\ handoff' = [handoff EXCEPT !.initialFailure = origin]
    /\ UNCHANGED shutdown

\* The submitter can remove the task during execute. A peer can remove a
\* queued task after publication, or race the submitter still in execute.
StrandInitial ==
    /\ send.turn = 1 /\ send.phase \in {"Publishing", "Queued"}
    /\ RetireInitial(IF handoff.initialPending THEN "Stranded" ELSE "PeerStranded")

StrandByPeer ==
    /\ send.phase = "Publishing" /\ handoff.initialPending
    /\ RetireInitial("PeerStranded")

\* Only a normal return can acknowledge queued work. A direct throw after
\* startingWorkerHandoff preserves a factory's own RejectedExecutionException.
\* A reply after pickup or retirement must leave that winner intact.
Publish(started) ==
    /\ handoff.initialPending
    /\ (send.phase = "Publishing" => started /\ ~handoff.lostExit /\ Physical # "Starter")
    /\ (send.phase = "Rejecting" => ~started)
    /\ (handoff.initialFailure = "Stranded" => ~send.workerOwed)
    /\ send' = CASE send.phase = "Rejecting" ->
                       Decide(IF handoff.initialFailure = "Factory" THEN "Rejected"
                              ELSE IF send.stopped THEN "Stopped" ELSE "Capacity")
                 [] send.phase = "Publishing" ->
                       IF send.stopped THEN [Decide("Stopped") EXCEPT !.reportOwed = TRUE]
                       ELSE [send EXCEPT !.phase = "Queued"]
                 [] OTHER -> send
    /\ handoff' = [handoff EXCEPT !.initialPending = FALSE]
    /\ UNCHANGED shutdown

PublishInitial == \E started \in BOOLEAN : Publish(started)

\* The worker can claim the initial turn before or after execute returns.
\* A stop before provider entry leaves that worker responsible for reporting
\* and holding its place through completion.
PickUpInitial ==
    /\ CanClaim
    /\ send.turn = 1 /\ send.phase \in {"Publishing", "Queued"}
    /\ send' = IF send.stopped
               THEN [Decide("Stopped") EXCEPT !.started = TRUE]
               ELSE [send EXCEPT !.phase = "Picked", !.started = TRUE]
    /\ handoff' = ClearPhysical
    /\ UNCHANGED shutdown

\* runTurn takes ownership before executeAndComplete releases the retry
\* ticket. A stop on either side waits for the worker's own control check.
PickUpRetry ==
    /\ CanClaim
    /\ send.turn > 1 /\ send.phase \in {"Queued", "CallingExecutor"}
    /\ send' = [send EXCEPT !.phase = "Claimed", !.started = TRUE]
    /\ handoff' = ClearPhysical
    /\ UNCHANGED shutdown

ReleaseRetryTicket ==
    /\ send.phase = "Claimed"
    /\ send' = [send EXCEPT !.phase = "Picked", !.ticket = FALSE]
    /\ UNCHANGED <<handoff, shutdown>>

CheckStopped ==
    /\ send.phase = "Picked" /\ send.stopped
    /\ send' = Decide("Stopped")
    /\ UNCHANGED <<handoff, shutdown>>

StopOrDeadline ==
    /\ ~send.stopped /\ send.result = "Open"
    /\ LET stopped == [send EXCEPT !.stopped = TRUE, !.stoppedDuringCleanup = send.phase = "Cleaning",
                            !.entriesAtStop = send.entries]
       IN send' = IF send.phase \in {"Publishing", "Rejecting", "Claimed", "Picked", "Submitting", "Cleaning"}
                  THEN stopped
                  ELSE [stopped EXCEPT !.phase = "Reporting", !.result = "Stopped",
                                       !.reportOwed = send.place # 0, !.decisions = @ + 1]
    /\ UNCHANGED <<handoff, shutdown>>

\* The direct Queued and CallingExecutor edges abbreviate an uninterrupted
\* pickup, ticket release and provider entry, including inline execution.
EnterProvider ==
    /\ Physical = "Idle"
    /\ send.phase \in {"Picked", "Queued", "CallingExecutor"} /\ ~send.stopped
    /\ send' = [send EXCEPT !.phase = "Submitting", !.ticket = FALSE, !.started = TRUE,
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
                   THEN [send EXCEPT !.phase = "Parked", !.ticket = TRUE, !.turn = @ + 1, !.started = FALSE]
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
    /\ Physical \notin {"Starter", "StarterLeaving"}
    /\ (accepted => ~handoff.lostExit)
    /\ (~accepted /\ send.phase = "CallingExecutor" => Physical = "Idle" \/ handoff.lostExit)
    /\ handoff.active /\ ~handoff.blocked
    /\ send' = IF handoff.turn # send.turn \/ send.phase # "CallingExecutor" THEN send
               ELSE IF accepted THEN [send EXCEPT !.phase = "Queued"]
               ELSE [Decide("ResumeFailed") EXCEPT !.reportOwed = TRUE]
    /\ handoff' = [handoff EXCEPT !.active = FALSE, !.guards = {}, !.lostExit = FALSE,
                   !.lateThrow = @ \/ (~accepted /\ handoff.turn # send.turn
                                       /\ send.phase = "Parked")]
    /\ UNCHANGED shutdown

ExecutorReply == \E accepted \in BOOLEAN : ExecutorResponds(accepted)

\* Removal and the completion worker can arrive in either order. The second
\* acknowledgement frees the place. Reporting returns an unstarted retry's
\* ticket. A picked retry gives it back before the worker checks for a stop.
CanWithdraw ==
    /\ Physical = "Idle"
    /\ ~send.started
    /\ send.phase \in {"Reporting", "Notifying", "Completing", "Done"} /\ send.workerOwed
    /\ ~handoff.active \/ StoppedInFlight

WithdrawTurn ==
    /\ CanWithdraw
    /\ send' = LeftExecutor
    /\ UNCHANGED <<handoff, shutdown>>

\* reportOwed denotes a deferred gate acknowledgement only. The caller or
\* worker runs TakeReport itself on a synchronous path.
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

\* The logical worker returns its place in afterExecute. Without pickup,
\* PhysicalReturn or WithdrawTurn can race TakeReport in either order.
WorkerExit ==
    /\ send.phase = "Done" /\ send.started /\ send.workerOwed
    /\ send' = [send EXCEPT !.place = 0, !.workerOwed = FALSE]
    /\ UNCHANGED <<handoff, shutdown>>

Finished == send.phase = "Done" /\ send.place = 0 /\ ~handoff.active /\ ~handoff.initialPending /\ shutdown # "Draining"

WrapperSteps ==
    \/ StartWrapper \/ CacheTurn \/ PeerWinsExit \/ StarterWinsExit
    \/ StarterLosesExit \/ StartupReturn \/ CallerWinsAfterLoss
    \/ RetirementCallback \/ SkipStale \/ SkipExit \/ PhysicalReturn
    \/ PickUpInitial \/ PickUpRetry

Next ==
    \/ BeginShutdown
    \/ FinishShutdown
    \/ PublishInitial
    \/ \E cause \in {"Factory", "Capacity"} : RejectInitial(cause)
    \/ StrandInitial
    \/ StrandByPeer
    \/ TakeWrapper
    \/ RemoveByPeer
    \/ WrapperSteps
    \/ ReleaseRetryTicket
    \/ CheckStopped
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

\* Negative control: the initial caller has not acknowledged execute yet.
\* Reporting here would release its admission and complete the result early.
PrematureInitialStop ==
    /\ send.phase = "Publishing" /\ ~send.stopped
    /\ send' = [Decide("Stopped") EXCEPT !.stopped = TRUE, !.entriesAtStop = send.entries,
                                          !.reportOwed = TRUE]
    /\ UNCHANGED <<handoff, shutdown>>
EarlyInitialStop == Init /\ [][PrematureInitialStop]_vars

StopQueued == send.phase = "Queued" /\ StopOrDeadline
EarlyStop == Init /\ [][Publish(TRUE) \/ StopQueued \/ PrematureWithdrawal]_vars

\* Controls isolate errors that otherwise have the same terminal place count.
DeferRejection ==
    /\ send.phase = "Publishing"
    /\ send' = [Decide("Capacity") EXCEPT !.reportOwed = TRUE]
    /\ handoff' = [handoff EXCEPT !.initialPending = FALSE, !.initialFailure = "Capacity"]
    /\ UNCHANGED shutdown

TranslateRejection ==
    /\ send.phase = "Rejecting" /\ handoff.initialFailure = "Factory" /\ send.stopped
    /\ send' = Decide("Stopped")
    /\ handoff' = [handoff EXCEPT !.initialPending = FALSE]
    /\ UNCHANGED shutdown

EarlyStrandedReply ==
    /\ handoff.initialPending /\ handoff.initialFailure = "Stranded" /\ send.workerOwed
    /\ handoff' = [handoff EXCEPT !.initialPending = FALSE]
    /\ UNCHANGED <<send, shutdown>>

KeepRetryTicket ==
    /\ send.phase = "Claimed" /\ send.stopped
    /\ send' = Decide("Stopped")
    /\ UNCHANGED <<handoff, shutdown>>

Deferred == Init /\ [][Next \/ DeferRejection]_vars
Translated == Init /\ [][Next \/ TranslateRejection]_vars
EarlyStranded == Init /\ [][Next \/ EarlyStrandedReply]_vars
KeptTicket == Init /\ [][Next \/ KeepRetryTicket]_vars

\* Capacity returns to a due retry, timers and executors run or explicitly
\* reject work, and provider, cleanup and reporting calls eventually return.
\* No fairness is required of shutdown, re-entry or the user's stop request.
SendProgress ==
    /\ WF_vars(PublishInitial)
    /\ WF_vars(ReleaseRetryTicket)
    /\ WF_vars(CheckStopped)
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

\* Every outstanding wrapper step advances toward logical pickup or
\* physical return. No other wrapper can progress on this turn.
WrapperProgress == Physical # "Idle" /\ WrapperSteps
FairSend == Send /\ SendProgress /\ WF_vars(WrapperProgress)

\* Remove progress only after start. The peer, starter and initial caller
\* still have to act, so this control cannot pass by stalling a peer.
NoWorkerFairness ==
    /\ Send /\ SendProgress
    /\ WF_vars((Physical \notin {"Started", "Cached", "Skip", "WorkerLeaving"} /\ WrapperProgress)
               \/ CallerWinsAfterLoss)

\* Deliberate fault. The worker discards the stale reference but loses
\* its exit. Even a fair executor cannot advance the stranded wrapper.
StrandStoppedRetry ==
    /\ send.turn > 1 /\ send.stopped /\ Physical \in {"Cached", "Stranded"}
    /\ SetPhysical("Stranded") /\ UNCHANGED <<send, shutdown>>
StrandedRetry ==
    /\ Init /\ [][Next \/ StrandStoppedRetry]_vars
    /\ SendProgress /\ WF_vars(WrapperProgress)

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
    (send.phase \in {"Reporting", "Notifying", "Completing"} /\ send.started)
        => send.place = send.turn /\ send.workerOwed /\ ~send.reportOwed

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
    /\ (send.phase \in {"Publishing", "Claimed", "Picked", "Queued", "CallingExecutor", "Submitting", "Cleaning"} => send.place = send.turn)
    /\ (send.phase \in {"Parked", "Due"} => send.place = 0 /\ send.ticket)
    /\ (send.ticket <=> send.turn > 1 /\
            (send.phase \in {"Parked", "Due", "CallingExecutor", "Queued", "Claimed"}
             \/ (send.phase = "Reporting" /\ ~send.started)))
    /\ (send.owners = CASE send.phase = "Done" -> {}
                        [] send.phase \in {"Notifying", "Completing"} -> {"A"}
                        [] OTHER -> Participants)
    /\ (shutdown = "Closed" => send.owners = {} /\ send.place = 0)
    /\ (send.phase = "Done" => send.owners = {} /\ ~send.ticket)

SingleDecision ==
    send.decisions = (IF send.phase \in {"Reporting", "Notifying", "Completing", "Done"} THEN 1 ELSE 0)

\* Rejection of an earlier handoff leaves the new turn and its permit intact.
StaleReplyIsHarmless ==
    [][(handoff.active /\ ~handoff'.active
        /\ (handoff.turn # send.turn \/ send.phase # "CallingExecutor")) => send' = send]_vars

\* Initial return cannot undo pickup, reporting, or a later parked turn.
InitialReplyIsHarmless ==
    [][(handoff.initialPending /\ ~handoff'.initialPending /\ send.phase \notin {"Publishing", "Rejecting"})
       => send' = send]_vars

\* The caller retiring its own buffered task must acknowledge leftExecutor
\* before returning from execute, even when the reporter has finished.
StrandedExitFirst ==
    [][(handoff.initialPending /\ handoff.initialFailure = "Stranded" /\ send.workerOwed)
       => handoff'.initialPending]_vars

StartupOwnership ==
    /\ (handoff.initialFailure # "None" =>
            send.turn = 1 /\ ~send.started /\ send.entries = {} /\ send.receipt = "None")
    /\ (handoff.initialFailure \in {"LostWorker","LostPeer"} =>
            ~handoff.initialPending /\ ~send.reportOwed /\ send.result = "Rejected")
    /\ (handoff.initialFailure \in {"Capacity", "Factory"} =>
            send.place = 0 /\ ~send.workerOwed /\ ~send.reportOwed
            /\ (handoff.initialPending <=> send.phase = "Rejecting"))
    /\ (handoff.initialFailure \in {"Stranded", "PeerStranded"} =>
            (send.reportOwed <=> send.phase = "Reporting"))

StartupResult ==
    /\ (send.phase = "Rejecting" => send.result = "Open")
    /\ (handoff.initialFailure \in {"Stranded", "PeerStranded"} =>
            send.result = IF send.stopped THEN "Stopped" ELSE "WorkerLost")
    /\ (~handoff.initialPending /\ handoff.initialFailure = "Capacity" =>
            send.result = IF send.stopped THEN "Stopped" ELSE "Capacity")
    /\ (~handoff.initialPending /\ handoff.initialFailure = "Factory" => send.result = "Rejected")

\* No retry after partial, uncertain or confirmed acceptance, even if cleanup
\* failed. No later callback can alter the decision or its receipt.
SubmissionSafety ==
    [][/\ (send'.entries # send.entries =>
                ~send.stopped /\ (send.turn = 1 \/ send.receipt = "Temporary"))
       /\ (send.result # "Open" => send'.result = send.result /\ send'.receipt = send.receipt)]_vars

\* Stop cannot decide a pending admission, even after direct gate release.
InitialStopWaits ==
    [][(send.phase \in {"Publishing", "Rejecting"} /\ ~send.stopped /\ send'.stopped)
       => (send'.phase = send.phase /\ send'.result = "Open" /\ ~send'.reportOwed)]_vars

NoStrandedWitness ==
    ~(handoff.initialPending /\ handoff.initialFailure = "Stranded" /\ send.phase = "Done"
      /\ ~send.started /\ send.result = "WorkerLost" /\ send.workerOwed /\ ~send.reportOwed /\ send.place = 1)

\* An endpoint alone would also match retirement after publication.
NoPeerExitWitness ==
    [][~(handoff.initialPending /\ ~handoff'.initialPending /\ handoff.initialFailure = "PeerStranded"
         /\ send.phase = "Done" /\ send.result = "WorkerLost" /\ send.workerOwed /\ send.place = 1)]_vars

NoRejectionWitness ==
    ~(handoff.initialFailure = "Factory" /\ send.stopped /\ send.phase = "Notifying"
      /\ send.result = "Rejected" /\ ~send.reportOwed /\ send.place = 0)

NoPickedRetryWitness ==
    ~(send.turn = 2 /\ send.started /\ send.phase = "Notifying" /\ send.result = "Stopped"
      /\ send.receipt = "Temporary" /\ send.entries = {1} /\ ~send.ticket /\ send.place = 2)

NoInitialInlineWitness ==
    ~(handoff.initialPending /\ send.phase = "Done" /\ send.started
      /\ send.receipt = "Accepted" /\ send.result = "Result")

EventuallyDone == <>Finished

\* A retry runs inline and parks a successor before execute throws. The
\* successor guards B, reaches acceptance and lets the Mailers finish closing.
NoInlineRetryWitness ==
    ~(Finished /\ shutdown = "Closed" /\ handoff.calledClose = "B" /\ handoff.lateThrow
      /\ send.receipt = "Accepted" /\ send.result = "Result")

ReservedThroughExit ==
    /\ (Physical # "Idle" => send.place = send.turn /\ send.workerOwed /\ ~send.started)
    /\ (Physical \in {"Starter", "StarterLeaving"} =>
          IF send.turn = 1 THEN handoff.initialPending
          ELSE handoff.active /\ handoff.turn = send.turn)
    /\ (Physical = "Cached" => send.turn \notin send.entries)
    /\ (handoff.lostExit => Physical \in {"Started", "Cached", "Peer"}
          \/ (send.turn > 1 /\ send.stopped /\ Physical \in {"Skip", "WorkerLeaving"}))
    /\ (handoff.initialFailure = "LostWorker" => Physical \notin {"Peer", "PeerLeaving"})
    /\ (handoff.initialFailure = "LostPeer" => Physical \notin {"Started", "Cached", "Skip", "WorkerLeaving"})

\* Capacity alone would miss the starter taking a started wrapper and
\* returning it later. Check ownership on the step that transfers it.
ExitOwnerStable ==
    [][/\ LegalTransfer(send'.started, send.turn > 1)
       /\ (Physical # "Idle" /\ Physical' = "Idle" =>
             IF Physical = "Cached" THEN send'.started /\ send'.workerOwed /\ send'.place = send.turn
             ELSE ~send'.started /\ ~send'.workerOwed)]_vars

\* Rejection, worker loss and stop can each retire an admitted retry.
\* Establish the reporter's obligation before the physical owner can leave.
ReportRequired ==
    [][(send.turn > 1 /\ send.place # 0 /\ ~send.started
        /\ send.result = "Open" /\ send'.result # "Open") =>
        (send'.reportOwed /\ send'.workerOwed /\ send'.place = send.place)]_vars

\* Conservation alone permits erasing both acknowledgements on the first
\* arrival. Only the reporter can consume its own obligation.
ReportRelease ==
    [][(send.reportOwed /\ ~send'.reportOwed) =>
        (send'.phase = "Notifying" /\ send'.workerOwed = send.workerOwed)]_vars

ClaimStaysFinal ==
    [][(send.result # "Open") =>
        (send'.started = send.started /\ send'.decisions = send.decisions /\ send'.entries = send.entries)]_vars

\* Negative controls. Stealing the exit preserves the place count.
\* A stale claim breaks finality even before the next provider entry.
\* Forgetting a return is observable only when the reporter arrived first.
StealExitOwnership ==
    /\ InTransfer /\ Physical = "Cached" /\ ~handoff.lostExit
    /\ SetPhysical("Starter") /\ UNCHANGED <<send, shutdown>>
ReuseStoppedRetry ==
    /\ Physical = "Cached" /\ send.turn > 1 /\ send.stopped /\ send.phase = "Done"
    /\ send' = [send EXCEPT !.started = TRUE, !.phase = "Claimed"]
    /\ handoff' = ClearPhysical /\ UNCHANGED shutdown
LoseSecondReturn ==
    /\ Physical = "WorkerLeaving" /\ send.turn > 1 /\ send.stopped /\ ~send.reportOwed
    /\ ReturnWrapper /\ send' = [send EXCEPT !.workerOwed = FALSE]
    /\ UNCHANGED shutdown
DropPendingReport ==
    /\ Physical = "WorkerLeaving" /\ send.turn > 1 /\ send.stopped /\ send.reportOwed
    /\ ReturnWrapper /\ send' = [send EXCEPT !.workerOwed = FALSE, !.reportOwed = FALSE, !.place = 0]
    /\ UNCHANGED shutdown
\* The starter lost the physical exit but wins the logical decision.
\* Omitting the deferred acknowledgement lets the stale worker free the place.
OmitRetryReport ==
    /\ send.phase = "CallingExecutor" /\ Physical = "Cached" /\ handoff.lostExit
    /\ handoff.active /\ ~handoff.blocked /\ handoff.turn = send.turn
    /\ send' = Decide("ResumeFailed")
    /\ handoff' = [handoff EXCEPT !.active = FALSE, !.guards = {}, !.lostExit = FALSE]
    /\ UNCHANGED shutdown
TakeExitFault == Init /\ [][Next \/ StealExitOwnership]_vars
StaleRetryPhysical == Init /\ [][Next \/ ReuseStoppedRetry]_vars
LostReturn == Init /\ [][Next \/ LoseSecondReturn]_vars
DropReport == Init /\ [][Next \/ DropPendingReport]_vars
MissingReport == Init /\ [][Next \/ OmitRetryReport]_vars

\* Require the actual winning step. Seeing "Starter" alone could mean a
\* peer removed the task before the worker took it.
NoStarterWins == [][~(Physical = "Taken" /\ Physical' = "Starter" /\ send.phase = "Publishing")]_vars
NoWorkerAfterThrow ==
    [][~(handoff.lostExit /\ Physical = "Cached" /\ send.phase = "Publishing"
         /\ send'.started /\ send'.phase = "Picked")]_vars
NoInitialBarrier ==
    ~(handoff.initialFailure = "LostWorker" /\ send.result = "Rejected" /\ send.phase = "Done"
      /\ Physical = "Cached" /\ send.entries = {} /\ send.place = 1 /\ send.workerOwed
      /\ send.owners = {} /\ shutdown = "Draining")
NoPeerCaller ==
    ~(handoff.initialFailure = "LostPeer" /\ send.phase = "Done" /\ Physical = "Peer"
      /\ send.workerOwed /\ send.result = "Rejected")
NoStopBeforeRead ==
    [][~(send.turn = 2 /\ send.stopped /\ handoff.active /\ handoff.lostExit
         /\ Physical = "Started" /\ Physical' = "Skip" /\ send.result = "Stopped"
         /\ send.receipt = "Temporary" /\ send.place = 2 /\ send.entries = {1})]_vars

RetryBarrier(turn, result) ==
    /\ send.turn = turn /\ send.phase = "Done" /\ send.result = result
    /\ Physical = "Cached" /\ send.receipt = "Temporary" /\ send.entries = 1..(turn-1)
    /\ ~send.ticket /\ send.workerOwed /\ ~send.reportOwed /\ send.place = turn
NoRetryBarrier == ~RetryBarrier(2, "ResumeFailed")
NoStoppedRetryBarrier == ~(RetryBarrier(2, "Stopped") /\ shutdown = "Draining")
NoThirdBarrier == ~(RetryBarrier(3, "ResumeFailed") /\ shutdown = "Draining")

\* Check both choices of the permit and cleanup inputs. The resulting ticket
\* alone cannot tell us whether this email was entitled to use it.
RetryDecision ==
    [][\A released, available \in BOOLEAN :
        ReleaseWith(released, available) =>
            /\ (send'.phase = "Parked" <=>
                released /\ available /\ ~send.stopped
                /\ send.receipt = "Temporary" /\ send.turn < LastTurn)
            /\ send'.turn = (IF send'.phase = "Parked" THEN send.turn + 1 ELSE send.turn)
            /\ send'.receipt = send.receipt]_vars

\* Until the next provider entry the earlier refusal still belongs to this
\* send. Its receipt is the same whichever side wins the race to report.
ResumeWinner ==
    (send.turn > 1 /\ send.turn \notin send.entries /\ send.result # "Open") =>
        send.result = (IF send.stopped THEN "Stopped" ELSE "ResumeFailed")

\* Negative control. A due retry loses the stop decision but still returns
\* the right receipt and the right number of permits.
LoseDueStop ==
    /\ send.phase = "Due"
    /\ send' = [Decide("ResumeFailed") EXCEPT !.stopped = TRUE, !.entriesAtStop = send.entries]
    /\ UNCHANGED <<handoff, shutdown>>
LostStop == Init /\ [][Next \/ LoseDueStop]_vars
=============================================================================
