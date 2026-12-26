-------------------------- MODULE AttemptCleanup --------------------------
EXTENDS ProviderEvidence
\* Limit this projection to the two provider replies that make the
\* distinction observable. A refusal could retry. Acceptance never can.
VARIABLES stage, recordingFailed, releaseFailed, released
allVars == <<evidenceVars, stage, recordingFailed, releaseFailed, released>>
Begin ==
    /\ EvidenceInit /\ stage = "entry" /\ recordingFailed = FALSE /\ releaseFailed = FALSE /\ released = 0

Submit ==
    /\ stage = "entry" /\ Enter /\ stage' = "reply"
    /\ UNCHANGED <<recordingFailed, releaseFailed, released>>
Receive(code) ==
    /\ stage = "reply" /\ Reply(code) /\ stage' = "record"
    /\ UNCHANGED <<recordingFailed, releaseFailed, released>>
Record(failed) ==
    /\ stage = "record" /\ recordingFailed' = failed
    /\ stage' = IF failed /\ Variant = "skip" THEN "settle" ELSE "transport"
    /\ UNCHANGED <<evidenceVars, releaseFailed, released>>
Retire(resource, next, failed) ==
    /\ stage = resource /\ stage' = next /\ releaseFailed' = (releaseFailed \/ failed)
    /\ released' = released + 1
    /\ UNCHANGED <<evidenceVars, recordingFailed>>
Settle ==
    /\ stage = "settle" /\ stage' = "finished"
    /\ IF recordingFailed /\ Variant = "veto"
       THEN /\ phase' = "done" /\ outcome' = IF receipt = "451" THEN "failure" ELSE "recording"
            /\ UNCHANGED <<calls, receipt, limited>>
       ELSE Release(~releaseFailed)
    /\ UNCHANGED <<recordingFailed, releaseFailed, released>>
Next ==
    \/ Submit \/ Receive("451") \/ Receive("ACCEPTED") \/ Settle
    \/ \E failed \in BOOLEAN :
        \/ Record(failed)
        \/ Retire("transport", "allowance", failed)
        \/ Retire("allowance", "settle", failed)
    \/ stage = "finished" /\ UNCHANGED allVars
Run == Begin /\ [][Next]_allVars
BothReleases == stage \in {"settle", "finished"} => released = 2
ReplayAuthorized == stage = "finished" /\ phase = "lookup"
                    => receipt = "451" /\ ~releaseFailed
RefusalPrimary == stage = "finished" /\ receipt = "451" /\ releaseFailed
                 => outcome = "failure"
HistoryIndependent == stage = "finished" =>
    IF receipt = "451" THEN (phase = "lookup" <=> ~releaseFailed)
    ELSE outcome = (IF releaseFailed THEN "cleanup" ELSE "success")
Decision == IF phase = "lookup" THEN "retry" ELSE outcome
=========================================================================
