------------------------ MODULE DaemonMailerRegistry ------------------------
EXTENDS Naturals, FiniteSets, DaemonCleanup
CONSTANT Fault
ASSUME Fault \in {"none", "forget", "replacement", "duplicate", "unsafe", "skip", "failEarly", "newest"}

\* Two slots. A and R are successive entries for one profile. B shares
\* the cache with A. Only the capacity contest needs a third profile C.
Entries == {"A", "B", "R", "C"}
VARIABLES lookup, owned, made, active, started, completed, frozen,
          stopping, slots, scan, factories, closes, interrupted, failedClose, late
vars == <<lookup, owned, made, active, started, completed, frozen,
          stopping, slots, scan, factories, closes, interrupted, failedClose, late>>

Init ==
    /\ lookup = {} /\ owned = {} /\ made = {} /\ active = {}
    /\ started = {} /\ completed = {} /\ frozen = {} /\ stopping = FALSE
    /\ slots = 2 /\ scan = "idle" /\ factories = 0 /\ closes = 0
    /\ interrupted = "none" /\ failedClose = FALSE /\ late = "none"

\* A missing profile is rechecked under entryCreationLock. At the gate,
\* registration publishes one construction future and adds its close debt.
Install(e) ==
    /\ owned' = owned \cup {e} /\ lookup' = lookup \cup {e}
    /\ factories' = factories + 1

Register(e) ==
    /\ ~stopping /\ slots > 0 /\ scan \in {"idle","swept"}
    /\ e \notin (owned \cup completed)
    /\ e = "A" \/ (e = "B" /\ "A" \in lookup) \/ (e = "R" /\ scan = "swept")
    /\ Install(e) /\ slots' = slots - 1
    /\ UNCHANGED <<made, active, started, completed, frozen, stopping, scan,
                   closes, interrupted, failedClose, late>>

\* A competing same-profile acquire joins the existing future. Attaching
\* another waiter changes no registry state, running another factory does.
Compete ==
    /\ ~stopping /\ "A" \in lookup \ made
    /\ factories' = IF Fault = "duplicate" THEN factories + 1 ELSE factories
    /\ UNCHANGED <<lookup, owned, made, active, started, completed, frozen,
                   stopping, slots, scan, closes, interrupted, failedClose, late>>

Construct(e) ==
    /\ e \in owned \ made
    /\ made' = made \cup {e}
    /\ late' = IF e = "A" /\ e \notin lookup THEN "success" ELSE late
    /\ UNCHANGED <<lookup, owned, active, started, completed, frozen, stopping,
                   slots, scan, factories, closes, interrupted, failedClose>>

Fail ==
    /\ "A" \in owned \ made
    /\ slots' = IF "A" \in lookup THEN slots + 1 ELSE slots
    /\ lookup' = lookup \ {"A"} /\ owned' = CompleteCleanup(owned, "A")
    /\ completed' = completed \cup {"A"}
    /\ late' = IF "A" \notin lookup THEN "failure" ELSE late
    /\ UNCHANGED <<made, active, started, frozen, stopping, scan, factories,
                   closes, interrupted, failedClose>>

\* Lease multiplicity is folded into the last release. Existing-only
\* acquisition takes shutdownGate. A regular acquire already waiting on
\* the future can still take its lease between freeze and forced retirement.
Ready(e) == e \in lookup \cap made /\ e \notin started
Acquire(e) ==
    /\ Ready(e) /\ e \notin active /\ active' = active \cup {e}
    /\ UNCHANGED <<lookup, owned, made, started, completed, frozen, stopping,
                   slots, scan, factories, closes, interrupted, failedClose, late>>
Release(e) ==
    /\ e \in active /\ active' = active \ {e}
    /\ UNCHANGED <<lookup, owned, made, started, completed, frozen, stopping,
                   slots, scan, factories, closes, interrupted, failedClose, late>>

Idle(e) == Ready(e) /\ e \notin active
Remove(e) ==
    /\ lookup' = lookup \ {e} /\ slots' = slots + 1
    /\ UNCHANGED <<owned, made, active, started, completed, frozen, stopping,
                   factories, closes, interrupted, failedClose, late>>

\* Expiration on the reaper never holds entryCreationLock while closing.
Sweep ==
    /\ ~stopping /\ Idle("A") /\ scan = "idle"
    /\ Remove("A") /\ scan' = "swept"

\* A miss at capacity snapshots A before B. Intervening leases change
\* eligibility, not that order. A successful eviction runs close inline
\* while holding entryCreationLock, but has already returned the slot.
Snapshot ==
    /\ ~stopping /\ lookup = {"A", "B"} /\ scan = "idle"
    /\ scan' = IF Idle("A") /\ Idle("B") THEN "bothIdle" ELSE "checking"
    /\ UNCHANGED <<lookup, owned, made, active, started, completed, frozen,
                   stopping, slots, factories, closes, interrupted, failedClose, late>>
