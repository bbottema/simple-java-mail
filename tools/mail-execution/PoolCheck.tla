-------------------------- MODULE PoolCheck --------------------------
\* One listener and one competing reservation. A shared lookup sees
\* availability. The final check happens with a real place held.
CONSTANT Variant
VARIABLE lookup
poolVars == <<lookup>>
Inspect == lookup.phase \in {"reading","rechecking"}
PoolInit == lookup = [phase |-> "reading", changed |-> FALSE, woken |-> FALSE, holder |-> "free",
                      expired |-> FALSE, answer |-> "pending", notified |-> FALSE]

Signal ==
    /\ lookup.phase \notin {"done","expired","empty"}
    /\ lookup' = IF Inspect THEN [lookup EXCEPT !.changed = TRUE]
                 ELSE [lookup EXCEPT !.phase = "reading", !.answer = "pending"]

\* A queue wake carries fresh demand. A pool change only invalidates a reading.
Wake ==
    /\ lookup.phase # "done"
    /\ lookup' = IF Inspect THEN [lookup EXCEPT !.woken = TRUE]
                 ELSE [lookup EXCEPT !.phase = "reading", !.answer = "pending"]

Expire ==
    /\ lookup.phase = "rechecking" /\ lookup.holder = "grant"
    /\ lookup' = [lookup EXCEPT !.expired = TRUE, !.holder = "free"]

Claim ==
    /\ lookup.holder = "free"
    /\ lookup' = [lookup EXCEPT !.holder = "successor"]

Release ==
    /\ lookup.holder = "successor"
    /\ lookup' = [lookup EXCEPT !.holder = "free"]

\* A full final check leaves the source interested even after expiry.
\* A failed check waits for a new pool reading or explicit application wake.
AfterAnswer(result) ==
    LET again == lookup.woken \/ (lookup.changed /\ Variant # "drop")
        newWork == lookup.woken /\ Variant # "lostWake"
        poolOnly == lookup.changed /\ Variant = "signalOnly"
        rechecking == lookup.phase = "rechecking"
    IN IF result = "room"
       THEN IF ~rechecking THEN "rechecking"
            ELSE IF ~lookup.expired THEN "done"
            ELSE IF newWork \/ poolOnly THEN "reading" ELSE "expired"
       ELSE IF again \/ (rechecking /\ (result = "full" \/ Variant = "retryFailed"))
            THEN "reading" ELSE "wait"

Answer(result) ==
    /\ Inspect
    /\ lookup.phase = "reading" => lookup.holder = "free"
    /\ LET state == AfterAnswer(result)
           place == CASE state = "rechecking" -> "grant"
                      [] lookup.holder = "grant" -> "free"
                      [] OTHER -> IF Variant = "releaseOther" THEN "free" ELSE lookup.holder
       IN lookup' = [lookup EXCEPT !.phase = state, !.woken = FALSE, !.changed = FALSE, !.expired = FALSE,
                      !.holder = place, !.answer = result, !.notified = state = "done"]

\* The observed callback returned WAIT_FOR_WORK before the next inspection.
Empty ==
    /\ lookup.phase = "done"
    /\ lookup' = [lookup EXCEPT !.phase = "empty", !.notified = FALSE]

PoolNext == Wake \/ Signal \/ Expire \/ Claim \/ Release \/ Empty
            \/ (\E result \in {"room","full","failed"} : Answer(result))
Pool == PoolInit /\ [][PoolNext]_poolVars

GrantOwnership == (lookup.holder = "grant") <=> (lookup.phase = "rechecking" /\ ~lookup.expired)
RefreshAfterChange == [][(Inspect /\ (lookup.changed \/ lookup.woken) /\ (Answer("full") \/ Answer("failed")))
                          => lookup'.phase = "reading"]_poolVars
EnterWithValidPlace == [][(~lookup.notified /\ lookup'.notified)
    => (lookup.phase = "rechecking" /\ ~lookup.expired /\ lookup'.answer = "room")]_poolVars
WakeSurvivesExpiry == [][(lookup.expired /\ lookup.woken /\ Answer("room"))
    => lookup'.phase = "reading"]_poolVars
ExpiryParksWithoutWake == [][(lookup.expired /\ ~lookup.woken /\ Answer("room"))
    => lookup'.phase = "expired"]_poolVars
FailedCheckNeedsSignal == [][(lookup.phase = "rechecking" /\ ~lookup.woken /\ ~lookup.changed /\ Answer("failed"))
    => lookup'.phase = "wait"]_poolVars
FullRetainsDemand == [][(lookup.phase = "rechecking" /\ Answer("full"))
    => lookup'.phase = "reading"]_poolVars
\* Losing the wake or refusing every check would leave the conditional
\* entry rules true without the caller ever seeing a valid grant.
InspectionInputs == Inspect =>
    /\ ENABLED (Wake /\ lookup'.woken)
    /\ ENABLED (Signal /\ lookup'.changed)
    /\ (lookup.phase = "rechecking" \/ lookup.holder = "free") =>
        \A result \in {"room", "full", "failed"} : ENABLED Answer(result)
ValidEntry == [][Answer("room") =>
    /\ (lookup.phase = "reading" => lookup'.phase = "rechecking")
    /\ (lookup.phase = "rechecking" /\ ~lookup.expired => lookup'.notified)]_poolVars
SuccessorKeepsPlace == [][(lookup.holder = "successor" /\ ~Release)
    => lookup'.holder = "successor"]_poolVars
NoPoolWitness == ~(lookup.phase = "rechecking" /\ lookup.changed /\ lookup.expired)
=============================================================================
