----------------------------- MODULE RetryTurns -----------------------------
EXTENDS SendRetry
CONSTANT Fault
ASSUME Fault \in {"none", "alarm", "task"}

\* The first two submissions receive temporary refusals. An executor may
\* throw after running the second turn and parking its successor.
VARIABLE event
QueueFirst == Publish(TRUE) /\ event' = "none"
Enter == EnterProvider /\ event' = "none"
Refuse == ReplyWith("Temporary") /\ event' = "none"
Park == ReleaseWith(TRUE, TRUE) /\ event' = "none"
Due == TimerResponds(TRUE) /\ event' = "none"
Handoff == CallRetryExecutor /\ event' = "none"
LateThrow == ExecutorResponds(FALSE) /\ event' = "none"

\* The first alarm fired before schedule() returned. Its eventual rejection
\* cannot retire the current ticket. The executor may also retain a runnable
\* and invoke it again when the next handoff arrives.
RunOldAlarm ==
    /\ send.phase = "Parked" /\ send.turn = 3
    /\ IF Fault = "alarm" THEN TimerResponds(FALSE) ELSE UNCHANGED vars
RunOldTask ==
    /\ send.phase = "CallingExecutor" /\ send.turn = 3
    /\ IF Fault = "task" THEN EnterProvider ELSE UNCHANGED vars

\* A separate marker distinguishes a retired callback from a normal turn
\* even when the allowed result is no change to the operation.
turnVars == <<vars, event>>
TurnInit == Init /\ event = "none"

ObsoleteTimer == RunOldAlarm /\ event' = "timer"
ObsoleteCommand == RunOldTask /\ event' = "task"
Advance ==
    \/ QueueFirst \/ Enter \/ Refuse \/ Park \/ Due \/ Handoff \/ LateThrow
    \/ ObsoleteTimer \/ ObsoleteCommand
    \/ UNCHANGED turnVars
Turns == TurnInit /\ [][Advance]_turnVars
ObsoleteAlarm == event = "timer" => send.phase = "Parked" /\ send.ticket
ObsoleteTask == event = "task" => 3 \notin send.entries /\ send.ticket

\* A late reply cannot erase the earlier refusal or release a retained
\* Mailer even when it leaves the next provider entry and ticket alone.
ObsoleteReply == [][event' \in {"timer", "task"} => UNCHANGED vars]_turnVars
=============================================================================
