----------------------------- MODULE Inspection -----------------------------
EXTENDS Naturals
CONSTANT Variant
ASSUME Variant \in {"correct", "single", "double"}

\* Billing and Orders are active notification listeners. A wake marks
\* a source ready before asking the dispatcher for another inspection.
\* The count represents scheduled passes, including one about to be posted.
\* Running application callbacks do not own the inspection cursor.
Sources == {"billing", "orders"}
Other(i) == IF i = "billing" THEN "orders" ELSE "billing"
VARIABLES inspection, queued, reading, first, ready, raising, offered, closed
vars == <<inspection, queued, reading, first, ready, raising, offered, closed>>

Init ==
    /\ inspection = "idle" /\ queued = 0 /\ reading = "none" /\ first = "billing"
    /\ ready = {} /\ raising = {} /\ offered = "none" /\ closed = FALSE

\* A capacity signal can also prompt a pass when no listener is ready.
Request ==
    /\ ~closed
    /\ queued' = (IF inspection = "idle" \/ Variant = "double" THEN queued + 1 ELSE queued)
    /\ inspection' = (IF Variant = "single" /\ inspection = "inspecting" THEN inspection ELSE "requested")
    /\ UNCHANGED <<reading, first, ready, offered, closed>>

Nudge == Request /\ UNCHANGED raising
Wake(i) ==
    /\ ~closed /\ i \notin raising
    /\ raising' = raising \cup {i} /\ ready' = ready \cup {i}
    /\ UNCHANGED <<inspection, queued, reading, first, offered, closed>>
Post(i) == i \in raising /\ Request /\ raising' = raising \ {i}

Begin ==
    /\ ~closed /\ queued = 1 /\ reading = "none"
    /\ inspection' = "inspecting" /\ queued' = 0 /\ reading' = first /\ offered' = "none"
    /\ UNCHANGED <<first, ready, raising, closed>>

\* Each visit either advances the cursor or hands off a useful offer.
\* A second pass is already owed after an offer, even without a new signal.
Visit ==
    /\ ~closed /\ reading \in Sources
    /\ IF reading \in ready
       THEN /\ offered' = reading /\ ready' = ready \ {reading}
            /\ first' = Other(reading) /\ reading' = "none"
            /\ inspection' = "requested" /\ queued' = 1
       ELSE /\ reading' = (IF reading = first THEN Other(first) ELSE "empty")
            /\ UNCHANGED <<offered, ready, first, inspection, queued>>
    /\ UNCHANGED <<raising, closed>>

\* Compare-and-set loses to a request made since Begin. The inspector
\* owns that next pass, even if the wake came after the very last read.
EndEmpty ==
    /\ ~closed /\ reading = "empty"
    /\ reading' = "none"
    /\ queued' = (IF inspection = "requested" THEN 1 ELSE 0)
    /\ inspection' = (IF inspection = "requested" THEN "requested" ELSE "idle")
    /\ UNCHANGED <<first, ready, raising, offered, closed>>

\* Retirement ends the obligation to offer work. Java may drain queued
\* workers on shutdown. No further application entry is required here.
Close == ~closed /\ closed' = TRUE
         /\ UNCHANGED <<inspection, queued, reading, first, ready, raising, offered>>
Worker == Begin \/ Visit \/ EndEmpty
Next == Worker \/ Nudge \/ Close \/ (\E i \in Sources : Wake(i) \/ Post(i)) \/ (closed /\ UNCHANGED vars)
Spec == Init /\ [][Next]_vars /\ WF_vars(Worker) /\ (\A i \in Sources : WF_vars(Post(i)))

OneInspector == queued + (IF reading = "none" THEN 0 ELSE 1) <= 1
WakeStillOwned == ~closed /\ queued = 0 /\ reading = "none" => ready \subseteq raising
\* Removing a ready listener is progress only if the inspector offered it work.
WakeQueuesSource == [][(\A i \in Sources : Wake(i) => i \in ready')]_vars
OfferOnVisit ==
    [][ /\ (Visit /\ reading \in ready => offered' = reading)
        /\ \A i \in ready \ ready' : Visit /\ offered' = i ]_vars
EventuallyOffered == \A i \in Sources : (~closed /\ i \in ready) ~> (closed \/ i \notin ready)

\* Compare the number of submitted tasks and the actual callback handoff.
Pending == CASE queued = 0 -> "idle" [] queued = 1 -> "one" [] OTHER -> "duplicate"
================================================================================
