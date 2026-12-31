------------------------- MODULE WorkerReplacement -------------------------
\* Follow one accepted turn from admission to its worker or to withdrawal.
\* A single occupied worker can hide one buffered turn. The timer, transport
\* and reporting obligations of individual sends are checked in SendRetry.
EXTENDS Naturals, Sequences
CONSTANT QueueSize, Variant
ASSUME QueueSize \in {0, 1} /\ Variant \in {"correct", "stranded", "late"}
VARIABLES phase, receipt, entries, held, draining, replacement, queued
vars == <<phase, receipt, entries, held, draining, replacement, queued>>

Init ==
    /\ phase = "idle" /\ receipt = "none" /\ entries = 0
    /\ held = FALSE /\ draining = FALSE /\ replacement = "none" /\ queued = FALSE

\* An unrelated caller already occupies a worker or its startup slot.
Occupy ==
    /\ QueueSize = 1 /\ phase = "idle" /\ phase' = "occupied"
    /\ UNCHANGED <<receipt, entries, held, draining, replacement, queued>>

\* The earlier 451 belongs to the message. The retry competes for admission
\* only after its original worker has left and the incumbent took its place.
Enqueue(previous) ==
    /\ phase = "occupied" /\ phase' = "waiting" /\ held' = TRUE /\ queued' = TRUE
    /\ receipt' = previous /\ entries' = IF previous = "451" THEN 1 ELSE 0
    /\ UNCHANGED <<draining, replacement>>
Queue == Enqueue("none")
Retry == Enqueue("451")

Drain ==
    /\ phase = "waiting" /\ ~draining /\ draining' = TRUE
    /\ UNCHANGED <<phase, receipt, entries, held, replacement, queued>>

LoseWorker(reason) ==
    /\ phase = "waiting" /\ phase' = "replacing"
    /\ replacement' = reason
    /\ UNCHANGED <<receipt, entries, held, draining, queued>>
Crash == LoseWorker("exit")
FailStartup == receipt = "none" /\ LoseWorker("startup")

\* The JDK tries to replace an abruptly terminated worker. If it cannot,
\* the Mailer can still start a worker before retiring queued turns.
Run ==
    /\ phase' = "running" /\ held' = TRUE /\ entries' = entries + 1 /\ queued' = FALSE
    /\ receipt' = "none"
    /\ UNCHANGED <<draining, replacement>>
Start == phase = "replacing" /\ Run
Rescue == phase = "replacing" /\ replacement = "exit" /\ Run

Retire ==
    /\ phase' = "withdrawn" /\ held' = FALSE /\ queued' = FALSE
    /\ UNCHANGED <<receipt, entries, draining, replacement>>
Decline ==
    /\ phase = "replacing"
    /\ IF Variant = "stranded" /\ replacement = "exit" /\ receipt = "none"
       THEN /\ phase' = "orphan" /\ UNCHANGED <<receipt, entries, held, draining, replacement, queued>>
       ELSE Retire
Throw == phase = "replacing" /\ Retire

\* Direct handoff has no waiting slot. A rejection can race task entry.
Direct == QueueSize = 0 /\ phase = "idle"
FailDirect == Direct /\ Retire
DeclineDirect == Direct /\ Retire
\* Another caller has reserved the last place. A delayed task can run,
\* but it cannot submit or release that caller's reservation.
ReserveAgain ==
    /\ phase = "withdrawn" /\ QueueSize = 0 /\ ~held /\ ~draining
    /\ phase' = "reserved" /\ held' = TRUE
    /\ UNCHANGED <<receipt, entries, draining, replacement, queued>>
ReplayLate ==
    /\ phase = "reserved" /\ phase' = "discarded"
    /\ UNCHANGED <<receipt, entries, held, draining, replacement, queued>>
ReturnReservation ==
    /\ phase = "discarded" /\ phase' = "returned" /\ held' = FALSE
    /\ UNCHANGED <<receipt, entries, draining, replacement, queued>>
Restart == phase = "idle" /\ Run
Pickup ==
    /\ Direct /\ phase' = "picked" /\ held' = TRUE /\ entries' = entries + 1
    /\ UNCHANGED <<receipt, draining, replacement, queued>>
LateThrow ==
    /\ phase = "picked" /\ phase' = "running"
    /\ held' = (Variant # "late")
    /\ UNCHANGED <<receipt, entries, draining, replacement, queued>>

Finish ==
    /\ phase \in {"running", "withdrawn", "returned"}
    /\ phase' = "done" /\ held' = FALSE
    /\ receipt' = IF phase = "running" THEN "accepted" ELSE receipt
    /\ UNCHANGED <<entries, draining, replacement, queued>>

Next ==
    \/ Occupy \/ Queue \/ Retry \/ Drain \/ Crash \/ FailStartup
    \/ Decline \/ Throw \/ Start \/ Rescue \/ Pickup \/ LateThrow
    \/ FailDirect \/ DeclineDirect \/ ReserveAgain \/ ReplayLate \/ ReturnReservation \/ Restart \/ Finish
    \/ phase \in {"done", "orphan"} /\ UNCHANGED vars

Replacement == Init /\ [][Next]_vars
\* The worker or thread factory eventually returns and the report can run.
\* This small schedule is acyclic until the terminal state.
FairReplacement == Replacement /\ WF_vars(Next)
EventuallySettled == <>(phase = "done")

NoStrandedTurn == queued <=> phase \in {"waiting", "replacing"}
SoleOwner == held <=> phase \in {"waiting", "replacing", "picked", "running", "orphan", "reserved", "discarded"}
PreserveSubmission == /\ entries <= 2
                      /\ (phase = "done" /\ receipt = "451" => entries = 1)
                      /\ (phase = "done" /\ receipt = "none" => entries = 0)

\* A balanced place count alone says nothing about whether SMTP ran.
\* Only a real pickup can add an upload. Withdrawal preserves the previous result.
ReplacementAvailable == phase = "replacing" => ENABLED (Next /\ phase' = "running")
WorkerEffects == [][
    /\ (phase = "waiting" => UNCHANGED <<entries, receipt>>)
    /\ (phase' \in {"picked", "running"} /\ phase \in {"idle", "replacing"} => entries' = entries + 1)
    /\ (Decline \/ Throw \/ FailDirect \/ DeclineDirect => phase' = "withdrawn" /\ UNCHANGED <<entries, receipt>>)
    /\ (LateThrow \/ ReplayLate => UNCHANGED <<entries, receipt>>)
    /\ (Finish => receipt' = (IF phase = "running" THEN "accepted" ELSE receipt))
]_vars

\* Observe the actual queue, caller's capacity probe, terminal receipt and
\* count of completed SMTP DATA uploads (including the original refusal).
Queued == IF queued /\ held THEN "1/busy" ELSE "unexpected"
Draining == IF draining /\ phase # "done" THEN "waiting" ELSE "closed"
Pending == IF ~queued THEN "retired" ELSE "stranded"
Running == IF held THEN "busy" ELSE "free"
Late == (IF entries = 0 THEN "0/" ELSE "unexpected/") \o Running
Result ==
    (IF receipt = "none" THEN "unavailable" ELSE receipt)
    \o (CASE entries = 0 -> "/0" [] entries = 1 -> "/1" [] OTHER -> "/2")
=============================================================================
