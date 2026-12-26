----------------------- MODULE TerminalPublication -----------------------
EXTENDS ProviderEvidence
\* After ID assignment each reached send owes one outcome, even if optional
\* metadata is unavailable. The receipt belongs to the provider invocation.
VARIABLE published
allVars == <<evidenceVars, published>>
Begin == EvidenceInit /\ published = "pending"
Start == Enter /\ UNCHANGED published
Foreign == BeforeEntry("foreign") /\ UNCHANGED published
Receive(code) == Reply(code) /\ UNCHANGED published
Cleanup(clean) == Release(clean) /\ UNCHANGED published
Report(failed) ==
    /\ phase = "done" /\ published = "pending"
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
=============================================================================
