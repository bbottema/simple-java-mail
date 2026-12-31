---- MODULE DaemonAdmissionDecision ----
(* The server closes admission under the same gate as transfer and submission.
   "pending" denotes an incomplete ledger future, independent of the client. *)
TransferDecision(ready, free) ==
    IF ~ready THEN "stopped" ELSE IF free THEN "reserve" ELSE "full"

SubmitDecision(ready, original, result, room) ==
    CASE ~original \/ result # "pending" -> "observe"
      [] OTHER -> IF ~ready THEN "refuse" ELSE IF room THEN "submit" ELSE "busy"

OnStop(original, submitted, result) ==
    IF original /\ ~submitted /\ result = "pending" THEN "refused" ELSE result

OnDrain(result) == IF result = "pending" THEN "ambiguous" ELSE result
====
