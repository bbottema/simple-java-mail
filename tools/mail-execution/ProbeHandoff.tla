---------------------------- MODULE ProbeHandoff ----------------------------

\* The earlier routes succeeded. The next check waits for the diagnostic
\* monitor, then the destination's lifecycle monitor, also used on return.
\* Retirement of an owner invalidates a path until admission. The initiator
\* A retains its own lifetime until every destination has given its answer.
CONSTANT Fault
ASSUME Fault \in {"none", "early", "stale", "missInterrupt", "missRetirement", "dropOwner",
                  "receiving", "resetting", "closing", "returning", "finishing", "loseReply", "peer", "forget",
                  "retiredPeer", "missingPeer", "partial", "wrongOwner", "earlyResult", "falseStop", "noRestore",
                  "invent", "eraseRetired", "eraseInterrupted", "skipClose"}
VARIABLES captured, memberClosedAt, phase, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, flag, remembered, peer, disposed
vars == <<captured, memberClosedAt, phase, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, flag, remembered, peer, disposed>>
BeforeEntry == {"waiting", "admitting"}
Released == phase \in {"publishing", "done"}

Init ==
    /\ disposed = FALSE
    /\ captured \in BOOLEAN /\ memberClosedAt = "none"
    /\ phase = "waiting" /\ interruptedAt = "none"
    /\ flag = FALSE /\ remembered = FALSE /\ peer = "absent"
    /\ retiredAt = "none" /\ shutdown = "open"
    /\ reply = "absent" /\ reset = "skipped"
    /\ destination = "pending" /\ result = "pending"

\* Thread interruption does not release a Java monitor or abort network I/O.
Interrupt ==
    /\ phase # "done" /\ interruptedAt = "none"
    /\ interruptedAt' = phase /\ flag' = TRUE
    /\ UNCHANGED <<captured, memberClosedAt, remembered, peer, phase, retiredAt, shutdown, reply, reset, destination, result, disposed>>

\* An earlier stage, a cluster owner or the destination can retire.
Retire ==
    /\ phase # "done" /\ retiredAt = "none"
    /\ retiredAt' = phase
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, phase, interruptedAt, shutdown, reply, reset, destination, result, disposed>>

\* The initiator can begin closing even from a peer callback. The callback
\* returns without waiting. Its shutdown request is separate from the drain.
RequestClose ==
    /\ phase # "done" /\ shutdown = "open"
    /\ shutdown' = "pending"
    /\ retiredAt' = IF retiredAt = "none" THEN phase ELSE retiredAt
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, phase, interruptedAt, reply, reset, destination, result, disposed>>

Drain ==
    /\ shutdown = "pending" /\ (Released \/ Fault = "dropOwner")
    /\ shutdown' = "closed"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, phase, interruptedAt, retiredAt, reply, reset, destination, result, disposed>>

Release ==
    /\ phase = "waiting" /\ phase' = "admitting"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, disposed>>

\* A caller can acquire the first monitor and still be blocked at tryOpenScope.
\* Each control loses just the change during the indicated wait.
Missed(at, first, second) == (at = "waiting" /\ Fault = first) \/ (at = "admitting" /\ Fault = second)

Enter ==
    /\ phase = "admitting"
    /\ IF flag /\ ~Missed(interruptedAt, "early", "missInterrupt")
       THEN /\ phase' = "finishing" /\ destination' = "interrupted"
       ELSE IF memberClosedAt # "none" \/ (retiredAt # "none" /\ ~Missed(retiredAt, "stale", "missRetirement"))
            THEN /\ phase' = "finishing" /\ destination' = "retired"
            ELSE /\ phase' = "receiving" /\ UNCHANGED destination
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reply, reset, result, disposed>>

\* The final RCPT reply, reset and close can each block independently.
Receive ==
    /\ phase = "receiving" /\ phase' = "resetting" /\ reply' = "accepted"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reset, destination, result, disposed>>

Reset ==
    /\ phase = "resetting" /\ reset' = "confirmed"
    /\ phase' = IF Fault = "skipClose" /\ memberClosedAt # "none" THEN "returning" ELSE "closing"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reply, destination, result, disposed>>

Close ==
    /\ phase = "closing" /\ phase' = "returning" /\ disposed' = TRUE
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reply, reset, destination, result>>

