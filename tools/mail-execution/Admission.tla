----------------------------- MODULE Admission -----------------------------
EXTENDS Naturals, Sequences, FiniteSets
CONSTANT Places, Variant
\* The queue contains first requests, not execution tasks. One grant may
\* instead become a send. A stopped send can still owe a completion report.
Clients == {"listener", "direct", "send", "retry"}
VARIABLES queue, held, admitted, reporting, registration, callback, draining,
          requested, spent, jumped
vars == <<queue, held, admitted, reporting, registration, callback, draining,
          requested, spent, jumped>>

Init == /\ queue = <<>> /\ held = {} /\ admitted = {} /\ reporting = {}
        /\ registration = "open" /\ callback = "offered" /\ draining = FALSE
        /\ requested = {} /\ spent = {} /\ jumped = FALSE

Queued == {queue[i] : i \in 1..Len(queue)}
Remove(c) == SelectSeq(queue, LAMBDA x : x # c)
Free == Places - Cardinality(held) - Cardinality(admitted)
Join(c) ==
    /\ c \notin requested /\ (~draining \/ c = "retry")
    /\ c = "listener" => (registration = "open" /\ callback = "offered")
    /\ queue' = Append(queue,c) /\ requested' = requested \cup {c}
    /\ callback' = IF c = "listener" THEN "waiting" ELSE callback
    /\ UNCHANGED <<held,admitted,reporting,registration,draining,spent,jumped>>

Allocate(c) ==
    /\ Free > 0 /\ c \in Queued /\ (Variant = "jump" \/ Head(queue) = c)
    /\ jumped' = (jumped \/ Head(queue) # c)
    /\ queue' = Remove(c)
    /\ IF c \in {"listener","direct"}
          THEN /\ held' = held \cup {c} /\ UNCHANGED admitted
          ELSE /\ admitted' = admitted \cup {c} /\ UNCHANGED held
    /\ callback' = IF c # "listener" THEN callback
                   ELSE IF Variant = "split" THEN "unseen" ELSE "checking"
    /\ UNCHANGED <<reporting,registration,draining,requested,spent>>

Withdraw(c) ==
    /\ c \in Queued /\ queue' = Remove(c)
    /\ callback' = IF c = "listener" THEN "done" ELSE callback
    /\ UNCHANGED <<held,admitted,reporting,registration,draining,requested,spent,jumped>>

Enter ==
    /\ callback = "checking" /\ "listener" \in held /\ registration = "open"
    /\ callback' = "inside"
    /\ UNCHANGED <<queue,held,admitted,reporting,registration,draining,requested,spent,jumped>>

Consume(c) ==
    /\ c \in held /\ ~draining /\ c \notin spent
    /\ c = "listener" => callback = "inside"
    /\ spent' = spent \cup {c} /\ held' = held \ {c} /\ admitted' = admitted \cup {c}
    /\ UNCHANGED <<queue,reporting,registration,callback,draining,requested,jumped>>

\* Expiry, unused return and a pool that filled during the final check.
ReturnUnused(c) ==
    /\ c \in held /\ held' = held \ {c}
    /\ callback' = IF c = "listener" /\ callback # "inside" THEN "done" ELSE callback
    /\ UNCHANGED <<queue,admitted,reporting,registration,draining,requested,spent,jumped>>

Exit ==
    /\ callback = "inside" /\ callback' = "done" /\ held' = held \ {"listener"}
    /\ UNCHANGED <<queue,admitted,reporting,registration,draining,requested,spent,jumped>>

Cancel(c) ==
    /\ c \in admitted \ reporting /\ reporting' = reporting \cup {c}
    /\ UNCHANGED <<queue,held,admitted,registration,callback,draining,requested,spent,jumped>>
Finish(c) ==
    /\ c \in admitted /\ admitted' = admitted \ {c} /\ reporting' = reporting \ {c}
    /\ UNCHANGED <<queue,held,registration,callback,draining,requested,spent,jumped>>

Close ==
    /\ registration = "open" /\ registration' = "closing"
    /\ queue' = Remove("listener")
    /\ held' = IF callback \in {"inside","unseen"} THEN held ELSE held \ {"listener"}
    /\ callback' = IF callback = "inside" \/ (Variant = "wait" /\ callback = "offered")
                   THEN callback ELSE "done"
    /\ UNCHANGED <<admitted,reporting,draining,requested,spent,jumped>>
Drain ==
    /\ registration = "closing" /\ callback = "done" /\ registration' = "retired"
    /\ UNCHANGED <<queue,held,admitted,reporting,callback,draining,requested,spent,jumped>>
Shutdown ==
    /\ ~draining /\ draining' = TRUE /\ held' = {}
    /\ queue' = IF Variant = "dropRetry" THEN <<>> ELSE SelectSeq(queue, LAMBDA x : x = "retry")
    /\ callback' = IF callback = "inside" THEN callback ELSE "done"
    /\ registration' = IF registration = "open" THEN "closing" ELSE registration
    /\ UNCHANGED <<admitted,reporting,requested,spent,jumped>>

Advance == \E c \in Clients : Allocate(c)
Quiescent == registration = "retired" /\ held = {} /\ admitted = {} /\ queue = <<>>
Next == (Quiescent /\ UNCHANGED vars) \/ Close \/ Drain \/ Shutdown \/ Enter \/ Exit
        \/ \E c \in Clients : Join(c) \/ Withdraw(c) \/ Allocate(c) \/ Consume(c)
                              \/ ReturnUnused(c) \/ Cancel(c) \/ Finish(c)

Spec == Init /\ [][Next]_vars
        /\ WF_vars(Advance) /\ WF_vars(Exit) /\ WF_vars(Drain)
        /\ \A c \in Clients : WF_vars(Finish(c)) /\ WF_vars(ReturnUnused(c))

Conservation == /\ Cardinality(held) + Cardinality(admitted) <= Places
                /\ held \cap admitted = {} /\ reporting \subseteq admitted
                /\ Queued \cap (held \cup admitted) = {} /\ held \cap spent = {}
                /\ draining => (held = {} /\ Queued \subseteq {"retry"})
RetirementReturnsGrants == registration = "retired" =>
    ("listener" \notin (held \cup Queued) /\ callback = "done")
Fifo == ~jumped

\* A missing request also satisfies WaitingEnds. Check who keeps a turn
\* during drain, including a retry that has yet to ask for its next place.
RetryEligible == draining /\ "retry" \notin requested => ENABLED (Join("retry") /\ "retry" \in Queued')
ReportAvailable == \A c \in admitted \ reporting : ENABLED (Cancel(c) /\ c \in reporting')
\* A first request joins at the tail. Only the head can win. On all other
\* steps, retain the original order of every request that still has a turn.
QueueOrder ==
    LET leaves(c) == Withdraw(c) \/ (c = "listener" /\ Close) \/ (c # "retry" /\ Shutdown)
    IN /\ \A c \in Clients :
            /\ (Join(c) => c \notin requested /\ queue' = queue \o <<c>>)
            /\ (Allocate(c) => queue = <<c>> \o queue')
       /\ (~(\E c \in Clients : Join(c) \/ Allocate(c)) =>
            queue' = SelectSeq(queue, LAMBDA prior : ~leaves(prior)))
AdmissionEffects == [][
    /\ QueueOrder
    /\ \A c \in Clients :
        /\ (Allocate(c) => IF c \in {"send", "retry"} THEN c \in admitted' ELSE c \in held')
        /\ (Consume(c) => c \in admitted' /\ c \in spent')
        /\ (Cancel(c) => reporting \subseteq reporting')
    /\ (Close /\ callback = "inside" => held' = held)
    /\ (Shutdown => UNCHANGED <<admitted, reporting>>)
]_vars
EventuallyRetired == (registration = "closing") ~> (registration = "retired")
WaitingEnds == \A c \in Clients : (c \in Queued) ~> (c \notin Queued)
NoTransferWitness == ~(registration = "retired" /\ "listener" \in admitted)
=============================================================================
