--------------------------- MODULE PooledDiagnostic ---------------------------
EXTENDS ExecutionDependencies

\* One active caller and, optionally, a competing health check. Reuse
\* admission and active ownership from the dependency model. Both
\* callers are synchronous, so neither needs a free executor worker.
CONSTANTS Mode, Rule
ASSUME /\ Arrangement = "self" /\ CloseMode = "wait" /\ Fault = "none" /\ ~OtherWork
       /\ Mode \in {"own", "busy", "spare", "dedicated", "independent", "overlap", "reserved", "allocator"}
       /\ Rule \in {"guard", "skip", "onlyFull", "all", "sticky", "global", "boolean", "leaseOnly", "loseLease", "drain"}

VARIABLES leases, marked, health, nested, later, switched, setup
extra == <<leases, marked, health, nested, later, switched, setup>>
state == <<vars, extra>>
job == "observed"
Pooled == Mode # "dedicated"
OtherThread == Mode = "independent"
Physical == Mode \in {"reserved", "allocator"}
Competing == Mode = "busy" \/ Physical
Capacity == IF Mode \in {"spare", "overlap", "allocator"} THEN 2 ELSE 1
Pending == setup \in {"reserved", "callback"}
Room == Cardinality(leases) + (IF Pending THEN 1 ELSE 0) < Capacity
HoldingAllocator == setup = "callback"
Waiting == health \in {"pool", "allocator"}
Initial ==
    /\ Init /\ setup = "none" /\ leases = {} /\ marked = FALSE /\ switched = FALSE
    /\ health = "absent" /\ nested = "new" /\ later = "new"

\* A dedicated connection occupies no place in the pool. During a switch
\* the replacement can be acquired before the previous lease is returned.
Open ==
    /\ ~Physical /\ Admit(job)
    /\ leases' = IF Pooled THEN {"first"} ELSE {}
    /\ marked' = Pooled
    /\ UNCHANGED <<health, nested, later, switched, setup>>

\* A physical claim reserves room before entering the allocator. A token supplier
\* or provider can now call the Mailer with no lease yet visible to the caller.
Reserve ==
    /\ Physical /\ Admit(job) /\ setup' = "reserved"
    /\ UNCHANGED <<leases, marked, health, nested, later, switched>>
BeginSetup ==
    /\ setup = "reserved" /\ setup' = "callback"
    /\ UNCHANGED <<vars, leases, marked, health, nested, later, switched>>
EndSetup ==
    /\ HoldingAllocator /\ nested \in {"refused", "allowed"}
    /\ setup' \in {"handed", "failed"}
    /\ leases' = IF setup' = "handed" THEN {"first"} ELSE {}
    /\ marked' = (setup' = "handed")
    /\ UNCHANGED <<vars, health, nested, later, switched>>

Replace ==
    /\ Mode = "overlap" /\ leases = {"first"} /\ nested = "new" /\ ~switched
    /\ leases' = {"first", "replacement"} /\ switched' = TRUE
    /\ UNCHANGED <<vars, marked, health, nested, later, setup>>
Retire ==
    /\ Cardinality(leases) = 2
    /\ leases' \in {{"replacement"}, {"first"}} /\ marked' = (Rule # "boolean")
    /\ UNCHANGED <<vars, health, nested, later, switched, setup>>

\* The health check holds the diagnostic monitor until its claim succeeds.
\* No timeout, forced cancellation or third caller is needed for progress.
Compete ==
    /\ Competing /\ phase[job] # "new" /\ setup # "reserved" /\ health = "absent"
    /\ nested \in {"new", "refused", "allowed"}
    /\ health' = IF Room THEN "allocator" ELSE "pool"
    /\ UNCHANGED <<vars, leases, marked, nested, later, switched, setup>>
HealthDone ==
    /\ Waiting /\ Room /\ ~HoldingAllocator
    /\ health' = "finished" /\ UNCHANGED <<vars, leases, marked, nested, later, switched, setup>>

Refuse(independent) ==
    CASE Rule = "all" -> TRUE
      [] Rule = "skip" -> FALSE
      [] Rule = "global" -> marked
      [] Rule = "onlyFull" -> marked /\ ~Room /\ ~independent
      [] Rule = "leaseOnly" -> marked /\ ~independent
      [] OTHER -> (marked \/ HoldingAllocator) /\ ~independent

\* Refusal precedes the monitor. A probe needs only that turn, while
\* testConnection also needs a lease once it has acquired the turn.
Request ==
    /\ Active(job) /\ nested = "new" /\ (~Physical \/ HoldingAllocator)
    /\ nested' = IF Refuse(OtherThread) THEN "refused" ELSE "monitor"
    /\ leases' = IF Rule = "loseLease" THEN {} ELSE leases
    /\ shutdown' = IF Rule = "drain" THEN "draining" ELSE shutdown
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, observer, other, marked, health, later, switched, setup>>
TakeTurn ==
    /\ nested = "monitor" /\ ~Waiting
    /\ nested' = IF Mode \in {"own", "spare"} THEN "pool" ELSE "allowed"
    /\ UNCHANGED <<vars, leases, marked, health, later, switched, setup>>
Claim ==
    /\ nested = "pool" /\ Room /\ nested' = "allowed"
    /\ UNCHANGED <<vars, leases, marked, health, later, switched, setup>>

\* The enclosing callback returns its connection even after catching a
\* refused check. Both the competing health check and a later check on the
\* original thread can now finish.
HandBack ==
    /\ Active(job) /\ ~Pending /\ nested \in {"refused", "allowed"} /\ Cardinality(leases) <= 1
    /\ phase' = [phase EXCEPT ![job] = "done"]
    /\ leases' = {} /\ marked' = (Rule = "sticky" /\ marked)
    /\ UNCHANGED <<executorB, queue, retained, retried, observer, shutdown, other, health, nested, later, switched, setup>>
CheckAgain ==
    /\ phase[job] = "done" /\ (~Competing \/ health = "finished") /\ later = "new"
    /\ later' = IF Refuse(FALSE) THEN "refused" ELSE "allowed"
    /\ UNCHANGED <<vars, leases, marked, health, nested, switched, setup>>

Step == Open \/ Reserve \/ BeginSetup \/ EndSetup \/ Replace \/ Retire \/ Compete \/ HealthDone
        \/ Request \/ TakeTurn \/ Claim \/ HandBack \/ CheckAgain
Check == Initial /\ [][Step]_state /\ WF_state(Step)
NoNestedWait == nested # "new" => (nested = "refused" <=> (Pooled /\ ~OtherThread))
NoStaleRefusal == later # "refused"
\* A refusal belongs to the nested check. It cannot change the caller's loan or close admission.
RefusalPreservesOwner == [][(nested = "new" /\ nested' = "refused") =>
    UNCHANGED <<vars, leases, marked, setup, switched>>]_state
Ownership == /\ (Pending => leases = {} /\ ~marked)
             /\ (Active(job) /\ setup = "handed" => marked /\ leases = {"first"})
             /\ (setup = "failed" => ~marked /\ leases = {})
BorrowerReturns == <>(phase[job] = "done")
ChecksFinish == <>(later = "allowed" /\ ~Waiting)
=============================================================================
