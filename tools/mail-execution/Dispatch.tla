----------------------------- MODULE Dispatch -----------------------------
EXTENDS Naturals, FiniteSets
CONSTANT Limit, Variant
\* Billing can prepare in parallel. Orders has a separate registration.
Clients == {"Billing","Orders"}
Slots == 1..(Limit + 1)
Other(i) == IF i = "Billing" THEN "Orders" ELSE "Billing"
VARIABLES cursor, offers, holder, waiting, demand, paused, stopping, last
v == <<cursor,offers,holder,waiting,demand,paused,stopping,last>>

Init == /\ cursor = "Billing" /\ last = "none"
        /\ offers = [i \in Clients |-> [s \in Slots |-> "idle"]]
        /\ holder = "free" /\ waiting = "none"
        /\ demand = "ready" /\ paused = FALSE /\ stopping = FALSE

\* A single FIFO place is shared. At most one outstanding request per
\* registration may compete for that place. Demand races use two slots in
\* the separate Parallel configuration.
Occupying(i) == {s \in Slots : offers[i][s] # "idle"}
Active(i) == i = "Orders" \/ (~paused /\ ~stopping /\ demand = "ready")
Eligible == {i \in Clients : Active(i) /\ Occupying(i) = {} /\ i # waiting}
Chosen == IF Variant = "fixed" /\ "Billing" \in Eligible THEN "Billing"
          ELSE IF cursor \in Eligible THEN cursor ELSE Other(cursor)
Offer ==
    /\ holder = "free" /\ Eligible # {}
    /\ LET i == Chosen IN
         /\ cursor' = Other(i) /\ last' = i
         /\ offers' = [offers EXCEPT ![i][1] = "queued"]
    /\ UNCHANGED <<holder,waiting,demand,paused,stopping>>
Run(i) ==
    /\ offers[i][1] = "queued"
    /\ offers' = [offers EXCEPT ![i][1] = "idle"]
    /\ holder' = IF holder = "free" THEN i ELSE holder
    /\ waiting' = IF holder # "free" /\ Variant # "advisory" THEN i ELSE waiting
    /\ UNCHANGED <<cursor,last,demand,paused,stopping>>
Finish(i) ==
    /\ holder = i
    /\ holder' = IF waiting # "none" THEN waiting ELSE "free"
    /\ waiting' = "none"
    /\ UNCHANGED <<cursor,last,offers,demand,paused,stopping>>

FairSteps == Offer \/ (\E i \in Clients : Run(i) \/ Finish(i))
Contention == Init /\ [][FairSteps]_v /\ WF_v(Offer)
              /\ \A i \in Clients : WF_v(Run(i)) /\ WF_v(Finish(i))
NoOverlap == /\ holder # waiting /\ (waiting # "none" => holder # "free")
             /\ \A i \in Clients : i = waiting => Occupying(i) = {}
BothAdmitted == \A i \in Clients : []<>(holder = i)
Turn == \A i \in Clients : []<>(last = i)
\* Isolate offer fairness from both the executor and the grant. An immediate
\* refusal of an offer releases the slot for the next eligible producer.
Decline(i) ==
    /\ offers[i][1] = "queued"
    /\ offers' = [offers EXCEPT ![i][1] = "idle"]
    /\ UNCHANGED <<cursor,holder,waiting,demand,paused,stopping,last>>
Rotation == Init /\ [][Offer \/ (\E i \in Clients : Decline(i))]_v /\ WF_v(Offer)
            /\ \A i \in Clients : WF_v(Decline(i))

\* Parallel Billing callbacks with a wake generation represented by current
\* versus stale work. Detached tasks can drain without calling the listener.
B == "Billing"
KeepTurn == UNCHANGED <<holder,waiting,cursor,last>>
Queued(s) == offers[B][s] \in {"queued","renewed"}
Withdraw(q) == [s \in Slots |-> IF q[s] \in {"queued","renewed"} THEN "withdrawn" ELSE q[s]]
Schedule(s) ==
    /\ Active(B) /\ offers[B][s] = "idle"
    /\ Cardinality(Occupying(B)) < Limit
    /\ offers' = [offers EXCEPT ![B][s] = "queued"]
    /\ KeepTurn /\ UNCHANGED <<demand,paused,stopping>>
Start(s) ==
    /\ Queued(s)
    /\ offers' = [offers EXCEPT ![B][s] = "current"]
    /\ KeepTurn /\ UNCHANGED <<demand,paused,stopping>>

\* Each wake distinguishes old reads from fresh ones. A handoff that has
\* yet to start can still read new work. Its rejection cannot erase the wake.
Renew(q) == [s \in Slots |-> IF q[s] = "queued" THEN "renewed" ELSE q[s]]
Wake ==
    /\ ~stopping /\ demand' = "ready"
    /\ LET renewed == Renew(offers[B])
       IN offers' = [offers EXCEPT ![B] = [s \in Slots |->
                    IF renewed[s] = "current" THEN "stale" ELSE renewed[s]]]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>

