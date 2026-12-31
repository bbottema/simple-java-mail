----------------------- MODULE DispatchAdmissionJoin -----------------------
EXTENDS Dispatch
\* Two continuously interested grant listeners. The next inspection can
\* overtake the callback. A scan that sees a full gate must not spend
\* another listener's turn on an opening that arrives between visits.
CONSTANT Fault
ASSUME Fault \in {"none", "spend"}
VARIABLES scan, missed, notice
local == <<scan, missed, notice>>
allVars == <<v, local>>
BeginJoin == Init /\ scan = "first" /\ missed = FALSE /\ notice = FALSE

\* A return and its wake-up are separate. One pending wake covers all returns.
StartTask(i) == Run(i) /\ UNCHANGED local
ReturnPlace(i) ==
    /\ Finish(i)
    /\ notice' = (notice \/ holder' = "free")
    /\ UNCHANGED <<scan, missed>>
Publish ==
    /\ notice /\ notice' = FALSE
    /\ scan' = IF scan = "idle" THEN "first" ELSE scan
    /\ UNCHANGED <<v, missed>>

\* An empty sweep with no available place sleeps until publication.
Visit ==
    /\ scan # "idle"
    /\ LET i == IF scan = "first" THEN cursor ELSE Other(cursor)
           open == holder = "free" /\ (Fault = "spend" \/ ~missed)
       IN IF open /\ i \in Eligible
          THEN /\ offers' = [offers EXCEPT ![i][1] = "queued"]
               /\ cursor' = Other(i) /\ last' = i
               /\ scan' = "first" /\ missed' = FALSE
          ELSE /\ UNCHANGED <<offers, cursor, last>>
               /\ IF scan = "first"
                  THEN /\ scan' = "second" /\ missed' = (holder # "free")
                  ELSE /\ scan' = IF holder = "free" /\ Eligible # {} THEN "first" ELSE "idle"
                       /\ missed' = FALSE
    /\ UNCHANGED <<holder, waiting, demand, paused, stopping, notice>>

Advance == Visit \/ Publish \/ (\E i \in Clients : StartTask(i) \/ ReturnPlace(i))
RunJoin == BeginJoin /\ [][Advance]_allVars /\ WF_allVars(Visit) /\ WF_allVars(Publish)
           /\ \A i \in Clients : WF_allVars(StartTask(i)) /\ WF_allVars(ReturnPlace(i))
OfferNamesListener == [][(\A i \in Clients :
    (offers[i][1] = "idle" /\ offers'[i][1] = "queued") => last' = i)]_allVars
BothOffered == \A i \in Clients : []<>(last = i)
=============================================================================
