----------------------------- MODULE ListenerRotation -----------------------------
EXTENDS Naturals, Sequences, FiniteSets
\* Billing and Orders stay ready. P and Q alternate as the third source.
\* A replacement can arrive before the full-gate scan passes Orders.
CONSTANTS Fault, Paused
VARIABLES line, turns, saved, busy, fresh, offered
vars == <<line, turns, saved, busy, fresh, offered>>
Stable == {"Billing","Orders"}
Temporary == {"P","Q"}
Init == /\ line = <<"Billing","P","Orders">> /\ turns = line
        /\ saved = "-" /\ busy = FALSE /\ fresh = "-" /\ offered = "-"
RangeOf(q) == {q[i] : i \in DOMAIN q}
Rotate(q) == Append(Tail(q), Head(q))
Remove(q, old) == SelectSeq(q, LAMBDA source : source # old)

\* The faulty scan remembers a single source. The repaired rotation
\* retains the complete admission order until admission has room.
Visit ==
    /\ LET source == IF Fault = "forget" THEN Head(line) ELSE Head(turns)
           canVisit == ~busy /\ (saved = "-" \/ saved = source)
           ready == source \in Stable \/ ~Paused
           offer == canVisit /\ ready
       IN /\ line' = Rotate(line)
          /\ turns' = IF canVisit /\ Fault # "forget" THEN Rotate(turns) ELSE turns
          /\ saved' = IF Fault # "forget" THEN "-"
                      ELSE IF saved # "-" /\ saved # source THEN saved
                      ELSE IF busy THEN source ELSE "-"
          /\ busy' = (busy \/ offer)
          /\ offered' = IF offer THEN source ELSE "-"
          /\ UNCHANGED fresh

Add ==
    /\ busy /\ fresh = "-" /\ Len(line) = 3
    /\ fresh' = IF "P" \in RangeOf(line) THEN "Q" ELSE "P"
    /\ line' = Append(line, fresh') /\ turns' = Append(turns, fresh')
    /\ UNCHANGED <<busy, saved, offered>>
Retire ==
    /\ fresh # "-"
    /\ LET old == IF fresh = "P" THEN "Q" ELSE "P"
       IN /\ line' = Remove(line, old) /\ turns' = Remove(turns, old)
          /\ saved' = IF saved = old THEN "-" ELSE saved
    /\ fresh' = "-" /\ UNCHANGED <<busy, offered>>
Return ==
    /\ busy /\ busy' = FALSE /\ offered' = "-"
    /\ UNCHANGED <<line, turns, saved, fresh>>
Step == Visit \/ Return \/ Add \/ Retire
Run == Init /\ [][Step]_vars /\ WF_vars(Visit) /\ WF_vars(Return) /\ WF_vars(Retire)
SameSources == /\ RangeOf(line) = RangeOf(turns) /\ Len(line) = Len(turns)
               /\ Len(turns) = Cardinality(RangeOf(turns))
SkipPaused == Paused => offered \notin Temporary
\* A replacement can stay for the rest of the run. Only continuous
\* membership while active earns recurring offers, even if churn stops.
EachOffered ==
    /\ \A stable \in Stable : []<>(offered = stable)
    /\ \A i \in Temporary : (~Paused /\ <>[](i \in RangeOf(line))) => []<>(offered = i)
=============================================================================
