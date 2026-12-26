------------------------- MODULE RoutingReplay -------------------------
EXTENDS Routing, Sequences
CONSTANT Members, Denied
ASSUME Members \in {2, 3} /\ Denied \in BOOLEAN

ClusterStart ==
    /\ Init
    /\ Cardinality(pool.members) = Members
    /\ pool.cached = Denied

Eligibility == IF Cached = {} THEN "eligible" ELSE "excluded"
Result == route.provider \o "/" \o route.outcome

\* A refuses setup. In the repeated-stage example C refuses too. All
\* other relays accept. Follow the actual choice, including the case
\* where no member can take the send. No action selects a winner.
RelayReply ==
    IF route.chosen = "A" \/ (route.chosen = "C" /\ Denied)
    THEN Setup("Outage")
    ELSE Setup("Connected")

\* Exclude events the driver never supplies (another join, external
\* cancellation etc.). Stop at the first terminal result. Extra steps
\* just pad shorter alternatives so all histories have the same length.
FinishRoute ==
    \/ PoolStep \/ CheckStrictStage \/ OutsideAccepted
    \/ PrepareForVisit \/ RelayReply \/ ReleaseVisit
    \/ EnterProvider \/ Reply("Accepted")
    \/ Finished /\ UNCHANGED vars

ReadResult == Finished /\ UNCHANGED vars
========================================================================
