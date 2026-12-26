---------------------------- MODULE PublicationReplay ----------------------------
EXTENDS Dispatch

\* A delayed executor, a FIFO waiter, alarm installation and a final pool
\* check can all hold a task before entry. The Java driver realizes each
\* barrier separately. The model asks whether that task still has permission.
Running(s) == offers[B][s] \in {"current", "stale"}
RunOrDrain(s) == IF Queued(s) THEN Start(s) ELSE Drain(s)
ReturnIfEntered(s) == IF Running(s) THEN End(s, TRUE) ELSE UNCHANGED v
Entry(s) == IF Running(s) THEN "entered" ELSE "quiet"

\* An empty read withdraws unstarted siblings. Only entered reads can
\* delay retirement. A paused task occupies its slot until drained.
Retirement == IF \E s \in Slots : Running(s) THEN "pending" ELSE "closed"
Returned == IF offers[B][1] = "idle" THEN "once" ELSE "pending"

\* The final probe uses a separate task slot, so an older delayed handoff
\* cannot be mistaken for an offer to the resumed listener.
TryOffer == IF Active(B) /\ Cardinality(Occupying(B)) < Limit
            THEN Schedule(Limit + 1) ELSE UNCHANGED v
Probe == IF Queued(Limit + 1) THEN "offered" ELSE "quiet"
==================================================================================
