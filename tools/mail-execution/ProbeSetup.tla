----------------------------- MODULE ProbeSetup -----------------------------
\* One admitted setup call and the next SJM action. A proxy login, a pending
\* SMTP reply and a trust callback can all hand control back to the caller.
\* The provider may replace a socket within the call. Only new SJM work counts
\* as a further request. ProbeHandoff covers the later lifecycle releases.
CONSTANT Fault
ASSUME Fault \in {"none", "continue", "nested", "drop", "blame", "erase",
                  "leak", "raw", "pretend", "block", "visit", "repeat", "falseRelease", "eraseCleanup"}
VARIABLES phase, response, owner, signal, flag, observed, reply, requested,
          withheld, disposal, peer, result, secondary, replaced
vars == <<phase, response, owner, signal, flag, observed, reply, requested,
          withheld, disposal, peer, result, secondary, replaced>>

Init ==
    /\ phase = "pending" /\ replaced = FALSE
    /\ response \in {"positive", "refused", "malformed", "throw"}
    /\ owner \in {"raw", "wrapper"}
    /\ signal = "none" /\ flag = FALSE /\ observed = FALSE
    /\ reply = "absent" /\ requested = FALSE /\ withheld = FALSE
    /\ disposal = [seen |-> "pending", by |-> "none", outcome |-> "notCalled", released |-> FALSE]
    /\ peer = "waiting" /\ result = "pending" /\ secondary = FALSE

\* A provider with explicit fallback can replace the socket during the
\* same call, even after the signal. This grants no new SJM permission.
Replace ==
    /\ phase = "pending" /\ ~replaced /\ replaced' = TRUE
    /\ UNCHANGED <<phase, response, owner, signal, flag, observed, reply, requested, withheld, disposal, peer, result, secondary>>

Interrupt ==
    /\ phase \in {"pending", "nested", "next", "cleanup", "decide"}
    /\ signal = "none" /\ signal' = phase /\ flag' = TRUE
    /\ UNCHANGED <<phase, response, owner, observed, reply, requested, withheld, disposal, peer, result, secondary, replaced>>

\* Angus can invoke close before the read returns. Its writer may consume
\* the flag before the outer observation. Keep cleanup distinct from new work.
Reenter ==
    /\ phase = "pending" /\ response = "malformed"
    /\ phase' = "nested"
    /\ observed' = (flag /\ Fault # "nested")
    /\ flag' \in {FALSE, flag}
    /\ UNCHANGED <<response, owner, signal, reply, requested, withheld, disposal, peer, result, secondary, replaced>>