\* A rejected executor handoff waits for any new signal, an unreadable
\* pool for a pool change or wake, and an empty outbox for an explicit wake.
OnOpening == IF demand = "signal" THEN "ready" ELSE demand
Opening ==
    /\ ~stopping /\ demand' = OnOpening
    /\ offers' = [offers EXCEPT ![B] = Renew(@)]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>
PoolSignal ==
    /\ ~stopping /\ demand' = IF demand = "empty" THEN demand ELSE "ready"
    /\ offers' = [offers EXCEPT ![B] = Renew(@)]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>
Reject(s) ==
    /\ Queued(s)
    /\ demand' = IF demand = "ready" /\ offers[B][s] = "queued" /\ Variant # "retryRejected"
                 THEN "signal" ELSE demand
    /\ offers' = [offers EXCEPT ![B][s] = "idle"]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>
\* The final check failed before application entry. PoolCheck models
\* signals and expiry during this inspection separately.
FailCheck(s) ==
    /\ Queued(s)
    /\ demand' = IF Variant = "retryFailed" THEN "ready" ELSE "pool"
    /\ offers' = [offers EXCEPT ![B] = Renew([offers[B] EXCEPT ![s] = "idle"])]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>
End(s,empty) ==
    /\ offers[B][s] \in {"current","stale"}
    /\ LET park == empty /\ Variant # "ignoreEmpty" /\ (offers[B][s] = "current" \/ Variant = "lost")
           released == [offers[B] EXCEPT ![s] = "idle"]
       IN /\ demand' = IF park THEN "empty" ELSE OnOpening
          /\ offers' = [offers EXCEPT ![B] = IF park THEN Withdraw(released) ELSE Renew(released)]
    /\ KeepTurn /\ UNCHANGED <<paused,stopping>>
Pause ==
    /\ ~stopping /\ ~paused /\ paused' = TRUE
    /\ offers' = [offers EXCEPT ![B] = Withdraw(offers[B])]
    /\ KeepTurn /\ UNCHANGED <<demand,stopping>>
\* Resume asks this source to check capacity again. Only Wake supersedes
\* a previous empty read or marks an entered callback's answer as stale.
Resume ==
    /\ ~stopping /\ paused /\ paused' = FALSE
    /\ demand' = IF demand = "empty" \/ Variant = "silentResume" THEN demand ELSE "ready"
    /\ KeepTurn /\ UNCHANGED <<offers,stopping>>
Retire ==
    /\ ~stopping /\ stopping' = TRUE
    /\ offers' = [offers EXCEPT ![B] = Withdraw(offers[B])]
    /\ KeepTurn /\ UNCHANGED <<paused,demand>>
Drain(s) ==
    /\ offers[B][s] = "withdrawn"
    /\ offers' = [offers EXCEPT ![B][s] = "idle"]
    /\ KeepTurn /\ UNCHANGED <<demand,paused,stopping>>
Act == \/ Wake
       \/ Opening
       \/ PoolSignal
       \/ Pause
       \/ Resume
       \/ Retire
       \/ \E s \in Slots :
            \/ Schedule(s)
            \/ Start(s)
            \/ Reject(s)
            \/ FailCheck(s)
            \/ End(s,TRUE)
            \/ End(s,FALSE)
            \/ Drain(s)
       \/ (stopping /\ Occupying(B) = {} /\ UNCHANGED v)
Parallel == Init /\ [][Act]_v
Bounded == Cardinality(Occupying(B)) <= Limit
NoLateEntry == (paused \/ stopping \/ demand = "empty") => \A s \in Slots : ~Queued(s)
NoLostWake == [][(\A s \in Slots : (offers[B][s] = "stale" /\ End(s,TRUE)) => demand' = OnOpening)]_v
RejectionWaitsForSignal == [][(\A s \in Slots :
    (demand = "ready" /\ offers[B][s] = "queued" /\ Reject(s)) => demand' = "signal")]_v
FailureNeedsPool == [][(\A s \in Slots : FailCheck(s) => demand' = "pool") /\
                        (demand = "pool" /\ Opening => demand' = "pool")]_v
ResumeRechecks == [][(Resume /\ demand \in {"signal", "pool"}) => demand' = "ready"]_v
EmptyNeedsWake == [][(demand = "empty" /\ ~Wake) => demand' = "empty"]_v
\* A current empty result must create the wait. Earlier application wakes
\* also protect a queued handoff from a late rejection.
CurrentEmptyParks == [][(\A s \in Slots :
    (offers[B][s] = "current" /\ End(s,TRUE)) => demand' = "empty")]_v
\* Check the wake itself, even when ignoring it would leave all variables unchanged.
WakeRestoresDemand == ~stopping => ENABLED (Wake /\ demand' = "ready"
    /\ \A s \in Slots :
        /\ (Queued(s) => offers'[B][s] = "renewed")
        /\ (offers[B][s] = "current" => offers'[B][s] = "stale"))
WithdrawnStaysOut == [][(\A s \in Slots :
    offers[B][s] = "withdrawn" => offers'[B][s] \in {"withdrawn","idle"})]_v
NoOverlapWitness == ~(\E s,t \in Slots : offers[B][s] = "stale" /\ offers[B][t] = "current")
=============================================================================
