-------------------------- MODULE OperationEntry --------------------------

\* A direct call owns its scope before invoking application code during
\* setup (a setting or a thread hook). A pool selection knows the original
\* registration, even for a cached skip, but still needs that owner's scope.
\* Only a skipped visit may have independent evidence for a healthy fallback.
CONSTANT Fault
ASSUME Fault \in {"none", "unmarked", "chosen", "skipped", "deny", "early"}
VARIABLES sealedAt, path, prior, throws, phase, life, held, current, observed, reply, use, result
vars == <<sealedAt, path, prior, throws, phase, life, held, current, observed, reply, use, result>>

Init ==
    /\ path \in {"direct", "chosen", "skipped"}
    /\ prior \in IF path = "skipped" THEN BOOLEAN ELSE {FALSE}
    /\ throws \in IF path = "direct" THEN BOOLEAN ELSE {FALSE}
    /\ phase = IF path = "direct" THEN "admitted" ELSE "bound"
    /\ held = (path = "direct") /\ current = FALSE /\ life = "open"
    /\ sealedAt = "none"
    /\ observed = "none" /\ reply = "none" /\ use = "none" /\ result = "pending"

\* A close request (including closeAsync inside the getter), completion of
\* cleanup and a new owner of the same Session are three distinct events.
Seal ==
    /\ life = "open" /\ life' = "draining"
    /\ sealedAt' = IF phase = "reading" /\ reply = "refused" THEN "afterRefusal" ELSE phase
    /\ UNCHANGED <<path, prior, throws, phase, held, current, observed, reply, use, result>>
Retire ==
    /\ life = "draining" /\ (~held \/ Fault = "early") /\ life' = "retired"
    /\ UNCHANGED <<sealedAt, path, prior, throws, phase, held, current, observed, reply, use, result>>
Reuse ==
    /\ life = "retired" /\ life' = "replacement"
    /\ UNCHANGED <<sealedAt, path, prior, throws, phase, held, current, observed, reply, use, result>>

Claim ==
    /\ phase = "bound"
    /\ held' = (life = "open" /\ Fault # "deny")
    /\ phase' = IF held' THEN "admitted" ELSE "denied"
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, current, observed, reply, use, result>>
Enter ==
    /\ phase = "admitted" /\ phase' = "inside"
    /\ current' = ~(path = "direct" /\ Fault = "unmarked")
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, held, observed, reply, use, result>>

\* Reading registration metadata cannot invoke a supplied Properties.get.
\* These two controls move the physical access before peer admission.
Owner == IF life \in {"open", "draining"} THEN "original" ELSE life
Peek ==
    /\ phase = "bound" /\ Fault = path /\ observed = "none"
    /\ observed' = Owner
    /\ UNCHANGED <<sealedAt, path, prior, throws, phase, life, held, current, reply, use, result>>
Get ==
    /\ phase = "inside" /\ phase' = "reading" /\ observed' = Owner
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, held, current, reply, use, result>>
CloseSelf ==
    /\ phase = "reading" /\ reply = "none"
    /\ reply' = IF current THEN "refused" ELSE "waiting"
    /\ life' = IF current THEN life ELSE "draining"
    /\ UNCHANGED <<sealedAt, path, prior, throws, phase, held, current, observed, use, result>>

\* Observe the effect while the callback still owns its scope. Direct
\* setup can fail or let the admitted caller proceed. A later SMTP opening
\* needs its own admission and is outside this handoff.
\* The chosen peer can prepare under its own scope. Only recording a live
\* skip supplies new failure evidence. Neither event is a provider receipt.
Proceed ==
    /\ phase = "reading" /\ reply = "refused" /\ phase' = "leaving"
    /\ use' = CASE throws -> "error"
                [] path = "direct" /\ ~throws -> "ready"
                [] path = "chosen" -> "prepare"
                [] OTHER -> "record"
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, held, current, observed, reply, result>>
Release ==
    /\ phase = "leaving" /\ phase' = "released" /\ held' = FALSE /\ current' = FALSE
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, observed, reply, use, result>>
Publish ==
    /\ phase \in {"denied", "released"} /\ phase' = "done"
    /\ result' = CASE use = "prepare" -> "peer"
                   [] use = "record" \/ prior -> "fallback"
                   [] use = "none" /\ ~prior -> "capacity"
                   [] OTHER -> use
    /\ UNCHANGED <<sealedAt, path, prior, throws, life, held, current, observed, reply, use>>

