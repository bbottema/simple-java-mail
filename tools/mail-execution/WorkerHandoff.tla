-------------------------- MODULE WorkerHandoff --------------------------
\* MailSendExecutor.Admitted has one exit. A JDK worker can take a wrapper
\* before entering run(), and read Turn.operation before winning runTurn.
\* The send supplies the current turn test and accounts for the place.
VARIABLE handoff
Physical == handoff.physical
SetPhysical(stage) == handoff' = [handoff EXCEPT !.physical = stage]

\* No separate wrapper is needed once the worker has claimed the operation
\* or leftExecutor has run. The original submitter may still owe a reply.
ClearPhysical == [handoff EXCEPT !.physical = "Idle", !.lostExit = FALSE]
CanClaim == Physical \in {"Idle", "Cached"}

WorkerTakes == Physical = "Idle" /\ SetPhysical("Taken")
PeerRemoves == Physical = "Idle" /\ SetPhysical("Removed")
WorkerStarts == Physical = "Taken" /\ SetPhysical("Started")
ReadOperation(live) == Physical = "Started" /\ SetPhysical(IF live THEN "Cached" ELSE "Skip")
DiscardCached == Physical = "Cached" /\ SetPhysical("Skip")

\* An unsuccessful removal by the starter does not imply the worker
\* started. Any pending wrapper can still lose its exit to STARTUP_FAILED.
ClaimStartupExit(direct) ==
    /\ Physical \in {"Taken", "Removed"} \/ (direct /\ Physical = "Idle")
    /\ SetPhysical("Starter")
MissStartupExit ==
    /\ Physical \in {"Started", "Cached", "Peer"} /\ ~handoff.lostExit
    /\ handoff' = [handoff EXCEPT !.lostExit = TRUE]
ClaimPeerExit == Physical = "Removed" /\ SetPhysical("Peer")
ClaimWorkerExit == Physical = "Skip" /\ SetPhysical("WorkerLeaving")

\* A stranded peer or a failed retry starter invokes the operation's
\* failure callback before leftExecutor. The initial caller reports itself.
AfterCallback == [handoff EXCEPT !.physical = IF Physical = "Peer" THEN "PeerLeaving" ELSE "StarterLeaving",
                                 !.lostExit = FALSE]
Leaving == Physical \in {"WorkerLeaving", "PeerLeaving", "StarterLeaving"}
ReturnWrapper == Leaving /\ handoff' = ClearPhysical

\* Check the actual owner change independently of capacity. In particular
\* a started wrapper cannot revert to a pending task or switch to a starter.
LegalTransfer(claimed, retry) ==
    \/ Physical' = Physical
    \/ CASE Physical = "Idle" -> Physical' \in {"Removed", "Taken"} \/ (retry /\ Physical' = "Starter")
         [] Physical = "Taken" -> Physical' \in {"Started", "Starter"}
         [] Physical = "Removed" -> Physical' \in {"Peer", "Starter"}
         [] Physical = "Started" -> Physical' \in {"Cached", "Skip"}
         [] Physical = "Cached" -> Physical' = IF claimed THEN "Idle" ELSE "Skip"
         [] Physical = "Skip" -> Physical' = "WorkerLeaving"
         [] Physical = "Peer" -> Physical' = "PeerLeaving"
         [] Physical = "Starter" -> Physical' = IF retry THEN "StarterLeaving" ELSE "Idle"
         [] OTHER -> Leaving /\ Physical' = "Idle"
=============================================================================
