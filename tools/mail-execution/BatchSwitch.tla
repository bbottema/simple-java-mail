----------------------------- MODULE BatchSwitch -----------------------------
EXTENDS Naturals, Sequences
CONSTANT Variant
ASSUME Variant \in {"correct", "read", "leak", "early", "stale"}
\* Email one was accepted on C via B. A is now usable again. Follow
\* the two leases while the old scope still keeps B from draining.
VARIABLES phase, published, stop, drained, returned, reads, result, borrower
vars == <<phase, published, stop, drained, returned, reads, result, borrower>>
Init == /\ phase = "gap" /\ published = "C" /\ stop = "none"
        /\ drained = "open" /\ returned = <<>> /\ reads = 1
        /\ result = "pending" /\ borrower = "none"
Acquire ==
    /\ phase = "gap" /\ phase' = "acquired"
    /\ UNCHANGED <<published, stop, drained, returned, reads, result, borrower>>
PublishTo(destination) ==
    /\ phase = "acquired" /\ phase' = "retiring"
    /\ published' = IF Variant = "leak" THEN "C" ELSE destination
    /\ UNCHANGED <<stop, drained, returned, reads, result, borrower>>
Publish == published = "C" /\ PublishTo("A")
Drain ==
    /\ phase \in {"acquired","retiring","released"} /\ drained = "open"
    /\ drained' = IF Variant = "early" THEN "closed" ELSE "waiting"
    /\ UNCHANGED <<phase, published, stop, returned, reads, result, borrower>>
Stop(reason) ==
    /\ phase \in {"acquired","retiring","released","ready"} /\ stop = "none"
    /\ (Variant # "read" \/ phase = "retiring")
    /\ stop' = reason
    /\ borrower' = IF Variant = "stale" /\ borrower = "live" THEN "aborted" ELSE borrower
    /\ UNCHANGED <<phase, published, drained, returned, reads, result>>
Release ==
    /\ phase = "retiring" /\ phase' = "released"
    /\ returned' = Append(returned, "C")
    /\ UNCHANGED <<published, stop, drained, reads, result, borrower>>
\* The old lease is fenced and can have a new borrower before the
\* enclosing scope returns from cleanup and releases B.
Borrow ==
    /\ phase = "released" /\ borrower = "none" /\ stop = "none"
    /\ borrower' = "live"
    /\ UNCHANGED <<phase, published, stop, drained, returned, reads, result>>
Settle(failed) ==
    /\ phase = "released"
    /\ phase' = IF failed THEN "ending" ELSE "ready"
    /\ result' = IF failed THEN "cleanup" ELSE result
    /\ drained' = IF drained = "waiting" THEN "closed" ELSE drained
    /\ UNCHANGED <<published, stop, returned, reads, borrower>>
CheckNext ==
    /\ phase = "ready"
    /\ LET submit == stop = "none" \/ Variant = "read"
       IN /\ phase' = "ending" /\ reads' = IF submit THEN 2 ELSE reads
          /\ result' = IF submit THEN "accepted" ELSE stop
    /\ UNCHANGED <<published, stop, drained, returned, borrower>>
Finish ==
    /\ phase = "ending" /\ phase' = "done"
    /\ returned' = Append(returned, published)
    /\ UNCHANGED <<published, stop, drained, reads, result, borrower>>
Work == Acquire \/ Publish \/ Release \/ Settle(TRUE) \/ Settle(FALSE) \/ CheckNext \/ Finish
Next == Work \/ Borrow \/ Drain \/ Stop("cancelled") \/ Stop("deadline") \/ (phase = "done" /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Work)
Settles == <>(phase = "done")
NoReadAfterStop == (stop # "none" \/ result = "cleanup") => reads = 1
ReleaseBoth == phase = "done" => returned = <<"C","A">>
KeepMiddle == phase \in {"acquired","retiring","released"} => drained # "closed"
FenceBorrower == borrower # "aborted"
Room == IF phase = "retiring" /\ "A" \notin {returned[i] : i \in 1..Len(returned)} THEN "busy" ELSE "wrong"
Terminal == result \o (IF reads = 1 THEN "/one" ELSE "/two")
            \o (IF returned = <<"C","A">> THEN "/free" ELSE "/held")
=============================================================================
