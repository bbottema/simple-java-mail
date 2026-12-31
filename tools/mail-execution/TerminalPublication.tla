----------------------- MODULE TerminalPublication -----------------------
EXTENDS ProviderEvidence
\* After ID assignment each reached send owes one outcome, even if optional
\* metadata is unavailable. The receipt belongs to the provider invocation.
VARIABLES published, reports
allVars == <<evidenceVars, published, reports>>
Begin == EvidenceInit /\ published = "pending" /\ reports = 0
Start == Enter /\ UNCHANGED <<published, reports>>
Foreign == BeforeEntry("foreign") /\ UNCHANGED <<published, reports>>
Receive(code) == Reply(code) /\ UNCHANGED <<published, reports>>
Cleanup(clean) == Release(clean) /\ UNCHANGED <<published, reports>>
Report(failed) ==
    /\ phase = "done" /\ (published = "pending" \/ Variant = "twice")
    /\ reports' = reports + 1
    /\ published' = IF failed /\ Variant = "lose" /\ outcome = "cleanup" THEN "missing" ELSE Result
    /\ UNCHANGED evidenceVars
Advance ==
    \/ Start \/ Foreign
    \/ \E code \in {"451","ACCEPTED","PARTIALLY_ACCEPTED","UNKNOWN"} : Receive(code)
    \/ \E flag \in BOOLEAN : Cleanup(flag) \/ Report(flag)
    \/ published # "pending" /\ UNCHANGED allVars
Run == Begin /\ [][Advance]_allVars /\ WF_allVars(Advance)
KnownResult == published # "pending" => phase = "done" /\ published = Result
EventuallyReported == <>(published # "pending")

\* A duplicate publication of exactly the same facts looks like stuttering
\* unless the obligation is counted independently of the payload.
OnePublication == reports = (IF published = "pending" THEN 0 ELSE 1)
\* Check the change of evidence itself. A later report can agree with
\* an already incorrect result if lookup discarded the previous refusal.
LookupKeepsEvidence == [][(phase = "lookup" /\ phase' = "done") =>
    UNCHANGED <<calls, receipt>> /\ outcome' = "failure"]_allVars
DecisionFinal == [][phase = "done" => UNCHANGED evidenceVars]_allVars
==============================================================================
