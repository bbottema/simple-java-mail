------------------------------ MODULE ListenerAlarm ------------------------------
\* Two listeners share a recovery alarm. The second listener may
\* resume. The first might never see another pool or membership change.
CONSTANTS Fault, Later, Empty
VARIABLES due, timer, second, refreshed, inspected, published
vars == <<due, timer, second, refreshed, inspected, published>>
Init == /\ due = FALSE /\ timer = "armed" /\ second = FALSE
        /\ refreshed = FALSE /\ inspected = FALSE /\ published = FALSE
Tick == /\ ~due /\ due' = TRUE
        /\ UNCHANGED <<timer, second, refreshed, inspected, published>>
Fire == /\ due /\ timer = "armed" /\ Fault # "silent"
        /\ timer' = "spent" /\ refreshed' = TRUE
        /\ UNCHANGED <<due, second, inspected, published>>
Replace ==
    /\ due /\ ~second /\ second' = TRUE
    /\ timer' = IF Later THEN "later" ELSE "none"
    /\ refreshed' = (refreshed \/ (timer = "armed" /\ Fault # "cancel"))
    /\ UNCHANGED <<due, inspected, published>>
Inspect ==
    /\ refreshed /\ ~inspected /\ inspected' = TRUE
    /\ published' = (~Empty \/ Fault = "revive")
    /\ UNCHANGED <<due, timer, second, refreshed>>
Done == second /\ timer # "armed" /\ (~refreshed \/ inspected)
Step == Tick \/ Fire \/ Replace \/ Inspect \/ (Done /\ UNCHANGED vars)
\* A due alarm must reach the first listener without an application
\* resume. If a replacement does arrive, it can publish the same wake.
Run == Init /\ [][Step]_vars /\ WF_vars(Tick) /\ WF_vars(Fire) /\ WF_vars(Inspect)
DueRefresh == <>inspected
WaitingListenerNotified == ~Empty /\ inspected => published
EmptyStaysAsleep == Empty => ~published
PreserveDeadline == second => (Later <=> timer = "later")
=============================================================================
