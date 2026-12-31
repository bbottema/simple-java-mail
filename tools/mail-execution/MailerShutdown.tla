---------------------------- MODULE MailerShutdown ----------------------------
EXTENDS Naturals
CONSTANT Fault
ASSUME Fault \in {"none", "monitor", "wait", "duplicate", "self", "pin", "early", "lost", "recopy", "gate", "rushed", "overwrite"}

\* A Properties.forEach callback owns the monitor needed by clone. It can
\* initiate closeAsync or join an external initiator. One preparation can
\* choose live metadata even while the initiator is trying to freeze it.
VARIABLES phase, owner, held, reader, snapshot, admitted, sealed, hook, requested, workers, first
vars == <<phase, owner, held, reader, snapshot, admitted, sealed, hook, requested, workers, first>>

Init ==
    /\ phase = "open" /\ owner = "none" /\ held = TRUE
    /\ reader = "new" /\ snapshot = "live" /\ admitted = TRUE
    /\ sealed = FALSE /\ hook = "none" /\ requested = "none" /\ workers = 0 /\ first = "absent"

Read ==
    /\ reader = "new"
    /\ reader' = IF snapshot = "live" THEN "pinned" ELSE snapshot
    /\ UNCHANGED <<phase, owner, held, snapshot, admitted, sealed, hook, requested, workers, first>>

\* Metadata is private from this point. Finishing the MIME work needs no pin.
Copy ==
    /\ reader \in {"pinned", "refused"} /\ ~held
    /\ reader' = IF phase = "retired" THEN "replacement" ELSE "original"
    /\ UNCHANGED <<phase, owner, held, snapshot, admitted, sealed, hook, requested, workers, first>>

Claim(who) ==
    /\ phase = "open" /\ owner' = who /\ phase' = "freezing"
    /\ sealed' = (Fault # "gate") /\ first' = "pending"
    /\ UNCHANGED <<held, reader, snapshot, admitted, hook, requested, workers>>

\* A follower releases Properties as soon as it has a detached view.
\* The initiating callback keeps the monitor until its launch returns.
ReturnCallback ==
    /\ held
    /\ IF owner = "external" THEN Fault # "wait" \/ phase # "freezing"
       ELSE (phase = "running" /\ first = "pending") \/ first = "rejected"
    /\ held' = FALSE
    /\ UNCHANGED <<phase, owner, reader, snapshot, admitted, sealed, hook, requested, workers, first>>

Freeze ==
    /\ phase = "freezing" /\ hook # "waiting" /\ (owner = "callback" \/ ~held)
    /\ ~(Fault = "monitor" /\ reader \in {"pinned", "refused"})
    /\ snapshot' \in {"original", "failure"}
    /\ phase' = "starting"
    /\ UNCHANGED <<owner, held, reader, admitted, sealed, hook, requested, workers, first>>

\* A nested call can come from clone or the cleanup thread constructor.
\* A blocking wait on an unrelated Mailer with no dependencies succeeds.
Reenter(kind) ==
    /\ phase \in {"freezing", "starting"} /\ hook = "none"
    /\ requested' = kind
    /\ hook' = CASE kind = "join" -> "view"
                 [] kind = "independent" -> "closed"
                 [] OTHER -> IF Fault = "self" THEN "waiting" ELSE "refused"
    /\ workers' = IF kind = "join" /\ Fault = "duplicate" THEN workers + 1 ELSE workers
    /\ UNCHANGED <<phase, owner, held, reader, snapshot, admitted, sealed, first>>

\* The reader's own blocking close would wait for its pin to be released.
ReaderClose ==
    /\ reader = "pinned"
    /\ reader' = IF Fault = "pin" THEN "waiting" ELSE "refused"
    /\ UNCHANGED <<phase, owner, held, snapshot, admitted, sealed, hook, requested, workers, first>>

Reject ==
    /\ phase = "starting" /\ first = "pending" /\ hook # "waiting"
    /\ phase' = "retryable"
    /\ first' = IF Fault = "lost" /\ hook = "view" THEN "pending" ELSE "reporting"
    /\ UNCHANGED <<owner, held, reader, snapshot, admitted, sealed, hook, requested, workers>>