\* After a reply the adapter can see the interrupt, then lose the JVM flag
\* inside socket cleanup. Only the observation can survive that call.
Consume ==
    /\ phase = "closing" /\ phase' = "returning" /\ disposed' = TRUE
    /\ remembered' = (flag /\ Fault # "forget") /\ flag' = FALSE
    /\ UNCHANGED <<captured, memberClosedAt, peer, interruptedAt, retiredAt, shutdown, reply, reset, destination, result>>

Stopped == flag \/ remembered

\* Even after QUIT, returning the scope may wait to decrement the active count.
\* The report must keep the actual answer even if it cannot claim success.
Return ==
    /\ phase = "returning" /\ phase' = "finishing"
    /\ result' = IF Fault = "earlyResult" /\ ~Stopped /\ ~captured THEN "success" ELSE result
    /\ destination' = IF Stopped /\ Fault # interruptedAt THEN "interrupted" ELSE "success"
    /\ reply' = IF interruptedAt = "receiving" /\ Fault = "loseReply" THEN "absent" ELSE reply
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reset, disposed>>

\* The current relay can be a cluster member outside the next path. A
\* shared stage retiring instead is represented by Retire or RequestClose.
CloseMember ==
    /\ captured /\ memberClosedAt = "none"
    /\ phase \in BeforeEntry \cup {"receiving", "resetting", "closing", "returning"}
    /\ memberClosedAt' = phase
    /\ UNCHANGED <<captured, phase, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, flag, remembered, peer, disposed>>

