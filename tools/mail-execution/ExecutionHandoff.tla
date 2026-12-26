---------------------- MODULE ExecutionHandoff ----------------------
EXTENDS WorkerReplay
CONSTANT OtherPlaces

\* A blocked worker or a held reservation occupies every other place.
\* The competitor probes from a separate caller and returns any grant.
ASSUME Workers + QueueCapacity = OtherPlaces + 1

\* A completed cancellation may be visible even before the assigned
\* worker picks up the inert turn. Report a receipt only after completion.
Evidence ==
    IF send.phase \notin {"Completing", "Done"} THEN "pending"
    ELSE CASE send.result = "Stopped" /\ send.receipt = "None" -> "cancelled-none"
           [] send.result = "Stopped" /\ send.receipt = "Temporary" -> "cancelled-451"
           [] send.result = "Result" /\ send.receipt = "Accepted" -> "accepted"
           [] OTHER -> "unexpected"

ExecutionStatus == Evidence \o (IF send.place = 0 THEN "/free" ELSE "/busy")
=====================================================================
