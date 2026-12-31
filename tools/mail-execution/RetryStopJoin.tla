-------------------------- MODULE RetryStopJoin --------------------------
EXTENDS SendRetry
\* A 451 has one retry permit. Stopping withdraws the ticket first. Timer
\* cleanup can throw, or the old alarm can arrive while the reporter is busy.
CONSTANT Fault
VARIABLE alarm
allVars == <<vars, alarm>>
Begin == Init /\ alarm = "waiting"
Submit == Publish(TRUE) /\ UNCHANGED alarm
Upload == EnterProvider /\ UNCHANGED alarm
Refuse == ReplyWith("Temporary") /\ UNCHANGED alarm
Park == ReleaseWith(TRUE, TRUE) /\ UNCHANGED alarm
Stop == send.phase = "Parked" /\ StopOrDeadline /\ UNCHANGED alarm
RetireAlarm(failed) ==
    /\ send.phase = "Reporting" /\ alarm = "waiting"
    /\ alarm' = IF failed /\ Fault = "abandon" THEN "lost" ELSE "retired"
    /\ UNCHANGED vars
LateAlarm == alarm = "retired" /\ alarm' = "late" /\ UNCHANGED vars
Pickup == alarm \in {"retired", "late"} /\ TakeReport /\ UNCHANGED alarm
Notify == ReportResult /\ UNCHANGED alarm
Complete == FinishCompletion /\ UNCHANGED alarm
Drain == send.stopped /\ BeginShutdown /\ UNCHANGED alarm
Close == FinishShutdown /\ UNCHANGED alarm
Advance ==
    \/ Submit \/ Upload \/ Refuse \/ Park \/ Stop
    \/ \E failed \in BOOLEAN : RetireAlarm(failed)
    \/ LateAlarm \/ Pickup \/ Notify \/ Complete \/ Drain \/ Close
    \/ (send.phase = "Done" \/ alarm = "lost") /\ UNCHANGED allVars
Run == Begin /\ [][Advance]_allVars /\ WF_allVars(Advance)
StillReportable == alarm # "lost"
StoppedOnce == send.stopped =>
    /\ send.receipt = "Temporary" /\ send.result = "Stopped" /\ send.entries = {1}
    /\ send.ticket = (send.phase = "Reporting")
Drained == <>(send.phase = "Done" /\ shutdown # "Draining")
Permit == IF send.ticket THEN "held" ELSE "free"
Delivery == IF send.phase = "Done" /\ send.receipt = "Temporary" THEN "cancelled-451" ELSE "missing"

\* The reporter may take a stopped ticket only after withdrawal. The alarm
\* itself may still arrive, including after the reporter has finished.
WithdrawalFirst == send.stopped /\ alarm = "waiting" => send.phase = "Reporting"
LateAlarmHarmless == [][alarm = "retired" /\ alarm' = "late" => UNCHANGED vars]_allVars
=============================================================================
