----------------------------- MODULE CoreDemand -----------------------------
EXTENDS Naturals
CONSTANT Fault
\* One worker tick and one competing foreground allocation. "pending" occupies
\* the only gap just as an allocated resource would. Each callback can block
\* while a borrower claims capacity or shutdown requests retirement.
VARIABLES core, owner, worker, closing, released, permission
vars == <<core, owner, worker, closing, released, permission>>

Init ==
    /\ core \in 0..1 /\ owner \in {"empty", "full", "pending"}
    /\ worker = "idle" /\ closing = FALSE /\ released = FALSE
    /\ permission = "none"

Demand == core = 1 /\ owner = "empty"
Check ==
    /\ worker = "idle" /\ ~closing
    /\ worker' = IF (Demand /\ Fault # "noCheck") \/ Fault = "poll" THEN "first" ELSE "done"
    /\ UNCHANGED <<core, owner, closing, released, permission>>

Claim ==
    /\ ~closing /\ owner = "empty" /\ owner' = "pending"
    /\ UNCHANGED <<core, worker, closing, released, permission>>
Publish ==
    /\ owner = "pending" /\ owner' = "full"
    /\ UNCHANGED <<core, worker, closing, released, permission>>

Answer(allowed) ==
    /\ worker \in {"first", "last"}
    /\ worker' = IF worker = "first" THEN "returned" ELSE "commit"
    /\ permission' = IF allowed THEN "allow" ELSE "refuse"
    /\ UNCHANGED <<core, owner, closing, released>>

Reserve ==
    /\ worker = "returned"
    /\ LET eligible == permission = "allow" /\ ~closing /\ Demand
           take == (eligible /\ Fault # "skipReserve")
                   \/ (Fault = "firstRefusal" /\ permission = "refuse" /\ Demand /\ ~closing)
                   \/ (Fault = "stale" /\ permission = "allow" /\ ~closing)
       IN /\ worker' = IF take THEN "reserved" ELSE "done"
          /\ owner' = IF take THEN "worker" ELSE
              IF permission = "refuse" /\ owner = "pending"
              THEN CASE Fault = "eraseClaim" -> "empty"
                     [] Fault = "completeClaim" -> "full"
                     [] OTHER -> owner
              ELSE owner
    /\ UNCHANGED <<core, closing, released, permission>>

Recheck ==
    /\ worker = "reserved"
    /\ LET stop == (closing /\ Fault # "closedEntry") \/ Fault = "noRecheck"
       IN /\ worker' = IF stop THEN "done" ELSE "last"
          /\ owner' = IF stop THEN "empty" ELSE owner
    /\ UNCHANGED <<core, closing, released, permission>>

Commit ==
    /\ worker = "commit"
    /\ LET open == (permission = "allow" \/ Fault = "ignore") /\ (~closing \/ Fault = "shutdown")
           publish == (open /\ Fault # "skip") \/ (Fault = "publishAnyway" /\ ~closing)
       IN owner' = IF publish THEN "full" ELSE IF Fault = "leak" THEN "worker" ELSE "empty"
    /\ worker' = "done"
    /\ UNCHANGED <<core, closing, released, permission>>

Close ==
    /\ ~closing /\ closing' = TRUE
    /\ worker' = IF worker = "idle" THEN "done" ELSE worker
    /\ UNCHANGED <<core, owner, released, permission>>
Drain ==
    /\ closing /\ ~released /\ owner # "pending"
    /\ (worker = "done" \/ Fault = "drain")
    /\ released' = TRUE
    /\ UNCHANGED <<core, owner, worker, closing, permission>>

Next == Check \/ Claim \/ Publish \/ (\E allow \in BOOLEAN : Answer(allow)) \/ Reserve
        \/ Recheck \/ Commit \/ Close \/ Drain \/ (released /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Next)

\* Observe entry into application code, including a tick that skipped the call.
OnlyNeeded == [][(worker # "first" /\ worker' = "first") =>
    (worker = "idle" /\ core = 1 /\ owner = "empty" /\ ~closing)]_vars
AskWhenNeeded == [][(worker = "idle" /\ worker' # worker /\ ~closing' /\ core = 1 /\ owner = "empty")
    => worker' = "first"]_vars
AskBeforeCommit == [][(worker = "reserved" /\ worker' # worker /\ ~closing')
    => (worker' = "last" /\ owner' = "worker")]_vars
\* Check changes of ownership against the previous state. A foreground
\* publication ("pending" to "full") does not use either worker permission.
PreserveClaim == [][(owner = "pending" => owner' \in {"pending","full"}) /\ (owner = "full" => owner' = "full")]_vars
ForegroundPublication == [][(owner = "pending" /\ owner' = "full") => Publish]_vars
FinalEntry == [][(worker # "last" /\ worker' = "last") => (worker = "reserved" /\ owner = "worker" /\ ~closing)]_vars
NoClaimReturn == [][~(permission = "refuse" /\ worker = "done" /\ Publish)]_vars
TakesPlace == owner # "worker" /\ owner' = "worker"
WorkerPublishes == owner # "pending" /\ owner # "full" /\ owner' = "full"
RoomRemains == [][TakesPlace => (core = 1 /\ owner = "empty" /\ ~closing)]_vars
FirstPermission == [][TakesPlace => (worker = "returned" /\ permission = "allow")]_vars
FinalPermission == [][WorkerPublishes =>
    (owner = "worker" /\ worker = "commit" /\ ~closing /\ permission = "allow")]_vars
ReserveWhenNeeded == [][(worker = "returned" /\ worker' # worker /\ core = 1 /\ owner = "empty"
    /\ ~closing /\ permission = "allow") => owner' = "worker"]_vars
PublishWhenAllowed == [][(worker = "commit" /\ worker' # worker /\ owner = "worker"
    /\ ~closing /\ permission = "allow") => owner' = "full"]_vars
ReservationReturned == worker = "done" => owner # "worker"
CallbackReturned == released => worker = "done"
Retires == <>released
NoCompetingClaim == ~(worker = "first" /\ owner = "pending")
NoClosingCheck == ~(worker = "last" /\ closing)
NoRetiringCheck == ~(worker = "first" /\ closing)
NoReplenishment == [][~(worker = "commit" /\ owner' = "full")]_vars
CoreStart == Init /\ core = 1 /\ owner = "empty"
CapacityState == IF owner = "worker" THEN "reserved" ELSE IF owner = "empty" THEN "available" ELSE "other"
ReleaseState == IF released THEN "reusable" ELSE "retained"
=============================================================================
