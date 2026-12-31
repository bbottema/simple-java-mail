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
\* Check the scheduler response even if the wrong decision would
\* otherwise hide it behind an unrelated status.
AlarmRejection == [][RejectAlarm =>
    ("direct" \notin held' /\ alarm' = (IF draining THEN "closed" ELSE "rejected"))]_timerVars
AlarmOwnership == [][
    /\ (InstallAlarm => (alarm' = "armed" <=> "direct" \in held))
    /\ (InstallAlarm /\ draining => alarm' = "detached")
    /\ (CloseGate /\ alarm = "armed" => alarm' = "detached")
    /\ (ExpireTimed => "direct" \notin held' /\ alarm' = "detached")
]_timerVars
=============================================================================
