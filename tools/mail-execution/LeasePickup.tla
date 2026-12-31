----------------------------- MODULE LeasePickup -----------------------------
EXTENDS ProviderEvidence
\* One successful checkout, one provider and one next borrower. The stop
\* may race handoff or a positive response. No retries or network behavior.
CONSTANT Defect
ASSUME Defect \in {"none", "lateRead", "rawAbort"}

VARIABLES outcomes, discard, borrower, step, stopAt, physical, tracked, fenced
L == INSTANCE LeaseHealth
lease == <<outcomes, discard, borrower>>
aux == <<step, stopAt, physical, tracked, fenced>>
all == <<evidenceVars, lease, aux>>
aborted == stopAt # "none"
BoundAbort == Defect # "rawAbort"
Snapshot == Defect # "lateRead"
Init ==
   /\ EvidenceInit /\ L!Init
   /\ step = "claimed" /\ stopAt = "none" /\ physical = "held" /\ tracked = TRUE /\ fenced = FALSE
\* The first stop registration belongs to the opening operation. A pinned
\* send binds a new registration to the same lease. Either may fire before
\* its caller resumes. Disposal must not erase the handles at pickup.
Stop ==
   /\ ~aborted /\ ~fenced
   /\ step \in {"claimed","copied","entered","received"}
   /\ stopAt' = step
   /\ physical' = IF step \in {"claimed","copied"} \/ BoundAbort THEN "disposing" ELSE physical
   /\ UNCHANGED <<evidenceVars, lease, step, tracked, fenced>>
Dispose ==
   /\ physical = "disposing" /\ physical' = "gone"
   /\ UNCHANGED <<evidenceVars, lease, step, tracked, fenced, stopAt>>
ReadObject ==
   /\ step = "claimed"
   /\ step' = IF physical = "gone" /\ ~Snapshot THEN "readFailed" ELSE "copied"
   /\ UNCHANGED <<evidenceVars, lease, tracked, physical, stopAt, fenced>>
CancelBeforeEntry ==
   /\ step = "copied" /\ aborted /\ BeforeEntry("cancel") /\ step' = "unwind"
   /\ fenced' = TRUE
   /\ UNCHANGED <<lease, physical, tracked, stopAt>>
Send ==
   /\ step = "copied" /\ ~aborted /\ Enter /\ step' = "entered"
   /\ UNCHANGED <<lease, physical, tracked, stopAt, fenced>>
Accept ==
   /\ step = "entered" /\ Reply("ACCEPTED") /\ step' = "received"
   /\ UNCHANGED <<lease, physical, tracked, stopAt, fenced>>
Finish ==
   /\ step = "received" /\ Release(TRUE) /\ L!Send("success") /\ step' = "unwind"
   /\ fenced' = TRUE /\ UNCHANGED <<physical, tracked, stopAt>>
Return ==
   /\ step = "unwind" /\ physical # "disposing" /\ step' = "released"
   /\ physical' = IF physical = "gone" THEN "gone" ELSE "idle"
   /\ tracked' = FALSE /\ UNCHANGED <<evidenceVars, lease, stopAt, fenced>>
Borrow ==
   /\ step = "released" /\ step' = "finished"
   /\ IF physical = "idle" THEN L!Borrow
      ELSE /\ borrower' = "fresh" /\ UNCHANGED <<outcomes,discard>>
   /\ UNCHANGED <<evidenceVars, physical, tracked, stopAt, fenced>>
Next == Stop \/ Dispose \/ ReadObject \/ CancelBeforeEntry \/ Send \/ Accept \/ Finish \/ Return \/ Borrow
Spec == Init /\ [][Next]_all /\ WF_all(Next)
\* Return includes the disposal join. Merely removing the tracking entry
\* does not mean the caller may proceed.
HeldUntilReturned == step # "readFailed" /\ (tracked <=> step \notin {"released","finished"})
NeverBorrowAborted == borrower = "same" => ~aborted
NoNeedlessDiscard == borrower = "fresh" => aborted
AcceptedOnce == step = "finished" /\ calls = 1 => receipt = "ACCEPTED" /\ outcome = "success"
NoLoss == <>(step = "finished" /\ ~tracked /\ fenced)
NoAcceptedAbortWitness == ~(stopAt = "received" /\ borrower = "fresh" /\ receipt = "ACCEPTED")
NoHealthyWitness == ~(borrower = "same" /\ ~aborted /\ receipt = "ACCEPTED")
NoPickupWitness == [][~(step = "claimed" /\ physical = "gone" /\ step' = "copied")]_all
EarlyStop == stopAt \in {"claimed","copied"} =>
    /\ calls = 0
    /\ (step \in {"unwind","released","finished"} => outcome = "cancelled" /\ receipt = "none")
DisposalSettled == step \in {"released","finished"} => physical \in {"idle","gone"}
\* This checkout can reach the provider once. A stop before submission
\* leaves it untouched. The handback itself cannot certify disposal.
SubmissionCount == calls = IF step \in {"claimed","copied"} \/ stopAt \in {"claimed","copied"} THEN 0 ELSE 1
DispositionObserved == [][(step = "unwind" /\ step' = "released") =>
       physical = IF stopAt = "none" THEN "held" ELSE "gone"]_all
=============================================================================
