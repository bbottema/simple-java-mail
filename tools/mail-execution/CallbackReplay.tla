------------------------- MODULE CallbackReplay -------------------------
EXTENDS Dispatch

Running ==
    LET entered == {s \in Slots : offers[B][s] \in {"current","stale"}}
    IN CASE Cardinality(entered) = 0 -> "0"
         [] Cardinality(entered) = 1 -> "1"
         [] OTHER -> "2"

\* A completed inspection can find the source parked. Offer a fresh empty
\* read only when there is demand, then record whether it actually entered.
ProbeOffer == IF Active(B) THEN Schedule(1) ELSE UNCHANGED v
ProbeEntry == IF Queued(1) THEN Start(1) ELSE UNCHANGED v
ProbeResult == IF offers[B][1] = "current" THEN "entered" ELSE "quiet"
ProbeReturn == IF offers[B][1] = "current" THEN End(1,TRUE) ELSE UNCHANGED v
========================================================================
