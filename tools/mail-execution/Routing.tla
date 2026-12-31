----------------------------- MODULE Routing -----------------------------
\* A failed while B filled up. Can C take the next visit? If B is replaced
\* under the same key, the new registration cannot enter this traversal.
EXTENDS Naturals, FiniteSets

CONSTANT StaleOrder, ForgetExclusion, BRegisteredFirst, WaitBudget
ASSUME StaleOrder \in BOOLEAN /\ ForgetExclusion \in BOOLEAN
       /\ BRegisteredFirst \in BOOLEAN /\ WaitBudget \in {0, 1}

VARIABLES pool, route
vars == <<pool, route>>
Original == {"A", "B", "C"}
NextMember(s) ==
    IF BRegisteredFirst /\ "B" \in s THEN "B"
    ELSE IF "A" \in s THEN "A"
    ELSE IF "B" \in s THEN "B"
    ELSE IF "C" \in s THEN "C"
    ELSE "B2"

\* A simple balancing strategy uses a stable preference order. C may be a
\* late registration. B may have an authentication failure on record.
Init ==
    /\ \E members \in {{"A", "B"}, Original}, cached \in BOOLEAN :
        pool = [members |-> members, free |-> members, cached |-> cached]
    /\ route = [phase |-> "Selecting", captured |-> {}, bWasFree |-> FALSE, visits |-> {},
                count |-> 0, chosen |-> "None", available |-> TRUE,
                prepared |-> "None", connection |-> "None", provider |-> "None",
                submissions |-> 0, failures |-> {}, auth |-> FALSE,
                forgotten |-> FALSE, budget |-> WaitBudget, stopped |-> FALSE, outcome |-> "Pending"]

\* The first selection freezes registration identities. It cannot freeze room.
Frozen == IF route.captured = {} THEN pool.members ELSE route.captured
\* Eligibility is observed before binding. Losing B between those steps cannot
\* erase the refusal, even though B is no longer available for a visit.
Cached == IF pool.cached THEN Frozen \cap {"B"} ELSE {}
\* A departed, unvisited peer drops out. Its replacement does not join. In
\* contrast, losing the chosen peer during preparation ends this visit.
Remaining == (Frozen \cap pool.members) \ (route.visits \cup Cached)
Ready == Remaining \cap pool.free
Finished == route.phase = "Done"
Done(reason) == [route EXCEPT !.phase = "Done", !.outcome = reason]

JoinC ==
    /\ ~Finished /\ "C" \notin pool.members
    /\ pool' = [pool EXCEPT !.members = @ \cup {"C"}, !.free = @ \cup {"C"}]
    /\ UNCHANGED route

ReplaceB ==
    /\ ~Finished /\ "B" \in pool.members
    /\ pool' = [pool EXCEPT !.members = (@ \ {"B"}) \cup {"B2"},
                            !.free = (@ \ {"B"}) \cup {"B2"}]
    /\ UNCHANGED route

ChangeRoom(member) ==
    /\ member \in pool.members
    /\ route.phase \in {"Selecting", "Chosen", "Connecting", "Disposing"}
    /\ pool' = [pool EXCEPT !.free = IF member \in @ THEN @ \ {member} ELSE @ \cup {member}]
    /\ UNCHANGED route

\* A candidate can cease to be selectable between its eligibility check
\* and the caller binding the selection. Keep the identity seen here.
InspectEligibility ==
    /\ route.phase = "Selecting" /\ Ready # {}
    /\ route' = [route EXCEPT !.phase = "Inspected", !.captured = Frozen]
    /\ UNCHANGED pool

\* The negative control blindly follows the captured remainder after A.
SelectMember ==
    /\ route.phase = "Inspected" /\ Ready # {}
    /\ LET candidates == IF StaleOrder /\ route.bWasFree /\ "A" \in route.failures
                         THEN Remaining ELSE Ready
           member == NextMember(candidates)
       IN route' = [route EXCEPT !.phase = "Binding", !.chosen = member,
                                 !.available = member \in Ready,
                                 !.bWasFree = IF route.visits = {} THEN "B" \in Ready ELSE @,
                                 !.visits = @ \cup {member}, !.count = @ + 1]
    /\ UNCHANGED pool