Search ==
    /\ scan \in {"checking", "bothIdle"}
    /\ IF (Idle("A") /\ ~(Fault = "newest" /\ Idle("B"))) \/ (Fault = "unsafe" /\ "A" \in lookup)
       THEN /\ Remove("A") /\ scan' = "A"
       ELSE /\ scan' = CASE Fault = "skip" -> "refused"
                         [] scan = "bothIdle" -> "leaseRace"
                         [] OTHER -> "next"
            /\ UNCHANGED <<lookup, owned, made, active, started, completed,
                           frozen, stopping, slots, factories, closes, interrupted, failedClose, late>>

\* Each entry has its own monitor. B can gain a lease even after A
\* failed its eligibility check. There is no second visit to A.
CheckNext ==
    /\ scan \in {"next", "leaseRace"}
    /\ IF Idle("B")
       THEN /\ Remove("B") /\ scan' = "B"
       ELSE /\ scan' = "retry"
            /\ UNCHANGED <<lookup, owned, made, active, started, completed,
                           frozen, stopping, slots, factories, closes, interrupted, failedClose, late>>
\* Always retry the semaphore, even when no candidate retired. A failed
\* factory can return a slot after enumeration. An interrupted inline
\* close also lets the caller proceed before detached cleanup finishes.
Reserve ==
    /\ scan = "retry" \/ (scan \in {"A", "B"} /\ (scan \in completed \/ scan = interrupted))
    /\ IF slots > 0
       THEN /\ slots' = slots - 1 /\ scan' = "reserved"
       ELSE /\ UNCHANGED slots /\ scan' = "refused"
    /\ UNCHANGED <<lookup, owned, made, active, started, completed, frozen,
                   stopping, factories, closes, interrupted, failedClose, late>>
Publish ==
    /\ scan = "reserved"
    /\ IF stopping
       THEN /\ slots' = slots + 1 /\ scan' = "refused" /\ UNCHANGED <<owned, lookup, factories>>
       ELSE /\ Install("C") /\ scan' = "admitted" /\ UNCHANGED slots
    /\ UNCHANGED <<made, active, started, completed, frozen, stopping,
                   closes, interrupted, failedClose, late>>

Freeze ==
    /\ ~stopping /\ stopping' = TRUE
    /\ frozen' = FreezeSet(owned, lookup, Fault = "forget")
    \* Distinguish a close already blocked before freeze from one that
    \* starts during shutdown. These labels only select witnesses.
    /\ late' = CASE scan = "A" /\ "A" \in started /\ "B" \in active -> "blocked"
                  [] interrupted = "A" /\ "R" \in active -> "replacement"
                  [] OTHER -> late
    /\ UNCHANGED <<lookup, owned, made, active, started, completed, slots,
                   scan, factories, closes, interrupted, failedClose>>
Force(e) ==
    /\ stopping /\ e \in frozen \cap lookup
    /\ lookup' = ForceRetirement(lookup, e) /\ slots' = slots + 1
    /\ UNCHANGED <<owned, made, active, started, completed, frozen, stopping,
                   scan, factories, closes, interrupted, failedClose, late>>

Start(e) ==
    /\ e \in (owned \cap made) \ (lookup \cup started)
    /\ started' = started \cup {e} /\ closes' = closes + 1
    /\ UNCHANGED <<lookup, owned, made, active, completed, frozen, stopping, slots,
                   scan, factories, interrupted, failedClose, late>>
\* One interrupted close wait, on the reaper, a capacity eviction or
\* a shutdown thread. Only Finish(e) acknowledges the actual cleanup.
Interrupt(e) ==
    /\ e \in started \ completed /\ interrupted = "none"
    /\ interrupted' = e /\ UNCHANGED scan
    /\ UNCHANGED <<lookup, owned, made, active, started, completed, frozen,
                   stopping, slots, factories, closes, failedClose, late>>
Finish(e) ==
    /\ e \in started \ completed
    /\ owned' = CompleteCleanup(owned, e) /\ completed' = completed \cup {e}
    /\ IF Fault = "replacement" /\ e = "A" /\ interrupted = "A" /\ "R" \in lookup \cap active
       THEN /\ started' = started \cup {"R"} /\ closes' = closes + 1
       ELSE UNCHANGED <<started, closes>>
    /\ UNCHANGED <<lookup, made, active, frozen, stopping, slots, scan,
                   factories, interrupted, failedClose, late>>
FailClose ==
    /\ "B" \in started \ completed /\ interrupted # "B"
    /\ owned' = CompleteCleanup(owned, "B") /\ completed' = completed \cup {"B"}
    /\ failedClose' = TRUE
    /\ UNCHANGED <<lookup, made, active, started, frozen, stopping, slots, scan,
                   factories, closes, interrupted, late>>

