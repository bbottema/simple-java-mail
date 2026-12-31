----------------------------- MODULE Recovery -----------------------------
EXTENDS Naturals, Sequences
CONSTANT Variant
VARIABLE relay
vars == <<relay>>
\* The initial background allocation started before the first incident.
\* A single deadline tick represents elapsed time without claiming the visit.
Init ==
    relay = [status |-> "ready", started |-> FALSE, a |-> "idle", b |-> "idle",
             winner |-> "none", background |-> "current", disposal |-> "idle"]

Outage ==
    /\ ~relay.started
    /\ relay' = [relay EXCEPT !.started = TRUE, !.status = "cooling"]
Due ==
    /\ relay.status = "cooling"
    /\ relay' = [relay EXCEPT !.status = "due"]

\* A successful claim fences earlier attempts. Two concurrent calls may
\* arrive in either order. The pool does not choose the winner for them.
Claim(who) ==
    /\ relay.status \in {"due", "checking", "backoff"}
    /\ relay[who] = "idle"
    /\ LET took == relay.status = "due" \/ (Variant = "twin" /\ relay.status = "checking")
       IN relay' = IF took
                   THEN [relay EXCEPT ![who] = "claimed", !.status = "checking", !.winner = who,
                                      !.background = IF @ = "current" THEN "old" ELSE @]
                   ELSE [relay EXCEPT ![who] = "skipped"]
ClaimA == Claim("a")
ClaimB == Claim("b")
CancelA ==
    /\ relay.a = "claimed" /\ relay.status = "checking"
    /\ relay' = [relay EXCEPT !.a = "cancelled", !.status = "due"]
RecheckFailed ==
    /\ relay.a = "claimed" /\ relay.status = "checking"
    /\ relay' = [relay EXCEPT !.a = "finished", !.status = "backoff"]

\* Success is evidence only from a live attempt. A cancelled caller's
\* delayed return may arrive while another caller owns the recheck.
Connected(who) ==
    /\ relay[who] \in {"claimed", "cancelled"}
    /\ relay' = [relay EXCEPT ![who] = "finished",
                   !.status = IF relay[who] = "claimed" THEN "ready" ELSE @]
ConnectedA == Connected("a")
ConnectedB == Connected("b")

Independent ==
    /\ relay.a = "claimed" /\ relay.status = "checking"
    /\ relay' = [relay EXCEPT !.status = "ready", !.a = "cancelled"]

\* A background connection may finish before or after a new visit.
BackgroundConnected ==
    /\ relay.started /\ relay.background \in {"old", "current"}
    /\ relay' = [relay EXCEPT !.status = IF relay.background = "current" THEN "ready" ELSE @,
                              !.background = "finished"]
BackgroundFailed ==
    /\ relay.started /\ relay.background \in {"old", "current"}
    /\ LET publish == relay.background = "current" \/ (Variant = "late" /\ relay.status = "ready")
       IN relay' = [relay EXCEPT !.status = IF publish THEN "cooling" ELSE @,
                                  !.background = "finished"]

\* This path starts from a healthy destination. Physical setup has failed.
\* Only the settled claim can say if cleanup succeeded or the send stopped.
Dispose ==
    /\ ~relay.started
    /\ relay' = [relay EXCEPT !.started = TRUE, !.background = "finished", !.disposal = "pending",
                             !.status = IF Variant = "early" THEN "cooling" ELSE @]
Resolve(status) ==
    /\ relay.disposal = "pending"
    /\ relay' = [relay EXCEPT !.disposal = "settled", !.status = status]
Settle == Resolve("cooling")
CleanupFailed == Resolve("blocked")
CancelSetup == Resolve("ready")

Next ==
    \/ Outage \/ Due \/ ClaimA \/ ClaimB \/ CancelA \/ RecheckFailed
    \/ ConnectedA \/ ConnectedB \/ BackgroundFailed \/ BackgroundConnected \/ Independent
    \/ Dispose \/ Settle \/ CleanupFailed \/ CancelSetup
    \/ UNCHANGED vars
Spec == Init /\ [][Next]_vars

\* The test starts both callers together. The second caller can only skip
\* the destination. The recorded owner comes from the successful claim.
Compete == ClaimA \/ ClaimB
Owner == IF relay.a = "claimed" /\ relay.b = "claimed" THEN "both" ELSE relay.winner

ExclusiveRecheck == ~(relay.a = "claimed" /\ relay.b = "claimed")
WaitForDisposal == relay.disposal = "pending" => relay.status = "ready"
OlderCannotOverrule ==
    [][((relay.background = "old" /\ (BackgroundFailed \/ BackgroundConnected))
        \/ (relay.a = "cancelled" /\ ConnectedA)) => relay'.status = relay.status]_vars

\* Exclusivity alone would also allow denying both callers. The first due
\* caller must win, fence older work and keep the incident until success.
RightToRecheck ==
    [][/\ (\A who \in {"a", "b"} :
               (relay[who] = "idle" /\ relay'[who] # "idle") =>
                   IF relay.status = "due"
                   THEN /\ relay'[who] = "claimed" /\ relay'.status = "checking"
                        /\ relay'.winner = who /\ relay'.background # "current"
                   ELSE /\ relay.status \in {"checking", "backoff"}
                        /\ relay'[who] = "skipped"
                        /\ UNCHANGED <<relay.status, relay.winner>>)
       /\ (CancelA => relay'.status = "due")
       /\ (RecheckFailed => relay'.status = "backoff")]_vars

\* Failure leaves the current generation open to an overlapping success.
CurrentSuccess ==
    [][(Independent \/ (BackgroundConnected /\ relay.background = "current")
       \/ (ConnectedA /\ relay.a = "claimed") \/ (ConnectedB /\ relay.b = "claimed"))
       => relay'.status = "ready"]_vars

Settlement ==
    [][/\ (CancelSetup => relay'.status = "ready")
       /\ (CleanupFailed => relay'.status = "blocked")
       /\ (Settle => relay'.status = "cooling")]_vars
=============================================================================