\* Binding a different generation, even for the same Session, must fail.
\* The faulty variant forgets a peer's recorded refusal if it has left.
BindMember ==
    /\ route.phase = "Binding"
    /\ route' = IF route.chosen \notin pool.members THEN Done("Capacity")
                ELSE [route EXCEPT !.phase = "Chosen",
                       !.forgotten = @ \/ (ForgetExclusion /\ Cached # {} /\ "B" \notin pool.members)]
    /\ UNCHANGED pool

\* A full pool spends the same wait budget across selections. Even after an
\* outage, one busy original peer prevents advancing to another stage.
WaitForRoom ==
    /\ route.phase \in {"Selecting", "Inspected"} /\ Ready = {} /\ Remaining # {}
    /\ route' = IF route.budget = 0 THEN Done("Capacity")
                ELSE [route EXCEPT !.budget = 0]
    /\ UNCHANGED pool

\* A stricter stage can name the same cluster. It reuses the failures,
\* including cached skips, but must make its own permission decision.
\* Here an authorized next group has a single healthy relay.
AdvanceStage ==
    /\ route.phase \in {"Selecting", "Inspected"} /\ Remaining = {}
    /\ route' = IF route.failures \cup (Cached \cap pool.members) = {} THEN Done("Capacity")
                ELSE [route EXCEPT !.phase = "StrictStage"]
    /\ UNCHANGED pool

CheckStrictStage ==
    /\ route.phase = "StrictStage"
    /\ route' = IF route.auth \/ (Cached # {} /\ ~route.forgotten) THEN Done("Security")
                ELSE [route EXCEPT !.phase = "Outside"]
    /\ UNCHANGED pool

OutsideAccepted ==
    /\ route.phase = "Outside"
    /\ route' = [Done("Accepted") EXCEPT !.provider = "outside", !.submissions = @ + 1]
    /\ UNCHANGED pool

\* The application can stop during preparation or while setup is in flight.
\* A late setup success must still be disposed of without entering the provider.
Cancel ==
    /\ ~Finished /\ ~route.stopped /\ route.phase # "Submitting"
    /\ route' = IF route.phase \in {"Connecting", "Disposing", "Connected"}
                THEN [route EXCEPT !.stopped = TRUE]
                ELSE [Done("Cancelled") EXCEPT !.stopped = TRUE]
    /\ UNCHANGED pool

PrepareForVisit ==
    /\ route.phase = "Chosen"
    /\ route' = IF route.chosen \notin pool.members THEN Done("Capacity")
                ELSE [route EXCEPT !.phase = "Connecting", !.prepared = route.chosen]
    /\ UNCHANGED pool

\* Setup for the pinned visit can fail for reasons other than availability.
\* The provider reply includes any wait for a lease after selection. The
\* free set describes other selectors' opportunities, never a lease grant.
\* The first stage permits authentication failover, the second forbids it.
Setup(response) ==
    /\ route.phase = "Connecting"
    /\ route' = IF route.stopped THEN [route EXCEPT !.phase = "Disposing"]
                ELSE IF route.chosen \notin pool.members \/ response = "Capacity" THEN Done("Capacity")
                ELSE IF response = "Connected"
                     THEN [route EXCEPT !.phase = "Connected", !.connection = route.chosen]
                     ELSE [route EXCEPT !.phase = "Disposing",
                                !.auth = @ \/ response = "Auth",
                                !.failures = @ \cup {route.chosen}]
    /\ UNCHANGED pool

SetupReply == \E response \in {"Connected", "Outage", "Auth", "Capacity"} : Setup(response)

ReleaseVisit ==
    /\ route.phase = "Disposing" \/ (route.phase = "Connected" /\ route.stopped)
    /\ route' = IF route.stopped THEN Done("Cancelled")
                ELSE [route EXCEPT !.phase = "Selecting", !.prepared = "None", !.chosen = "None"]
    /\ UNCHANGED pool

\* This ends connection failover, even for an opaque or unsuccessful reply.
EnterProvider ==
    /\ route.phase = "Connected" /\ ~route.stopped
    /\ route' = [route EXCEPT !.phase = "Submitting", !.provider = route.connection,
                              !.submissions = @ + 1]
    /\ UNCHANGED pool

Reply(reply) ==
    /\ route.phase = "Submitting"
    /\ route' = Done(reply)
    /\ UNCHANGED pool

ProviderReply == \E reply \in {"Accepted", "Partial", "Unknown", "Refused"} : Reply(reply)

PoolStep == InspectEligibility \/ SelectMember \/ BindMember \/ WaitForRoom \/ AdvanceStage
Next ==
    \/ JoinC \/ ReplaceB
    \/ \E member \in Original \cup {"B2"} : ChangeRoom(member)
    \/ Cancel \/ PoolStep \/ CheckStrictStage \/ OutsideAccepted \/ PrepareForVisit
    \/ SetupReply \/ ReleaseVisit \/ EnterProvider \/ ProviderReply
    \/ Finished /\ UNCHANGED vars

Route == Init /\ [][Next]_vars

\* The pool keeps servicing its request, even while room changes. Each step
\* can select, spend a tick waiting, time out or discover an exhausted group.
\* No fairness is attached to one candidate or to a particular room change.
FairRoute ==
    /\ Route
    /\ WF_vars(PoolStep)
    /\ WF_vars(CheckStrictStage)
    /\ WF_vars(OutsideAccepted)
    /\ WF_vars(PrepareForVisit)
    /\ WF_vars(SetupReply)
    /\ WF_vars(ReleaseVisit)
    /\ WF_vars(EnterProvider)
    /\ WF_vars(ProviderReply)

\* Check room at selection. A subsequent change cannot rewrite that choice.
ChoosesAvailablePeer == route.available
FiniteMembership ==
    /\ route.visits \subseteq route.captured
    /\ route.count = Cardinality(route.visits) /\ route.count <= 3
    /\ route.failures \subseteq route.visits
    /\ (route.captured # {} => Cardinality(route.captured \cap {"B", "B2"}) = 1)

\* A full or replaced pool cannot justify a jump to the next stage.
OnlyOutagesAdvance ==
    /\ (route.phase = "StrictStage" =>
        /\ route.failures \cup Cached # {}
        /\ route.captured \cap pool.members \subseteq route.failures \cup Cached)
    /\ (route.phase = "Outside" => ~route.auth /\ Cached = {})

RefusalPreserved ==
    Cached # {} => route.phase # "Outside" /\ route.provider # "outside"

\* No replay, no submission through another member, and no entry after stop.
PinnedSubmission ==
    /\ route.submissions <= 1
    /\ (route.stopped => route.submissions = 0)
    /\ (route.provider = "outside" => route.outcome = "Accepted" /\ route.submissions = 1)
    /\ (route.submissions = 1 /\ route.provider # "outside" =>
        /\ route.provider = route.chosen /\ route.provider = route.prepared
        /\ route.provider = route.connection /\ route.provider \in route.captured
        /\ route.phase \in {"Submitting", "Done"})

EventuallyDecided == <>Finished
\* A serviceable request gets a visit unless the opportunity disappears
\* before the pool runs or the caller cancels.
EventuallySelected ==
    (route.phase = "Selecting" /\ Ready # {}) ~>
        (route.phase = "Binding" \/ Ready = {} \/ route.stopped)

\* No later change in the pool can add a candidate to a captured group.
MembershipStaysFrozen ==
    [][route.captured # {} => route'.captured = route.captured]_vars

\* Only the pool can make a new choice. Loss of a selected registration
\* before claim ends the attempt. A later replacement is never substituted.
PinnedVisit ==
    [][/\ (route'.visits # route.visits =>
               /\ route.phase = "Inspected"
               /\ route'.captured = Frozen
               /\ route'.chosen \in Ready)
       /\ (route.phase \in {"Binding", "Chosen", "Connecting", "Connected"} =>
               route'.chosen = route.chosen)
       /\ (route.phase \in {"Binding", "Chosen", "Connecting"} /\ route.chosen \notin pool.members
           /\ ~route'.stopped /\ route'.phase # route.phase =>
               route'.outcome = "Capacity")]_vars

\* A refusal is justified at retirement or once the wait is spent.
\* A live chosen registration and an authorized next stage must still work.
SelectionDecisions ==
    [][/\ (BindMember /\ route.chosen \in pool.members => route'.phase = "Chosen")
       /\ (WaitForRoom /\ route.budget > 0 => route'.phase # "Done")
       /\ (CheckStrictStage /\ ~route.auth /\ Cached = {} => route'.phase = "Outside")]_vars

\* Use the relay's reply, independently of how the visit recorded it.
SetupEvidence ==
    [][\A response \in {"Outage", "Auth"} :
        (Setup(response) /\ ~route.stopped /\ route.chosen \in pool.members) =>
            /\ route'.phase = "Disposing"
            /\ route.chosen \in route'.failures
            /\ route'.auth = (route.auth \/ response = "Auth")]_vars

\* A stop retires permission to submit. Setup must still hand the
\* outstanding visit to disposal, even if a connection arrived late.
SetupAfterStop ==
    [][route.phase = "Connecting" /\ route.stopped /\ route'.phase # route.phase
       => route'.phase = "Disposing"]_vars

\* An earlier failure cannot make a live peer's successful setup look full.
LiveConnection ==
    [][Setup("Connected") /\ ~route.stopped /\ route.chosen \in pool.members
       => route'.phase = "Connected" /\ route'.connection = route.chosen]_vars

\* Even after an earlier authentication failure, this stage allows a
\* live peer to connect. The successful reply must remain available.
CanConnect ==
    route.phase = "Connecting" /\ ~route.stopped /\ route.chosen \in pool.members
    => ENABLED (Next /\ route'.phase = "Connected" /\ route'.connection = route.chosen)

\* Releasing a stopped visit preserves the caller's cancellation.
StoppedOutcome == Finished /\ route.stopped => route.outcome = "Cancelled"

ReplyPreserved ==
    [][\A reply \in {"Accepted", "Partial", "Unknown", "Refused"} :
        Reply(reply) => route'.outcome = reply]_vars

\* The two replay controls start with three registrations and a first
\* server that refuses connection setup with 421. Constrain these controls
\* only. The safety and progress checks keep all replies and both sizes.
ReplayGroup == Init /\ pool.members = Original
AvailabilityControl == ReplayGroup /\ [][Next]_vars
NoNewAuthenticationFailure == ~route.auth

\* Reach the actual three-member regression, including preparation and entry.
NoPreparedPeerWitness ==
    ~(route.provider = "C" /\ route.failures = {"A"} /\ route.bWasFree
      /\ "B" \in pool.members /\ "B" \notin pool.free /\ ~pool.cached)

\* A 421 was sufficient to advance after the unvisited B retired. B2 was
\* already available when this decision was made and could not replace B.
NoReplacementWitness ==
    ~(route.phase = "Outside" /\ route.captured = {"A", "B"}
      /\ route.failures = {"A"} /\ "B2" \in pool.free /\ route.visits = {"A"})

\* The strict stage sees B's cached authentication failure even after a
\* permissive stage allowed ordinary setup attempts at the other members
\* and B has since been replaced.
NoStrictWitness ==
    ~(route.outcome = "Security" /\ ~route.auth /\ Cached = {"B"}
      /\ route.failures = {"A", "C"} /\ "B2" \in pool.members)
=============================================================================
