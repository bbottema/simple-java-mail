------------------------ MODULE WorkerReplay ------------------------
EXTENDS SendRetry, Sequences
CONSTANT Workers, QueueCapacity
ASSUME Workers > 0 /\ QueueCapacity >= 0

\* A second caller tries to reserve one place and immediately returns it.
\* No other send competes for admission in this controlled schedule.
WorkerStatus ==
    (IF send.phase \in {"Completing", "Done"} THEN "complete/" ELSE "pending/")
    \o (IF send.place = 0 \/ Workers + QueueCapacity > 1 THEN "free" ELSE "busy")
====================================================================