Step == Seal \/ Retire \/ Reuse \/ Claim \/ Enter \/ Peek \/ Get \/ CloseSelf \/ Proceed \/ Release \/ Publish
Finished == phase = "done" /\ life = "replacement"
\* One caller, one close and one successful reuse. Each step is consumed
\* once. Assume the getter and cleanup return and the two external calls run.
Run == Init /\ [][Step \/ (Finished /\ UNCHANGED vars)]_vars /\ WF_vars(Step)

\* Check the actual access even if a later identity check refuses the visit.
AccessOwned == [][(observed = "none" /\ observed' # "none") =>
    held /\ current /\ life \in {"open", "draining"}]_vars
ReadLifetime == phase \in {"reading", "leaving"} => held /\ current /\ observed = "original"
\* The initial path, independent outage and setup response are inputs.
\* A denied visit cannot manufacture permission by changing the question.
FixedInputs == [][UNCHANGED <<path, prior, throws>>]_vars
NoDeniedWork == phase = "denied" \/ sealedAt = "bound" =>
    ~held /\ ~current /\ observed = "none" /\ reply = "none" /\ use = "none"
ScopeReturn == [][(held /\ ~held') => phase = "leaving" /\ phase' = "released"]_vars
NoReplacementRead == observed # "replacement"
DrainWaits == held => life \in {"open", "draining"}
ScopeDecision == [][(phase = "bound" /\ phase' # "bound") =>
    IF life = "open" THEN held' /\ phase' = "admitted" ELSE ~held' /\ phase' = "denied"]_vars
SelfCloseDecision == [][(reply = "none" /\ reply' # "none") =>
    reply' = "refused" /\ life' = life]_vars
AdmittedWork ==
    /\ (held <=> phase \in {"admitted", "inside", "reading", "leaving"})
    /\ (current => held)
    /\ (phase \in {"bound", "admitted", "inside", "reading"} => use = "none")
    /\ (phase \in {"leaving", "released"} =>
        /\ observed = "original" /\ reply = "refused"
        /\ CASE path = "direct" -> use = IF throws THEN "error" ELSE "ready"
             [] path = "chosen" -> use = "prepare"
             [] OTHER -> use = "record")
\* Derive the promised result from when admission closed, independently
\* of whether the implementation tried the lookup or recorded a skip.
Outcome ==
    /\ (phase = "done" <=> result # "pending")
    /\ (phase = "done" =>
        CASE path = "direct" -> result = IF throws THEN "error" ELSE "ready"
          [] path = "chosen" -> result = IF sealedAt = "bound" THEN "capacity" ELSE "peer"
          [] OTHER -> result = IF sealedAt = "bound" /\ ~prior THEN "capacity" ELSE "fallback")
Settled == <>Finished

NoDirectDrain == ~(sealedAt = "afterRefusal" /\ path = "direct" /\ use = "ready" /\ held)
NoSetupFailure == ~(sealedAt = "admitted" /\ path = "direct" /\ throws /\ result = "error" /\ ~held /\ ~current)
NoPeerDrain == ~(sealedAt = "afterRefusal" /\ path = "chosen" /\ use = "prepare" /\ held)
NoSkipDrain == ~(sealedAt = "afterRefusal" /\ ~prior /\ use = "record" /\ held)
NoDeniedPeer == [][~(life = "replacement" /\ path = "chosen" /\ phase = "bound" /\ phase' = "denied")]_vars
NoEarlierSkip == ~(path = "skipped" /\ observed = "none" /\ prior /\ result = "fallback")
NoEmptySkip == ~(path = "skipped" /\ observed = "none" /\ ~prior /\ result = "capacity")
=============================================================================