Return ==
    /\ ((phase = "pending" /\ response # "malformed") \/ phase = "nested")
    /\ phase' = IF response = "positive" THEN "next" ELSE "cleanup"
    /\ reply' = response
    /\ observed' = (observed \/ (flag /\ ~(Fault = "drop" /\ response = "positive")))
    /\ flag' \in {FALSE, flag}
    /\ UNCHANGED <<response, owner, signal, requested, withheld, disposal, peer, result, secondary, replaced>>

\* If this action is withheld, a provider exception can lose its cause.
Authorize ==
    /\ phase = "next" /\ phase' = "cleanup"
    /\ observed' = (observed \/ flag)
    /\ withheld' = (((observed \/ flag) /\ Fault # "continue") \/ Fault = "block")
    /\ requested' = ~withheld'
    /\ UNCHANGED <<response, owner, signal, flag, reply, disposal, peer, result, secondary, replaced>>

\* The responsible owner is fixed for this call. A failed status lookup
\* leaves the close outstanding. A confirmed earlier close discharges it.
CloseTarget(status, answer) ==
    CASE status = "closed" -> IF Fault = "repeat" /\ owner = "wrapper" /\ answer = "released" THEN owner ELSE "none"
      [] Fault = "leak" /\ owner = "wrapper" /\ status = "threw" /\ response = "throw" -> "none"
      [] Fault = "raw" /\ owner = "wrapper" /\ status = "open" /\ answer = "failed" -> "raw"
      [] OTHER -> owner

Dispose ==
    /\ phase = "cleanup" /\ phase' = "decide"
    /\ \E status \in {"open", "closed", "threw"}, answer \in {"released", "failed"} :
        LET target == CloseTarget(status, answer)
            outcome == IF target = "none" THEN "notCalled" ELSE answer
            released == status = "closed" \/ outcome = "released"
                        \/ (Fault = "falseRelease" /\ owner = "wrapper" /\ status = "open")
        IN disposal' = [seen |-> status, by |-> target, outcome |-> outcome, released |-> released]
    /\ observed' = (observed \/ flag)
    /\ flag' = FALSE
    /\ UNCHANGED <<response, owner, signal, reply, requested, withheld, peer, result, secondary, replaced>>

FailedWrapperClose == owner = "wrapper" /\ disposal.seen = "open" /\ disposal.outcome = "failed"
CleanupProblem == disposal.seen = "threw" \/ disposal.outcome = "failed"

Decide ==
    /\ phase = "decide" /\ phase' = "done"
    /\ observed' = (observed \/ flag)
    /\ flag' = observed'
    /\ peer' = IF observed' /\ Fault # "visit" THEN "skipped" ELSE "visited"
    /\ secondary' = (reply # "positive" /\ CleanupProblem
                      /\ ~(Fault = "eraseCleanup" /\ reply = "refused" /\ FailedWrapperClose))
    /\ result' = CASE Fault = "erase" /\ response = "refused" /\ observed' -> "stopped"
                    [] reply # "positive" -> "failure"
                    [] withheld /\ Fault = "blame" -> "failure"
                    [] CleanupProblem /\ ~(Fault = "pretend" /\ FailedWrapperClose) -> "cleanup"
                    [] observed' -> "stopped"
                    [] OTHER -> "success"
    /\ UNCHANGED <<response, owner, signal, reply, requested, withheld, disposal, replaced>>

Advance == Reenter \/ Return \/ Authorize \/ Dispose \/ Decide
Next == Advance \/ Replace \/ Interrupt \/ (phase = "done" /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Advance)

\* Check the first effect. A signal in cleanup can follow a lawful request.
FirstRequest == [][(~requested /\ requested') =>
    phase = "next" /\ response = "positive" /\ reply = "positive" /\ signal = "none"]_vars
KeepDecision == [][(requested => requested') /\ (withheld => withheld')]_vars
StopReason == [][(phase = "next" /\ phase' = "cleanup") => (withheld' <=> signal # "none")]_vars
NoNewRequest == signal \in {"pending", "nested", "next"} => ~requested
Remembered == /\ (signal = "pending" /\ phase # "pending" => observed)
              /\ (signal = "nested" /\ phase # "nested" => observed)
HealthyRequest == phase \in {"cleanup", "decide", "done"} /\ response = "positive" /\
                  signal \notin {"pending", "next"} => requested
FixedOwner == [][UNCHANGED owner]_vars
DisposalAttempt == phase \in {"decide", "done"} =>
    IF disposal.seen = "closed"
    THEN disposal.by = "none" /\ disposal.outcome = "notCalled"
    ELSE disposal.seen \in {"open", "threw"} /\ disposal.by = owner /\ disposal.outcome \in {"released", "failed"}
ReleaseEvidence == disposal.released <=> (disposal.seen = "closed" \/ (disposal.by = owner /\ disposal.outcome = "released"))
ProbeFinished == phase = "done" => flag = (signal # "none") /\ reply = response
WaitForPeer == phase # "done" => peer = "waiting"
PeerDecision == phase = "done" => peer = (IF signal = "none" THEN "visited" ELSE "skipped")
Attribution == phase = "done" =>
    /\ (secondary <=> (response # "positive" /\ (disposal.seen = "threw" \/ disposal.outcome = "failed")))
    /\ ((result = "failure") <=> (response # "positive"))
    /\ ((result = "cleanup") <=> (response = "positive" /\ (disposal.seen = "threw" \/ disposal.outcome = "failed")))
    /\ ((result = "stopped") <=> (response = "positive" /\ ~CleanupProblem /\ signal # "none"))
    /\ ((result = "success") <=> (response = "positive" /\ ~CleanupProblem /\ signal = "none"))
Settled == <>(phase = "done")
NoReplacement == [][~(signal = "pending" /\ ~replaced /\ replaced')]_vars
NoHealthyRequest == ~(phase = "done" /\ requested /\ result = "success" /\ peer = "visited")
NoNestedStop == ~(phase = "done" /\ signal = "pending" /\ response = "malformed" /\ result = "failure" /\ flag)
NoFailedClose == ~(phase = "done" /\ FailedWrapperClose /\ result = "cleanup")
NoStatusError == ~(phase = "done" /\ owner = "wrapper" /\ disposal.seen = "threw" /\
                   disposal.outcome = "released" /\ result = "cleanup")
NoPriorClose == ~(phase = "done" /\ owner = "wrapper" /\ disposal.seen = "closed" /\ result = "success")
NoSecondary == ~(phase = "done" /\ response = "refused" /\ FailedWrapperClose /\ result = "failure" /\ secondary)
NoRefusalVisit == ~(phase = "done" /\ response = "refused" /\ ~CleanupProblem /\ ~requested /\ peer = "visited")
NoStopAfterRequest == ~(phase = "done" /\ signal = "cleanup" /\ requested /\ result = "stopped")
=============================================================================
