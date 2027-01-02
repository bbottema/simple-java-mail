------------------------------ MODULE PinRoute ------------------------------
EXTENDS Naturals
CONSTANT Fault
\* A second socket can replace a certificate refusal with an outage. A provider with
\* that behavior must be refused at construction. Each run has one primary and one
\* healthy alternative, and one caller who may or may not allow certificate failover.
VARIABLES phase, risky, allow, first, reported, disposed, visit, selected, received
vars == <<phase, risky, allow, first, reported, disposed, visit, selected, received>>

Init ==
    /\ selected = FALSE /\ received = "none"
    /\ phase = "new" /\ risky = FALSE /\ allow = FALSE
    /\ first = "none" /\ reported = "none" /\ disposed = FALSE /\ visit = "none"

Build(retry, permit) ==
    /\ phase = "new" /\ risky' = retry /\ selected' = permit
    /\ allow' = (permit /\ ~(Fault = "changePolicy" /\ ~retry))
    /\ phase' = IF retry /\ Fault # "acceptRetry" THEN "rejected" ELSE "ready"
    /\ UNCHANGED <<first, reported, disposed, visit, received>>

Observe(verdict) ==
    /\ phase = "ready" /\ phase' = "closing" /\ received' = verdict
    /\ first' = IF Fault = "replaceInput" /\ allow /\ verdict = "unknown" THEN "outage" ELSE verdict
    /\ reported' = IF Fault = "erase" /\ verdict = "key" THEN "outage" ELSE first'
    /\ UNCHANGED <<risky, allow, disposed, visit, selected>>

Dispose ==
    /\ phase = "closing" /\ phase' = "deciding" /\ disposed' = TRUE
    /\ IF Fault = "rewrite" /\ allow /\ first = "unknown"
       THEN first' = "outage" /\ reported' = "outage" ELSE UNCHANGED <<first, reported>>
    /\ UNCHANGED <<risky, allow, visit, selected, received>>

Decide ==
    /\ (phase = "deciding" \/ (phase = "closing" /\ Fault = "early"))
    /\ phase' = "finished"
    /\ visit' = IF Fault = "noAnswer" /\ reported = "outage" /\ allow THEN "none"
                ELSE IF Fault = "unknown" /\ reported = "unknown" THEN "B"
                ELSE IF (reported = "outage" /\ Fault # "block")
                    \/ (reported = "key" /\ (allow \/ Fault = "permit"))
                THEN "B" ELSE "stop"
    /\ UNCHANGED <<risky, allow, first, reported, disposed, selected, received>>

Next == (\E retry, permit \in BOOLEAN : Build(retry, permit))
        \/ (\E verdict \in {"key", "outage", "unknown"} : Observe(verdict))
        \/ Dispose \/ Decide \/ (phase \in {"rejected", "finished"} /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Next)

Preflight == phase # "new" => (risky <=> phase = "rejected")
\* Remember what the caller and provider supplied independently of the two fields used for routing.
PolicySelection == allow = selected
ReceivedVerdict == phase = "closing" => first = received
KeepVerdict == [][(phase \in {"closing","deciding"}) => UNCHANGED <<received, selected, allow, first, reported>>]_vars
NoUnknownStop == ~(received = "unknown" /\ allow /\ visit = "stop")
NoStrictUnknownStop == ~(received = "unknown" /\ ~allow /\ visit = "stop")
OriginalEvidence == reported = first
Returned == visit # "none" => disposed
KeyPermission == visit = "B" => first = "outage" \/ (first = "key" /\ allow)
Available == visit = "stop" => first = "unknown" \/ (first = "key" /\ ~allow)
Answered == (phase = "finished") <=> (visit \in {"B", "stop"})
DecisionMatches == phase = "finished" =>
    CASE first = "outage" -> visit = "B"
      [] first = "key" -> visit = (IF allow THEN "B" ELSE "stop")
      [] OTHER -> visit = "stop"
NoPermittedOutage == ~(first = "outage" /\ allow /\ visit = "B")
DisposalState == IF disposed THEN "returned" ELSE "pending"
Terminates == <>(phase \in {"rejected", "finished"})
NoAuthorizedKey == ~(visit = "B" /\ first = "key")
NoStrictStop == ~(visit = "stop" /\ first = "key" /\ ~allow)
NoOutage == ~(visit = "B" /\ first = "outage")
=============================================================================
