----------------------------- MODULE RetryReplay -----------------------------
EXTENDS RetryTurns, Sequences

\* The second turn may already be executing when schedule() returns.
\* Keep the visible count independent of the order of the late replies.
Count == CASE Cardinality(send.entries) = 1 -> "1"
           [] Cardinality(send.entries) = 2 -> "2"
           [] OTHER -> "3"
Ticket == Count \o (IF send.result = "Open" /\ send.ticket THEN "/parked" ELSE "/lost")
DrainStatus == IF shutdown = "Draining" THEN "pending" ELSE "closed"
Admission == IF send.place = 0 THEN "only" ELSE "busy"
Completion ==
    CASE send.result = "Stopped" /\ send.receipt = "Temporary" -> "cancelled-451"
      [] send.result = "ResumeFailed" /\ send.receipt = "Temporary" -> "rejected-451"
      [] send.result = "Result" /\ send.receipt = "Accepted" -> "accepted"
      [] OTHER -> "unexpected"
Terminal == Count \o "/" \o Completion

\* A late reply and a repeated stale task are separately observable. The
\* accepted operation may perform an internal step or ignore the old event.
\* The marker lasts for the one transition that checks the stale event.
TurnNext == (Next /\ event' = "none") \/ ObsoleteTimer \/ ObsoleteCommand
AfterDecision == IF send.result = "Open" THEN StopOrDeadline ELSE UNCHANGED vars
=============================================================================
