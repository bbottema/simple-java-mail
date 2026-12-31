---------------------------- MODULE RetryPermits ----------------------------
EXTENDS Integers, FiniteSets, Sequences
CONSTANT Variant, Capacity
ASSUME Variant \in {"correct", "early", "double", "stalled"} /\ Capacity = 2
Ids == {1, 2, 3}
VARIABLES ticket, ready, permits
vars == <<ticket, ready, permits>>
Init == /\ ticket = [i \in Ids |-> "new"] /\ ready = <<>> /\ permits = 0

Reserve(i) ==
    /\ ticket[i] = "new" /\ permits < Capacity
    /\ ticket' = [ticket EXCEPT ![i] = "reserved"]
    /\ permits' = permits + 1 /\ UNCHANGED ready
Signal(i) ==
    /\ ticket[i] = "reserved"
    /\ ticket' = [ticket EXCEPT ![i] = "ready"]
    /\ ready' = Append(ready, i) /\ UNCHANGED permits
Dispatch ==
    /\ ready # <<>>
    /\ Variant # "stalled" \/ Len(ready) > 1
    /\ ticket' = [ticket EXCEPT ![Head(ready)] = "dispatched"]
    /\ ready' = Tail(ready) /\ UNCHANGED permits

\* A withdrawn ticket cannot run again, but is still waiting for its report.
Withdraw(i) ==
    /\ ticket[i] \in {"reserved", "ready", "dispatched"}
    /\ ticket' = [ticket EXCEPT ![i] = "reporting"]
    /\ ready' = SelectSeq(ready, LAMBDA t : t # i)
    /\ permits' = IF Variant = "early" THEN permits - 1 ELSE permits
Release(i) ==
    /\ ticket[i] \in {"reserved", "reporting", "dispatched", "released"}
    /\ ticket' = [ticket EXCEPT ![i] = "released"]
    /\ permits' = IF ticket[i] = "released" /\ Variant # "double" THEN permits ELSE permits - 1
    /\ UNCHANGED ready
Next == Dispatch \/ (\E i \in Ids : Reserve(i) \/ Signal(i) \/ Withdraw(i) \/ Release(i))
        \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars

Owners == {i \in Ids : ticket[i] \notin {"new", "released"}}
Balanced == permits = Cardinality(Owners) /\ permits <= Capacity
SameReady ==
    LET queued == {ready[n] : n \in 1..Len(ready)}
    IN queued = {i \in Ids : ticket[i] = "ready"} /\ Cardinality(queued) = Len(ready)
Room == CASE permits = 0 -> "two" [] permits = 1 -> "one" [] OTHER -> "full"

\* The single dispatcher eventually runs and each handoff returns. No caller
\* needs to cancel a waiting email or supply another email to wake it.
FairDispatch == Spec /\ WF_vars(Dispatch)
ReadyProgress == \A i \in Ids : (ticket[i] = "ready" ~> ticket[i] \in {"dispatched", "reporting"})
\* Each dispatch must hand off exactly one ready ticket. Either owner may go first.
TicketTransfer ==
    [][ /\ (Dispatch => \E i \in Ids :
                ticket[i] = "ready" /\ ticket' = [ticket EXCEPT ![i] = "dispatched"])
        /\ \A i \in Ids :
            /\ (Signal(i) => ticket'[i] = "ready")
            /\ (Withdraw(i) => ticket'[i] = "reporting")
            /\ (Release(i) => ticket'[i] = "released")
            /\ (ticket[i] = "reporting" => ticket'[i] \in {"reporting", "released"}) ]_vars
=============================================================================
