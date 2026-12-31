-------------------------- MODULE RetainedPoolJoin --------------------------
EXTENDS BatchSwitch
\* Each batch needs the single place held by the other. The peer may also
\* finish first. A third borrower can then win between selection and claim.
\* Once acquired, use the actual publication and retirement rules of BatchSwitch.
CONSTANT Fault
VARIABLES peer, selected, competitor, started, incident, shared, strict, departed
\* A and B have independent policies even when they refer to one registration.
\* One new refusal can arrive on either side of selection. A departed member
\* can still have left evidence in this visit. One other member stays live.
VARIABLES seen, held, target, verdict, late, atA, atB
\* The candidate can lose its claim. Until a replacement is acquired the
\* proposed route still ends at C. Each owner samples the incident once.
samples == <<atA,atB>>
decision == <<target, verdict, late, samples>>
Policy == INSTANCE Incident WITH phase <- "overlap", permits <- "strict", answer <- "none"
facts == <<incident, shared, strict, departed, seen, held>>
Reaches(stage) == incident # "none" /\ (shared \/ incident = stage)
Blocked(stage) == Reaches(stage) /\ ~(held \subseteq Policy!Allowed(IF strict = stage \/ strict = "both" THEN "strict" ELSE "auth"))
Reject(stage) == Blocked(stage) /\ ~(departed /\ Fault = "forget")
\* Observe can run between owners, or after both while the caller has yet to read.
CanObserve == phase \in {"gap", "checkingA", "checkingB", "acquired"} \/ (phase = "ready" /\ verdict = "open")
Observe ==
    /\ started /\ CanObserve /\ verdict = "open" /\ incident = "none"
    /\ incident' \in {"A","B"} /\ Policy!Fail("auth")
    /\ UNCHANGED <<vars, peer, selected, competitor, started, shared, strict, departed, decision>>
AnotherFailure ==
    /\ started /\ phase = "gap" /\ incident # "none" /\ ~departed
    /\ Policy!Fail("outage")
    /\ UNCHANGED <<vars, peer, selected, competitor, started, incident, shared, strict, departed, decision>>
Depart ==
    /\ started /\ phase = "gap" /\ incident # "none" /\ ~departed
    /\ departed' = TRUE
    /\ UNCHANGED <<vars, peer, selected, competitor, started, shared, strict, incident, seen, held, decision>>
route == <<peer, selected, competitor, facts, decision>>
allVars == <<vars, route, started>>
Initial == /\ incident = "none" /\ shared \in BOOLEAN /\ strict \in {"A","B","both"} /\ departed = FALSE
           /\ target = "C" /\ verdict = "open" /\ late = FALSE
           /\ atA = "unchecked" /\ atB = "unchecked"
           /\ seen = <<>> /\ held = {}
           /\ Init /\ peer = "holding" /\ selected = FALSE /\ competitor = FALSE /\ started = FALSE
Free == peer = "finished" /\ ~competitor
Select ==
    /\ started /\ UNCHANGED started
    /\ phase = "gap" /\ ~selected /\ Free /\ selected' = TRUE
    \* A and B sharing a cluster cannot generate a second visit to that cluster.
    /\ target' \in (IF shared \/ Blocked("A") THEN {"A"} ELSE {"A","B"})
    /\ UNCHANGED <<vars, peer, competitor, facts, verdict, late, samples>>
Lose ==
    /\ started /\ UNCHANGED started
    /\ phase = "gap" /\ selected /\ Free /\ competitor' = TRUE
    /\ UNCHANGED <<vars, peer, selected, facts, decision>>
Keep ==
    /\ started /\ phase = "gap" /\ ~Free /\ Fault # "wait" /\ (~selected \/ Fault # "peek")
    /\ phase' = "checkingA" /\ target' = "C"
    /\ UNCHANGED <<published, stop, drained, returned, reads, result, borrower,
                   peer, selected, competitor, started, facts, verdict, late, samples>>
