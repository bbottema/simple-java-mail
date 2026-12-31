------------------------------ MODULE Incident ------------------------------
EXTENDS Naturals, Sequences
CONSTANT Variant
ASSUME Variant \in {"correct", "last", "forget", "recheck", "late", "carry"}
\* Up to two observations started before either reported. A due visit can
\* fail again before a usable handoff resets the destination. A cleanup
\* failure here accompanies an ordinary outage. No wall clock is needed.
Kinds == {"auth", "cert", "cleanup", "unknown", "outage"}
Policies == {"strict", "auth", "cert", "both"}
VARIABLES seen, held, phase, permits, answer
vars == <<seen, held, phase, permits, answer>>
Init ==
    /\ seen = <<>> /\ held = {} /\ phase = "overlap"
    /\ permits = "strict" /\ answer = "none"

Fail(kind) ==
    /\ phase = "overlap" /\ Len(seen) < 2
    /\ seen' = Append(seen, kind)
    /\ held' = IF Variant = "last" THEN {kind} ELSE held \cup {kind}
    /\ UNCHANGED <<phase, permits, answer>>

\* Time may allow a connection attempt without granting permission to
\* bypass. Only one caller can hold the due visit (checked in Recovery).
Due ==
    /\ phase = "overlap" /\ Len(seen) > 0
    /\ phase' = "checking"
    /\ held' = IF Variant = "forget" THEN {} ELSE held
    /\ UNCHANGED <<seen, permits, answer>>
FailAgain ==
    /\ phase = "checking"
    /\ phase' = "failed" /\ seen' = Append(seen, "outage")
    /\ held' = IF Variant = "recheck" THEN {"outage"} ELSE held \cup {"outage"}
    /\ UNCHANGED <<permits, answer>>
\* The second observer reports an outage after its generation expired.
\* It cannot publish, but it does have to decide whether to move on.
Late ==
    /\ phase = "checking" /\ Len(seen) = 1
    /\ phase' = "late"
    /\ UNCHANGED <<seen, held, permits, answer>>
Recover ==
    /\ phase = "checking" /\ phase' = "recovered"
    /\ held' = IF Variant = "carry" THEN held ELSE {}
    /\ UNCHANGED <<seen, permits, answer>>
NewOutage ==
    /\ phase = "recovered" /\ phase' = "new"
    /\ seen' = <<"outage">> /\ held' = held \cup {"outage"}
    /\ UNCHANGED <<permits, answer>>

Allowed(p) == CASE p = "both" -> {"auth", "cert", "outage"}
                [] p = "strict" -> {"outage"}
                [] OTHER -> {p, "outage"}
Inspect(p) ==
    /\ phase # "done" /\ Len(seen) > 0
    /\ permits' = p /\ phase' = "done"
    /\ answer' = CASE phase = "recovered" -> "ready"
                   [] phase = "late" /\ Variant = "late" -> "skip"
                   [] held \subseteq Allowed(p) -> "skip"
                   [] OTHER -> "blocked"
    /\ UNCHANGED <<seen, held>>
Next == (\E k \in Kinds : Fail(k)) \/ Due \/ FailAgain \/ Late \/ Recover \/ NewOutage
        \/ (\E p \in Policies : Inspect(p))
        \/ (phase = "done" /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars
\* Evaluate the complete history independently of the cache.
Permitted(k) == k = "outage" \/ (k = "auth" /\ permits \in {"auth","both"})
                \/ (k = "cert" /\ permits \in {"cert","both"})
AllPermitted == \A n \in 1..Len(seen) : Permitted(seen[n])
NoBypass == answer = "skip" => AllPermitted
PermitAuthorized == answer = "blocked" => ~AllPermitted
CleanRecovery == phase = "recovered" => held = {}

\* A destination can permit bypass without becoming ready. Losing an outage
\* alone need not change today's bypass decision, but it does lose the incident.
KindsRetained ==
    phase \notin {"done", "recovered"} => held = {seen[i] : i \in 1..Len(seen)}
ReadyAfterRecovery ==
    phase = "done" => (answer = "ready" <=> held = {})
=============================================================================
