----------------------------- MODULE PoolRetirement -----------------------------
EXTENDS Naturals
CONSTANT Defect
ASSUME Defect \in {"none", "firstOnly", "ignoreCheck", "launch", "cancel", "forget", "callback", "skipDisposal"}

\* A registration can retire while its first pool is starting. One worker
\* may already be running when the second start fails. After publication
\* the allocator may be in application code before it reserves a place.
VARIABLES startup, allocator, cleanup, registration, lease, view
v == <<startup, allocator, cleanup, registration, lease, view>>

Init ==
    /\ startup = "creating" /\ allocator = "absent" /\ cleanup = "absent"
    /\ registration = "live" /\ lease = "none" /\ view = "absent"

StartOne ==
    /\ startup = "creating" /\ startup' = "one" /\ allocator' = "parked"
    /\ UNCHANGED <<cleanup, registration, lease, view>>
Reject ==
    /\ startup \in {"creating","one"} /\ startup' = "failed"
    /\ allocator' = IF Defect = "firstOnly" THEN allocator ELSE "stopped"
    /\ UNCHANGED <<cleanup, registration, lease, view>>
Publish ==
    /\ startup = "one" /\ startup' = "ready"
    /\ allocator' = "idle" /\ cleanup' = "available"
    /\ UNCHANGED <<registration, lease, view>>

Permission ==
    /\ registration = "live" /\ allocator = "idle" /\ allocator' = "checking"
    /\ UNCHANGED <<startup, cleanup, registration, lease, view>>
Stop ==
    /\ allocator \in {"idle","checking"} /\ cleanup # "available"
    /\ allocator' = "stopped"
    /\ UNCHANGED <<startup, cleanup, registration, lease, view>>
Claim ==
    /\ registration = "live" /\ startup = "ready" /\ lease = "none" /\ lease' = "held"
    /\ UNCHANGED <<startup, allocator, cleanup, registration, view>>
Invalidate ==
    /\ lease = "held" /\ lease' = IF Defect = "skipDisposal" /\ registration = "retiring" THEN "none" ELSE "queued"
    /\ UNCHANGED <<startup, allocator, cleanup, registration, view>>
Dispose ==
    /\ lease = "queued" /\ lease' = "callback"
    /\ UNCHANGED <<startup, allocator, cleanup, registration, view>>
Acknowledge ==
    /\ lease = "callback" /\ lease' = "released"
    /\ UNCHANGED <<startup, allocator, cleanup, registration, view>>
FailDisposal ==
    /\ lease = "callback" /\ lease' = "failed"
    /\ cleanup' = IF Defect = "callback" THEN "lost" ELSE cleanup
    /\ UNCHANGED <<startup, allocator, registration, view>>

Retire ==
    /\ registration = "live" /\ registration' = "retiring" /\ view' = "waiting"
    /\ UNCHANGED <<startup, allocator, cleanup, lease>>
CancelView ==
    /\ view = "waiting" /\ view' = "cancelled"
    /\ cleanup' = IF Defect = "cancel" /\ cleanup = "draining" THEN "lost" ELSE cleanup
    /\ UNCHANGED <<startup, allocator, registration, lease>>
Handoff ==
    /\ registration = "retiring" /\ cleanup = "available"
    /\ cleanup' = IF Defect = "launch" THEN "lost" ELSE "draining"
    /\ UNCHANGED <<startup, allocator, registration, lease, view>>
CompletePool ==
    /\ cleanup = "draining" /\ lease \in {"none","released","failed"}
    /\ allocator = "stopped" \/ (Defect = "ignoreCheck" /\ allocator = "checking")
    /\ cleanup' = "finished"
    /\ UNCHANGED <<startup, allocator, registration, lease, view>>
Forget ==
    /\ registration = "retiring"
    /\ startup = "failed" \/ cleanup = "finished" \/ Defect = "forget"
    /\ registration' = "gone" /\ view' = IF view = "waiting" THEN "done" ELSE view
    /\ UNCHANGED <<startup, allocator, cleanup, lease>>

Step == StartOne \/ Reject \/ Publish \/ Permission \/ Stop \/ Claim \/ Invalidate
        \/ Dispose \/ Acknowledge \/ FailDisposal \/ Retire \/ CancelView \/ Handoff \/ CompletePool \/ Forget
Run == Init /\ [][Step]_v /\ WF_v(Step)
WorkerPair == startup = "failed" => allocator # "parked"
OwnsWork == cleanup = "finished" => allocator = "stopped" /\ lease \in {"none","released","failed"}
TracksRegistration == registration = "gone" => startup = "failed" \/ cleanup = "finished"
RetirementFinishes == <>(registration = "gone" /\ allocator = "stopped")
StartupGate == allocator = "checking" => startup = "ready"
ViewResult == (registration = "gone" => view \in {"done","cancelled"}) /\ (view = "done" => registration = "gone")
NoLateRegistration == [][~(view = "cancelled" /\ startup = "one" /\ startup' = "ready")]_v
NoDisposedLease == [][~(view = "cancelled" /\ lease = "callback" /\ lease' = "released")]_v
NoFailedDisposal == ~(lease = "failed" /\ registration = "gone" /\ view = "done")
CancelledStable == [][view = "cancelled" => view' = "cancelled"]_v
DisposalAck == [][lease' \in {"released","failed"} /\ lease # lease' => lease = "callback"]_v
\* Keep the disposal obligation even after registration removal has
\* started. Distinguish issuing a shutdown view from cancelling it.
RetiringOwner == [][
    /\ (registration = "live" /\ registration' = "retiring" => view' = "waiting")
    /\ (lease = "none" /\ lease' = "held" => startup = "ready" /\ registration = "live")
    /\ (lease = "held" /\ lease' # "held" => lease' = "queued")
    /\ (lease = "queued" /\ lease' # "queued" => lease' = "callback")
    /\ (lease = "callback" /\ lease' # "callback" => lease' \in {"released","failed"})]_v
=============================================================================
