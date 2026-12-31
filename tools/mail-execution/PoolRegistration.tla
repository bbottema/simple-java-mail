---------------------------- MODULE PoolRegistration ----------------------------
EXTENDS Naturals
CONSTANT Defect
ASSUME Defect \in {"none", "recursive", "missed", "stale", "replacement"}

\* The initial caller has installed a key. A selection retains that first
\* identity even if the caller cancels or another registration replaces it.
VARIABLES member, creator, state, nested, workers, subscribed, waiting, signalled
vars == <<member, creator, state, nested, workers, subscribed, waiting, signalled>>

Init ==
    /\ member = "first" /\ creator = "publisher" /\ state = "pending"
    /\ nested = FALSE /\ workers = 0 /\ subscribed = FALSE
    /\ waiting = FALSE /\ signalled = FALSE

CancelPublisher ==
    /\ state = "pending" /\ creator = "publisher"
    /\ creator' = "cancelled"
    /\ UNCHANGED <<member, state, nested, workers, subscribed, waiting, signalled>>
StartPublisher ==
    /\ state = "pending" /\ creator = "publisher" /\ state' = "starting"
    /\ UNCHANGED <<member, creator, nested, workers, subscribed, waiting, signalled>>
ClaimSelected ==
    /\ state = "pending" /\ creator = "cancelled"
    /\ creator' = "selection" /\ state' = "starting"
    /\ UNCHANGED <<member, nested, workers, subscribed, waiting, signalled>>

\* Same-key recursion is on the creator thread, so a reentrant lock alone
\* admits it. Other threads merely wait for this initialization to finish.
Reenter ==
    /\ state = "starting" /\ ~nested /\ member = "first"
    /\ nested' = TRUE /\ workers' = IF Defect = "recursive" THEN 1 ELSE 0
    /\ UNCHANGED <<member, creator, state, subscribed, waiting, signalled>>
Replace ==
    /\ state = "starting" /\ member = "first" /\ member' = "replacement"
    /\ UNCHANGED <<creator, state, nested, workers, subscribed, waiting, signalled>>
Publish ==
    /\ state = "starting" /\ state' = IF member = "first" THEN "ready" ELSE "retiring"
    /\ workers' = workers + 1
    /\ subscribed' = (member = "first" /\ (creator = "publisher" \/ Defect # "missed"))
    /\ UNCHANGED <<member, creator, nested, waiting, signalled>>
Fail ==
    /\ state = "starting" /\ state' = "failed"
    /\ member' = CASE Defect = "replacement" -> "absent"
                   [] Defect = "stale" /\ creator = "selection" -> member
                   [] member = "first" -> "absent"
                   [] OTHER -> member
    /\ UNCHANGED <<creator, nested, workers, subscribed, waiting, signalled>>
RetireOld ==
    /\ state = "retiring" /\ state' = "removed" /\ workers' = workers - 1
    /\ UNCHANGED <<member, creator, nested, subscribed, waiting, signalled>>

Borrow ==
    /\ state = "ready" /\ state' = "full"
    /\ UNCHANGED <<member, creator, nested, workers, subscribed, waiting, signalled>>
Wait ==
    /\ state = "full" /\ ~waiting /\ waiting' = TRUE
    /\ UNCHANGED <<member, creator, state, nested, workers, subscribed, signalled>>
Release ==
    /\ state = "full" /\ waiting /\ state' = "returned" /\ signalled' = subscribed
    /\ UNCHANGED <<member, creator, nested, workers, subscribed, waiting>>

Next == CancelPublisher \/ StartPublisher \/ ClaimSelected \/ Reenter \/ Replace
        \/ Publish \/ Fail \/ RetireOld \/ Borrow \/ Wait \/ Release
Run == Init /\ [][Next]_vars /\ WF_vars(Next)
OneInitializer == workers = IF state \in {"ready","full","returned","retiring"} THEN 1 ELSE 0
OnlyCurrent == state = "failed" => member # "first"
ReplacementSurvives == [][member = "replacement" => member' = "replacement"]_vars
OpeningDelivered == state = "returned" => signalled
Settles == <>(state \in {"returned","removed","failed"})
NoSelectedOpening == ~(creator = "selection" /\ signalled)
NoLateReplacement == ~(member = "replacement" /\ state = "removed" /\ nested)
CurrentSubscription == subscribed => member = "first"
OnlyCurrentReady == state \in {"ready","full","returned"} => member = "first"
\* Only a replaced initializer can retire a successful publication.
CurrentPublication == state \in {"retiring","removed"} => member = "replacement"
=============================================================================
