---------------------------- MODULE RecheckVisit ----------------------------
EXTENDS Naturals
CONSTANT Variant
ASSUME Variant \in {"correct","perAttempt","cancelAll","stale"}
\* One outage at t=0. Recheck at t=10. A second attempt can start
\* five ticks later in the same visit. Each visit doubles the interval.
VARIABLES stage, failures, lastFailure, interval, independent, current, late
vars == <<stage, failures, lastFailure, interval, independent, current, late>>
Init ==
    /\ stage = "checking" /\ failures = 0 /\ lastFailure = 0 /\ interval = 10
    /\ independent = "open" /\ current = "first" /\ late = FALSE

Refuse ==
    /\ stage = "checking" /\ failures < 2
    /\ failures' = failures + 1
    /\ lastFailure' = IF failures = 0 THEN 10 ELSE 15
    /\ interval' = IF failures = 0 \/ Variant = "perAttempt" THEN interval * 2 ELSE interval
    /\ UNCHANGED <<stage, independent, current, late>>
EndVisit ==
    /\ stage = "checking" /\ failures = 2
    /\ stage' = "waiting" /\ current' = "none"
    /\ UNCHANGED <<failures,lastFailure,interval,independent,late>>
Cancel ==
    /\ stage = "checking" /\ failures = 1
    /\ stage' = "waiting" /\ current' = "none" /\ late' = TRUE
    /\ independent' = IF Variant = "cancelAll" THEN "old" ELSE independent
    /\ UNCHANGED <<failures,lastFailure,interval>>
Replace ==
    /\ stage = "waiting" /\ late
    /\ stage' = "replacement" /\ current' = "second" /\ independent' = "old"
    /\ UNCHANGED <<failures,lastFailure,interval,late>>
IndependentSuccess ==
    /\ independent # "done"
    /\ independent' = "done"
    /\ IF independent = "open" THEN /\ stage' = "healthy" /\ current' = "none"
                                  ELSE UNCHANGED <<stage,current>>
    /\ UNCHANGED <<failures,lastFailure,interval,late>>
LateSuccess ==
    /\ late /\ stage = "replacement"
    /\ late' = FALSE
    /\ current' = IF Variant = "stale" THEN "none" ELSE current
    /\ UNCHANGED <<failures,lastFailure,interval,independent,stage>>
Next == Refuse \/ EndVisit \/ Cancel \/ Replace \/ IndependentSuccess \/ LateSuccess \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars
SingleBackoff == stage = "waiting" => lastFailure + interval = (IF failures = 2 THEN 35 ELSE 30)
LocalCancellation == stage = "waiting" /\ late => independent = "open"
ReplacementOwns == stage = "replacement" => current = "second"

\* Cancellation retires this owner. Only a later recheck can supersede
\* an independent observation that was still current when the owner left.
VisitAndGeneration ==
    [][/\ (EndVisit \/ Cancel => current' = "none")
       /\ (Replace => independent' = "old")
       /\ (IndependentSuccess /\ independent = "open" => stage' = "healthy" /\ current' = "none")
       /\ (IndependentSuccess /\ independent = "old" => UNCHANGED <<stage, current>>)]_vars

Eligibility(t) == IF t < lastFailure + interval THEN "waiting" ELSE "due"
State == CASE stage = "healthy" -> "ready"
           [] current # "none" -> "owned"
           [] OTHER -> "waiting"
=============================================================================