CheckA ==
    /\ phase = "checkingA" /\ atA' = incident
    /\ phase' = IF Reject("A") THEN "ending" ELSE "checkingB"
    /\ result' = IF Reject("A") THEN "refused" ELSE result
    /\ UNCHANGED <<published, stop, drained, returned, reads, borrower,
                   peer, selected, competitor, started, facts, target, verdict, late, atB>>
\* The faulty variants either consult A again after its decision or
\* consult stale evidence from before B's check.
DenyAtB ==
    \/ Fault = "revisit" /\ strict = "both" /\ ~shared /\ Blocked("A")
    \/ Reject("B") /\ Fault # "first" /\ ~(shared /\ Fault = "merge")
       /\ ~(Fault = "earlyB" /\ strict = "both" /\ ~shared /\ atA = "none")
CheckB ==
    /\ phase = "checkingB" /\ atB' = incident
    /\ phase' = IF DenyAtB \/ Fault = "truncate" THEN "ending" ELSE "ready"
    /\ result' = IF DenyAtB THEN "refused" ELSE result
    /\ UNCHANGED <<published, stop, drained, returned, reads, borrower,
                   peer, selected, competitor, started, facts, target, verdict, late, atA>>
\* A peer following the same policy can use its own working lease.
PeerFinishes ==
    /\ started /\ UNCHANGED started
    /\ peer = "holding" /\ (Fault # "wait" \/ phase = "done")
    /\ peer' = "finished" /\ UNCHANGED <<vars, selected, competitor, facts, decision>>
BorrowPreferred == started /\ UNCHANGED started /\ phase = "gap" /\ selected /\ (Free \/ Fault = "taken") /\ Acquire /\ UNCHANGED route
\* Only a proposed B still bypasses A. Capture the verdict before the
\* transfer. A later observation cannot change the approved handoff.
CheckRoute ==
    /\ phase = "acquired" /\ verdict = "open"
    /\ atA' = IF target = "B" /\ stop = "none" THEN incident ELSE "unchecked"
    /\ LET blocked == IF Fault = "old" THEN Blocked("A") \/ Blocked("B")
                      ELSE target = "B" /\ Blocked("A") /\ Fault # "skip"
       IN verdict' = IF stop # "none" THEN "stopped" ELSE IF blocked THEN "denied" ELSE "allowed"
    /\ UNCHANGED <<vars,peer,selected,competitor,started,facts,target,late,atB>>
Discard ==
    /\ verdict \in {"denied","stopped"} /\ phase = "acquired"
    /\ phase' = "ending" /\ result' = IF verdict = "denied" THEN "refused" ELSE stop
    /\ returned' = CASE Fault = "leak" -> <<>>
                     [] Fault = "double" -> <<target,target>>
                     [] OTHER -> <<target>>
    /\ UNCHANGED <<published, stop, drained, reads, borrower, route, started>>
Adopt ==
    /\ verdict = "allowed" /\ PublishTo(target)
    /\ UNCHANGED <<route, started>>
\* Another send reports A's authentication failure during C's release.
\* It belongs to the next decision. Keep this fact separate from the
\* evidence used to authorize the current handoff.
DuringRelease ==
    /\ incident = "none" /\ strict = "A"
    /\ phase = "retiring" /\ published = "B" /\ ~late /\ late' = TRUE
    /\ UNCHANGED <<vars,peer,selected,competitor,started,facts,target,verdict,samples>>
Complete ==
    /\ started /\ UNCHANGED started
    /\ (Release \/ Settle(TRUE) \/ Settle(FALSE) \/ Finish
        \/ IF late /\ Fault = "reopen"
           THEN /\ phase = "ready" /\ phase' = "ending" /\ result' = "refused"
                /\ UNCHANGED <<published, stop, drained, returned, reads, borrower>>
           ELSE CheckNext)
    /\ UNCHANGED route
Cancel == started /\ UNCHANGED started /\ Stop("cancelled") /\ UNCHANGED route
Start == ~started /\ started' = TRUE /\ UNCHANGED <<vars, route>>
Step == CheckA \/ CheckB \/ CheckRoute \/ Discard \/ Adopt \/ DuringRelease
        \/ Observe \/ AnotherFailure \/ Depart \/ Start \/ Select \/ Lose \/ Keep \/ PeerFinishes \/ BorrowPreferred \/ Complete \/ Cancel

Run == Initial /\ [][Step]_allVars /\ WF_allVars(Step)
BothFinish == <>(phase = "done" /\ peer = "finished")
ExpectedReturns ==
    CASE verdict \in {"denied","stopped"} -> <<target,"C">>
      [] verdict = "allowed" -> <<"C",target>>
      [] OTHER -> <<"C">>
ReleasedOnce == phase = "done" => returned = ExpectedReturns
\* Independent expectation. An auth refusal visible to the strict owner
\* requires a stop. A single shared registration can answer to both owners.
Forbids(owner, sample) ==
    strict \in {owner, "both"} /\ sample \in {"A","B"} /\ (shared \/ sample = owner)
Forbidden == Forbids("A", atA) \/ Forbids("B", atB)
PrefixChecked ==
    /\ (verdict = "allowed" => ~Forbidden /\ (atA # "unchecked" <=> target = "B") /\ atB = "unchecked")
    /\ (verdict = "denied" => Forbidden)
    /\ (phase = "done" /\ verdict = "open" =>
          /\ target = "C" /\ atA # "unchecked"
          /\ (atB = "unchecked" <=> Forbids("A", atA)))
    /\ (phase = "done" /\ Forbidden => published = "C" /\ reads = 1 /\ result = "refused")
RemainderSent == phase = "done" /\ stop = "none" /\ result # "cleanup" /\ ~Forbidden
                => reads = 2 /\ result = "accepted"
\* Both owners require a stop for an authentication refusal. Only the owner
\* receiving the new evidence changes between these two busy-pool witnesses.
BetweenChecks(owner) == target = "C" /\ phase = "done" /\ peer = "holding" /\ ~shared
                        /\ strict = "both" /\ atA = "none" /\ atB = owner
NoLatePrimary == ~(BetweenChecks("A") /\ reads = 2 /\ result = "accepted")
NoTimelyMiddle == ~(BetweenChecks("B") /\ reads = 1 /\ result = "refused")
NoAfterBoth == ~(phase = "done" /\ target = "C" /\ atB = "none" /\ strict = "both"
                 /\ incident = "B" /\ ~shared /\ reads = 2)
Settlement == result \o "/" \o returned[1] \o returned[2]
NoMiddle == ~(phase = "done" /\ published = "B" /\ reads = 2)
NoLate == ~(phase = "done" /\ late /\ reads = 2)
NoDiscard == ~(phase = "done" /\ verdict = "denied" /\ returned = <<"B","C">>)
Destination == IF phase = "done" THEN published \o (IF reads = 2 THEN "/two" ELSE "/one") ELSE published
NoLostPlace == ~(phase = "done" /\ competitor /\ reads = 2)
NoReturnToPrimary == ~(phase = "done" /\ published = "A" /\ reads = 2)
\* Winning selection cannot override a competing borrow. A stop before
\* the next read cannot produce a second acceptance.
ClaimAvailable == phase = "acquired" => selected /\ peer = "finished" /\ ~competitor
\* Keeping C leaves the verdict open. A stop after both owners permit
\* that route cannot become a refusal, even if a later incident arrives.
RetainedCancellation ==
    phase \in {"ending","done"} /\ verdict = "open" /\ stop = "cancelled" /\ ~Forbidden
    => reads = 1 /\ result = "cancelled"
NoLateAcceptance == phase = "done" /\ stop # "none" => result # "accepted"
=============================================================================
