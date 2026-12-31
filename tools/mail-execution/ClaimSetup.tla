------------------------------- MODULE ClaimSetup -------------------------------
EXTENDS Naturals
\* One pool place, possibly held by a different borrower. Follow the claim
\* from lock acquisition through observation, handoff and a subsequent claim.
CONSTANT Fault
VARIABLES phase, cause, full, attempt, outcome, disposal, next, decided, cleared
vars == <<phase, cause, full, attempt, outcome, disposal, next, decided, cleared>>
Init == /\ phase = "lock" /\ cause = "none" /\ full \in BOOLEAN
        /\ attempt = "none" /\ outcome = "pending" /\ disposal = 0
        /\ next = FALSE /\ decided = FALSE /\ cleared = FALSE
Stop ==
    /\ phase \in {"lock","predicate","observer","provider"} /\ cause = "none"
    /\ cause' \in {"cancel","timeout","interrupt"}
    /\ UNCHANGED <<phase,full,attempt,outcome,disposal,next,decided,cleared>>
Reserve ==
    /\ phase \in {"lock","predicate"}
    /\ LET stopped == cause # "none" /\ Fault # phase
       IN /\ phase' = IF stopped \/ full THEN "finished" ELSE "observer"
          /\ decided' = (~stopped /\ cause # "none")
          /\ full' = ((full /\ Fault # "releaseOther") \/ ~stopped)
          /\ outcome' = IF stopped THEN cause ELSE IF full THEN "busy" ELSE outcome
    /\ UNCHANGED <<cause, attempt, disposal, next, cleared>>
Match ==
    /\ phase = "lock" /\ ~full /\ cause = "none" /\ phase' = "predicate"
    /\ UNCHANGED <<cause,full,attempt,outcome,disposal,next,decided,cleared>>
Enter ==
    /\ phase = "observer"
    /\ LET stopped == cause # "none" /\ Fault # "observer"
       IN /\ phase' = IF stopped THEN "notify" ELSE "provider"
          /\ decided' = (decided \/ (~stopped /\ cause # "none"))
    /\ UNCHANGED <<cause, full, attempt, outcome, disposal, next, cleared>>
Finish ==
    /\ phase = "provider" /\ phase' = "notify"
    /\ UNCHANGED <<cause,full,attempt,outcome,disposal,next,decided,cleared>>
\* The callback can consume the thread flag. The decision must survive.
Notify ==
    /\ phase = "notify" /\ phase' = "pickup"
    /\ attempt' = IF cause # "none" THEN "abandoned" ELSE "connected"
    /\ cleared' \in (IF cause = "interrupt" THEN BOOLEAN ELSE {FALSE})
    /\ UNCHANGED <<cause,full,outcome,disposal,next,decided>>
\* A failed claim can publish room before disposal settles. The later
\* claim in this model is a sequential call after this one returns.
Pickup ==
    /\ phase = "pickup"
    /\ LET lost == Fault = "clear" /\ cleared
           give == attempt = "connected" \/ lost
       IN /\ phase' = IF give THEN "finished" ELSE "disposing"
          /\ outcome' = IF give THEN "lease" ELSE cause
          /\ full' \in IF give THEN {full} ELSE BOOLEAN
    /\ UNCHANGED <<cause,attempt,disposal,next,decided,cleared>>
Dispose ==
    /\ phase = "disposing" /\ phase' = "finished"
    /\ disposal' = 1 /\ full' = FALSE
    /\ UNCHANGED <<cause,attempt,outcome,next,decided,cleared>>
\* Only a previous holder or a successful claimant can return a lease.
Return ==
    /\ phase = "finished" /\ full /\ ~next /\ full' = FALSE
    /\ UNCHANGED <<phase,cause,attempt,outcome,disposal,next,decided,cleared>>
BorrowAgain ==
    /\ phase = "finished" /\ ~next /\ (~full \/ Fault = "busy")
    /\ next' = TRUE /\ full' = TRUE /\ phase' = "borrowed"
    /\ UNCHANGED <<cause,attempt,outcome,disposal,decided,cleared>>
Work == Reserve \/ Match \/ Enter \/ Finish \/ Notify \/ Pickup \/ Dispose \/ Return \/ BorrowAgain
Run == Init /\ [][Work \/ Stop]_vars /\ WF_vars(Work)
StopHonored == ~decided /\ (outcome # "pending" /\ cause # "none" => outcome = cause)
SettledOnce == phase \in {"finished","borrowed"} =>
    /\ (outcome = "lease" <=> attempt = "connected")
    /\ disposal = (IF attempt = "abandoned" THEN 1 ELSE 0)
RoomBeforePickup == [][(~next /\ next') => ~full /\ (attempt = "abandoned" => disposal = 1)]_vars
AvailableAgain == <>(next /\ phase = "borrowed" /\ full)
NoStoppedSetup == ~(next /\ attempt = "abandoned" /\ cause = "timeout")
NoClearedStop == ~(next /\ cleared /\ outcome = "interrupt" /\ disposal = 1)
\* A blocked claimant does not own the other borrower's place. A healthy
\* setup and an abandoned reservation each have their own handback.
ClaimOwnership == [][
    /\ (phase \in {"lock","predicate"} /\ phase' = "finished" =>
        /\ full' = full
        /\ outcome' = IF cause # "none" THEN cause ELSE "busy")
    /\ (phase # phase' /\ phase' = "observer" => ~full)
    /\ (phase # phase' /\ phase' \in {"observer","provider"} => cause = "none" /\ full')
    /\ (full /\ ~full' => phase = "finished" \/ attempt' = "abandoned")
    /\ (phase = "disposing" /\ phase' = "finished" => ~full')
    /\ (phase = "notify" /\ phase' = "pickup" => (attempt' = "connected" <=> cause = "none"))]_vars
=============================================================================