\* Releasing the launch claim precedes exceptional completion. Another
\* thread may have claimed the retry before old followers see the failure.
ReportFailure ==
    /\ first = "reporting" /\ first' = "rejected"
    /\ UNCHANGED <<phase, owner, held, reader, snapshot, admitted, sealed, hook, requested, workers>>

\* A later call retries startup after the application has changed mail.from.
Retry ==
    /\ phase = "retryable" /\ phase' = "starting"
    /\ snapshot' = IF Fault = "recopy" THEN "changed" ELSE snapshot
    /\ UNCHANGED <<owner, held, reader, admitted, sealed, hook, requested, workers, first>>

Launch ==
    /\ phase = "starting" /\ hook # "waiting"
    /\ phase' = "running" /\ workers' = workers + 1
    /\ UNCHANGED <<owner, held, reader, snapshot, admitted, sealed, hook, requested, first>>

Drain ==
    /\ admitted /\ admitted' = FALSE
    /\ UNCHANGED <<phase, owner, held, reader, snapshot, sealed, hook, requested, workers, first>>

\* Successful cleanup releases the Session for immediate reuse. A worker
\* failure is final and never gives another caller permission to launch.
Finish ==
    /\ phase = "running" /\ (~admitted \/ Fault = "rushed") /\ ~held
    /\ (Fault = "early" \/ reader \notin {"pinned", "waiting", "refused"})
    /\ phase' \in {"retired", "failed"}
    /\ first' = IF first = "pending" \/ (Fault = "overwrite" /\ first = "reporting") THEN phase' ELSE first
    /\ UNCHANGED <<owner, held, reader, snapshot, admitted, sealed, hook, requested, workers>>

Advance == Read \/ Copy \/ (\E who \in {"external", "callback"} : Claim(who))
           \/ ReturnCallback \/ Freeze \/ (\E kind \in {"join", "self", "independent"} : Reenter(kind))
           \/ ReaderClose \/ Reject \/ ReportFailure \/ Retry \/ Launch \/ Drain \/ Finish
\* Finite steps. Assume enabled callbacks return, admitted work finishes
\* and the application retries a rejected launch once. Allow blocked stutter.
Run == Init /\ [][Advance \/ UNCHANGED vars]_vars /\ WF_vars(Advance)

AdmissionSealed == hook # "none" => sealed
OneCleanup == workers <= 1
LaunchSettled == phase = "retryable" => first \in {"reporting", "rejected"}
MetadataKept == reader \notin {"changed", "replacement"}
ShutdownFinishes == <>(phase \in {"retired", "failed"} /\ first \in {"retired", "failed", "rejected"}
                       /\ reader \in {"original", "failure"})
NoPinnedWitness == ~(owner = "callback" /\ phase = "running" /\ reader = "pinned" /\ ~held /\ ~admitted)
NoJoiningWitness == ~(owner = "external" /\ ~held /\ phase = "freezing" /\ hook = "view")
NoIndependentWitness == ~(hook = "closed" /\ phase = "retired" /\ first = "rejected" /\ snapshot = "failure")
\* A failed launch and the cleanup started by its successor can finish
\* in either order. The first caller still observes the first attempt.
BeforeRetirement ==
    /\ (phase \in {"retired","failed"} =>
        ~admitted /\ ~held /\ reader \in {"new","original","failure"})
    /\ (phase \in {"running","retired","failed"} <=> workers = 1)
    /\ (first \in {"retired","failed"} => first = phase)
ViewIdentity == [][
    /\ (first \in {"reporting","rejected"} => first' \in {"reporting","rejected"})
    /\ (first = "pending" /\ phase' \in {"retired","failed"} => first' = phase')
    /\ (snapshot \in {"original","failure"} /\ reader = "new" /\ reader' # "new" => reader' = snapshot)
    /\ (reader = "pinned" /\ held => reader' \in {"pinned","refused"})]_vars
ReentryAnswer == hook = CASE requested = "join" -> "view"
                          [] requested = "self" -> "refused"
                          [] requested = "independent" -> "closed"
                          [] OTHER -> "none"
NoLaunchJoin == [][~(phase = "starting" /\ first = "reporting" /\ requested = "none"
                     /\ requested' = "join" /\ hook' = "view")]_vars
=============================================================================