Next == Compete \/ Fail \/ Sweep \/ Snapshot \/ Search \/ CheckNext \/ Reserve \/ Publish
        \/ Freeze \/ FailClose
        \/ \E e \in Entries : Register(e) \/ Construct(e) \/ Acquire(e) \/ Release(e)
                              \/ Force(e) \/ Start(e) \/ Interrupt(e) \/ Finish(e)
        \/ (stopping /\ owned = {} /\ UNCHANGED vars)
FairStarts == WF_vars(Freeze) /\ WF_vars(Search) /\ WF_vars(CheckNext) /\ WF_vars(Reserve) /\ WF_vars(Publish)
              /\ \A e \in Entries : WF_vars(Construct(e)) /\ WF_vars(Force(e)) /\ WF_vars(Start(e))
Run == Init /\ [][Next]_vars /\ FairStarts /\ \A e \in Entries : WF_vars(Finish(e))
Held == Init /\ [][Next]_vars /\ FairStarts /\ \A e \in Entries \ {"A"} : WF_vars(Finish(e))

UniqueFactory == factories = Cardinality(owned \cup completed)
Capacity == slots + Cardinality(lookup) + (IF scan = "reserved" THEN 1 ELSE 0) = 2
FrozenOwnership == stopping => owned \subseteq frozen
EntryIdentity == /\ lookup \subseteq owned /\ ~({"A", "R"} \subseteq lookup)
                 /\ started \cap lookup = {} /\ closes = Cardinality(started)
                 /\ started \subseteq made /\ made \cap completed \subseteq started
EligibleRetirement == [][(Search \/ CheckNext \/ Sweep) => lookup \ lookup' \subseteq (made \ active)]_vars
EligibleBorrow == [][active' \ active \subseteq (lookup \cap made) \ started]_vars
ContinuedSearch == [][(Search /\ ~Idle("A") /\ Idle("B") => scan' \in {"next", "leaseRace"})
                     /\ (CheckNext /\ Idle("B") => scan' = "B")]_vars
\* A scan uses its original order, but checks eligibility at each
\* entry. A failed factory can return a place between the scan and Reserve.
CapacityDecision == [][
    /\ (Search /\ Idle("A") => scan' = "A")
    /\ (Reserve => (scan' = "reserved" <=> slots > 0))
    /\ (Publish /\ ~stopping => scan' = "admitted" /\ "C" \in lookup' \cap owned')
    /\ (Publish /\ stopping => scan' = "refused" /\ "C" \notin lookup')
]_vars
\* Closing a wait does not discharge the cleanup of its Mailer.
InterruptedWait == [][interrupted' # interrupted => UNCHANGED <<owned, completed>>]_vars
\* Idle age is abstract. A second occupied slot cannot suppress an expiry opportunity.
SweepAvailable == ~stopping /\ scan = "idle" /\ "A" \in (lookup \cap made) \ (started \cup active)
                  => ENABLED Sweep
LeaseAvailable ==
    /\ \A e \in (lookup \cap made) \ (started \cup active) : ENABLED Acquire(e)
    /\ \A e \in active : ENABLED Release(e)
Joined == stopping /\ (CleanupJoined(frozen, completed) \/ (Fault = "failEarly" /\ failedClose /\ "B" \in frozen))
\* Even exceptional allOf completion waits for every original future.
StableJoin == Joined => frozen \subseteq completed
Drained == <>[](Joined /\ started = made /\ slots = 2)
Independent == <>[](stopping /\ owned \subseteq {"A"} /\ made = started)

NoLateFactory == ~(late = "success" /\ Joined)
NoLateFailure == ~(late = "failure" /\ Joined)
NoDetachedWait == ~(late = "replacement" /\ frozen = {"A", "R"} /\ completed = {"R"})
NoDetachedCapacity == [][~(Freeze /\ interrupted = "A" /\ "A" \in owned
                          /\ Ready("B") /\ Ready("C") /\ slots = 0)]_vars
NoIndependentClose == ~(late = "blocked" /\ "A" \notin completed /\ "B" \in completed /\ ~failedClose)
NoFallback == [][~(CheckNext /\ scan = "leaseRace" /\ "A" \in active /\ scan' = "B")]_vars

\* Observations from actual calls, including the result of the frozen
\* allOf, which excludes an interrupted cleanup that finished before freeze.
Lookup(e) == IF Ready(e) THEN "ready" ELSE "miss"
Drain == CASE ~Joined -> "waiting"
           [] interrupted \in frozen -> "interrupted"
           [] failedClose /\ "B" \in frozen -> "failed"
           [] OTHER -> "clean"
Closes == CASE closes = 0 -> "none"
            [] started = {"A"} -> "first"
            [] started = {"A", "B"} \/ started = {"A", "R"} -> "both"
            [] started = {"A", "B", "C"} -> "three"
            [] OTHER -> "unexpected"
=============================================================================
