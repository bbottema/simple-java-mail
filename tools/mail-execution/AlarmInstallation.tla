-------------------------- MODULE AlarmInstallation --------------------------
EXTENDS Admission
VARIABLE alarm
timerVars == <<vars, alarm>>

\* Focus on one direct timed reservation. The gate can revoke it while the
\* caller is outside the lock installing its timer. No callback owns this place.
RequestTimed == Join("direct") /\ UNCHANGED alarm
GrantTimed == Allocate("direct") /\ alarm' = "installing"
CloseGate == Shutdown /\ alarm' = IF alarm = "armed" THEN "detached" ELSE alarm
RejectAlarm ==
    /\ alarm = "installing"
    /\ IF draining THEN UNCHANGED vars ELSE ReturnUnused("direct")
    /\ alarm' = IF draining /\ Variant # "raw" THEN "closed" ELSE "rejected"
InstallAlarm ==
    /\ alarm = "installing" /\ UNCHANGED vars
    /\ alarm' = IF draining THEN "detached" ELSE "armed"
ExpireTimed == alarm = "armed" /\ ReturnUnused("direct") /\ alarm' = "detached"
TimerNext ==
    \/ RequestTimed \/ GrantTimed \/ CloseGate \/ RejectAlarm \/ InstallAlarm \/ ExpireTimed
    \/ draining /\ alarm # "installing" /\ UNCHANGED timerVars
TimerInit == Init /\ alarm = "idle"
TimedReservation == TimerInit /\ [][TimerNext]_timerVars
AlarmRejection == [][(alarm = "installing" /\ alarm' \in {"closed","rejected"}) =>
    ("direct" \notin held' /\ (alarm' = "closed" <=> draining))]_timerVars
=============================================================================