\* Model the next admission separately from the reported answers. A
\* healthy peer completes if admitted. Enter covers its own two waits.
SkipPeer == flag \/ (remembered /\ Fault # "peer")
            \/ (retiredAt # "none" /\ Fault # "retiredPeer")
            \/ (memberClosedAt # "none" /\ Fault = "wrongOwner")
CheckPeer ==
    /\ phase = "finishing" /\ captured /\ phase' = "afterPeer"
    /\ peer' = IF SkipPeer THEN "skipped" ELSE "contacted"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, disposed>>

\* The final destination has returned. A still has to release its own scope,
\* even if the last route was skipped. Shutdown may drain after this release.
CanFinishWithoutPeer == ~captured \/ (Fault = "missingPeer" /\ retiredAt # "none")
Finish ==
    /\ (phase = "afterPeer" \/ (phase = "finishing" /\ CanFinishWithoutPeer))
    /\ phase' = "publishing"
    /\ UNCHANGED <<captured, memberClosedAt, flag, remembered, peer, interruptedAt, retiredAt, shutdown, reply, reset, destination, result, disposed>>

\* An interruption at A can change the overall outcome. It cannot change
\* what the last relay reported. This decision needs no live Mailer.
CompletedResult == CASE Fault = "falseStop" /\ peer = "skipped" /\ destination = "retired" -> "interrupted"
                     [] peer = "skipped" /\ Fault # "partial" -> "retired"
                     [] OTHER -> destination
ErasePeer == peer = "contacted" /\ ((Fault = "eraseRetired" /\ retiredAt # "none" /\ interruptedAt = "none")
                                     \/ (Fault = "eraseInterrupted" /\ interruptedAt # "none"))
Publish ==
    /\ phase = "publishing" /\ phase' = "done"
    /\ flag' = (flag \/ (remembered /\ Fault # "noRestore") \/ Fault = "invent")
    /\ result' = IF ~Stopped THEN CompletedResult
                 ELSE IF interruptedAt = "finishing" /\ Fault = "finishing" /\ destination = "success"
                      THEN "success" ELSE "interrupted"
    /\ peer' = IF ErasePeer THEN "skipped" ELSE peer
    /\ UNCHANGED <<captured, memberClosedAt, remembered, interruptedAt, retiredAt, shutdown, reply, reset, destination, disposed>>

Advance == Release \/ Enter \/ Receive \/ Reset \/ Close \/ Consume \/ Return \/ CheckPeer \/ Finish \/ Publish
Next == Interrupt \/ CloseMember \/ Retire \/ RequestClose \/ Advance \/ Drain \/ (phase = "done" /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Advance) /\ WF_vars(Drain)

\* A successful reset cannot stand in for disposal, even if a member is
\* already retiring. The setup model deals separately with failed disposal.
ClosedBeforeReturn == phase = "returning" => disposed
NoInterruptedProbe == interruptedAt \in BeforeEntry => phase # "receiving" /\ reply = "absent"
RetiredBeforeEntry == retiredAt \in BeforeEntry \/ memberClosedAt \in BeforeEntry
NoRetiredProbe == RetiredBeforeEntry => phase # "receiving" /\ reply = "absent"
InspectionRetained == shutdown = "closed" => Released
\* Enter can settle a denial. An admitted relay still owes its own scope
\* return before the row can settle, even with a successful RCPT and QUIT.
DestinationPending == phase \in BeforeEntry \cup {"receiving", "resetting", "closing", "returning"} =>
    destination = "pending"
WaitForRelease == phase # "done" => result = "pending"
InterruptEvidence == result = "interrupted" => interruptedAt # "none"
RestoredOnExit == phase = "done" => flag = (interruptedAt # "none")
StopPreserved == phase = "done" /\ interruptedAt # "none" =>
                    /\ result = "interrupted"
                    /\ (interruptedAt \notin {"finishing", "afterPeer", "publishing"} => destination = "interrupted")
ReplyPreserved == phase = "done" /\ interruptedAt \notin BeforeEntry /\ ~RetiredBeforeEntry =>
                     reply = "accepted" /\ reset = "confirmed"
NormalResult == phase = "done" /\ interruptedAt \in {"none", "finishing", "afterPeer", "publishing"} =>
                    /\ destination = (IF RetiredBeforeEntry THEN "retired" ELSE "success")
                    /\ (interruptedAt = "none" /\ ~captured => result = destination)
\* A skipped route still owes an answer. Closing after the visit cannot
\* revoke it. An unrelated member closing cannot suppress a healthy visit.
EveryFinding == Released => (captured <=> peer \in {"skipped", "contacted"})
AllSucceeded == phase = "done" /\ interruptedAt = "none" =>
    ((result = "success") <=> (destination = "success" /\ (~captured \/ peer = "contacted")))
BeforePeer == BeforeEntry \cup {"receiving", "resetting", "closing", "returning", "finishing"}
NoRetiredPeer == retiredAt \in BeforePeer => peer # "contacted"
NoSharedClosure == ~(retiredAt = "closing" /\ shutdown = "open" /\ destination = "success" /\ peer = "skipped" /\ result = "retired")
NoInitiatorClosure == ~(retiredAt = "closing" /\ shutdown = "pending" /\ destination = "success" /\ peer = "skipped" /\ result = "retired")
NoMemberClosure == ~(memberClosedAt = "closing" /\ destination = "success" /\ peer = "contacted" /\ result = "success")
NoEarlyMemberClosure == ~(memberClosedAt \in BeforeEntry /\ retiredAt = "none" /\ interruptedAt = "none"
                          /\ destination = "retired" /\ peer = "contacted" /\ result = "retired")
\* An interruption after the decision cannot undo a connection already made.
NoLatePeer == interruptedAt \in BeforePeer => peer # "contacted"
EligiblePeer == peer = "skipped" => interruptedAt \in BeforePeer \/ retiredAt \in BeforePeer
NoEarlierMemberClose == ~(memberClosedAt = "receiving" /\ disposed /\ peer = "contacted" /\ result = "success")
NoLateClosure == ~(phase = "done" /\ destination = "success" /\ peer = "contacted" /\ retiredAt = "afterPeer" /\ interruptedAt = "none")
NoLateStop == ~(phase = "done" /\ destination = "success" /\ peer = "contacted" /\ interruptedAt = "afterPeer" /\ retiredAt = "none")
NoLateBoth == ~(phase = "done" /\ destination = "success" /\ peer = "contacted" /\ interruptedAt = "afterPeer" /\ retiredAt = "afterPeer")
NoHealthyPeer == ~(memberClosedAt = "none" /\ interruptedAt = "none" /\ retiredAt = "none" /\ peer = "contacted")
SettledProbe == <>(phase = "done" /\ result # "pending" /\ shutdown # "pending")
NoInterruptedReply == ~(interruptedAt = "receiving" /\ reply = "accepted" /\ result = "interrupted")
NoAdmittedRetirement == ~(phase = "done" /\ retiredAt = "receiving" /\ shutdown = "open" /\ result = "success")
NoDrainBeforeReport == ~(phase = "publishing" /\ destination = "success" /\ shutdown = "closed")
==============================================================================
