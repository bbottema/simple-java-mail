----------------------------- MODULE BatchCleanupLaunch -----------------------------
EXTENDS Naturals
CONSTANTS KeepFailure, GuardLauncher, SealForce

\* Two launch attempts. The first is refused by Thread.start. Existing
\* views identify that attempt. Close later retries without reopening entry.
\* Two callbacks have different leases. The force caller must invalidate
\* both if they are still active, and must leave a prior return alone.
VARIABLES phase, admission, attempt, first, second, launcher, active, force, leases
vars == <<phase, admission, attempt, first, second, launcher, active, force, leases>>

Init ==
    /\ phase = "idle" /\ admission = "open" /\ attempt = 0
    /\ launcher = "idle" /\ active = <<TRUE,TRUE>> /\ force = "none" /\ leases = <<"held","held">>
    /\ first = "absent" /\ second = "absent"

Claim ==
    /\ phase \in {"idle", "retryable"} /\ attempt < 2
    /\ phase' = "starting" /\ admission' = "sealed" /\ attempt' = attempt + 1
    /\ launcher' = "constructing"
    /\ first' = IF attempt = 0 THEN "pending" ELSE first
    /\ second' = IF attempt = 1 THEN "pending" ELSE second
    /\ UNCHANGED <<active, force, leases>>

\* Only the launcher can start the worker. A callback during construction
\* that closes this same executor cannot wait for the worker to finish.
CallClose ==
    /\ phase = "starting" /\ launcher = "constructing"
    /\ launcher' = IF GuardLauncher THEN "refused" ELSE "blocked"
    /\ UNCHANGED <<phase, admission, attempt, first, second, active, force, leases>>

Reject ==
    /\ launcher # "blocked" /\ UNCHANGED launcher
    /\ phase = "starting" /\ attempt = 1
    /\ phase' = "retryable"
    /\ first' = IF KeepFailure THEN "failed" ELSE "pending"
    /\ UNCHANGED <<admission, attempt, second, active, force, leases>>

Launch ==
    /\ launcher # "blocked" /\ UNCHANGED launcher
    /\ phase = "starting" /\ attempt = 2
    /\ phase' = "running"
    /\ UNCHANGED <<admission, attempt, first, second, active, force, leases>>

ReturnOperation(i) ==
    /\ active[i] /\ active' = [active EXCEPT ![i] = FALSE]
    /\ leases' = [leases EXCEPT ![i] = IF @ = "held" THEN "released" ELSE @]
    /\ UNCHANGED <<phase, admission, attempt, first, second, launcher, force>>
Escalate ==
    /\ force = "none" /\ phase \in {"starting", "running", "retiring"}
    /\ force' = IF phase = "retiring" /\ SealForce THEN "joined" ELSE "claimed"
    /\ UNCHANGED <<phase, admission, attempt, first, second, launcher, active, leases>>
\* A callback can return between two invalidations. Only the leases
\* still held when force returns must be discarded by that point.
Discard(i) ==
    /\ force = "claimed" /\ leases[i] = "held"
    /\ leases' = [leases EXCEPT ![i] = "invalid"]
    /\ UNCHANGED <<phase, admission, attempt, first, second, launcher, active, force>>
ReturnForce ==
    /\ force = "claimed" /\ force' = "returned"
    /\ leases' = [i \in 1..2 |-> IF active[i] THEN "invalid" ELSE leases[i]]
    /\ UNCHANGED <<phase, admission, attempt, first, second, launcher, active>>

\* Start closing resources only after accepted work and any escalation
\* have returned. A later caller observes the result of that same cleanup.
BeginRetirement ==
    /\ phase = "running" /\ active = <<FALSE,FALSE>> /\ force # "claimed" /\ phase' = "retiring"
    /\ UNCHANGED <<admission, attempt, first, second, launcher, active, force, leases>>
Drain ==
    /\ phase = "retiring"
    /\ phase' = "closed" /\ second' = "complete"
    /\ UNCHANGED <<admission, attempt, first, launcher, active, force, leases>>

Next == Claim \/ CallClose \/ Reject \/ Launch \/ (\E i \in 1..2 : ReturnOperation(i) \/ Discard(i)) \/ Escalate
        \/ ReturnForce \/ BeginRetirement \/ Drain \/ (phase = "closed" /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Claim) /\ WF_vars(Reject) /\ WF_vars(Launch) /\ WF_vars(Drain)
       /\ (\A i \in 1..2 : WF_vars(ReturnOperation(i))) /\ WF_vars(ReturnForce) /\ WF_vars(BeginRetirement)

Producer ==
    /\ (first = "pending" => attempt = 1 /\ phase = "starting")
    /\ (second = "pending" => attempt = 2 /\ phase \in {"starting", "running", "retiring"})
LauncherFree == launcher \in {"idle", "constructing", "refused"}
Sealed == attempt > 0 => admission = "sealed"
ViewLifetime ==
    /\ (attempt = 1 /\ phase = "starting" => first = "pending")
    /\ (attempt = 2 => first = "failed" /\ second = IF phase = "closed" THEN "complete" ELSE "pending")
ForceSettled == phase \in {"retiring", "closed"} => active = <<FALSE,FALSE>> /\ force # "claimed"
ForceDecision == [][(force = "none" /\ force' # "none") =>
    (force' = IF phase = "retiring" THEN "joined" ELSE "claimed")]_vars
LeaseDisposition == [][(\A i \in 1..2 :
    /\ (leases[i] # "held" => leases'[i] = leases[i])
    /\ (leases[i] = "held" /\ leases'[i] = "released" => ~active'[i])
    /\ (leases[i] = "held" /\ leases'[i] = "invalid" => active[i] /\ force = "claimed")
    /\ (~active'[i] => leases'[i] \in {"released","invalid"})
    /\ (force = "claimed" /\ force' = "returned" /\ active'[i] => leases'[i] = "invalid"))]_vars
\* Invalidating a transport cannot discharge its callback. Even when both
\* leases are invalid, only the returning callback may leave the count.
CallbackLifetime == [][(\A i \in 1..2 :
    /\ (leases[i] = "held" /\ leases'[i] = "invalid" => active' = active)
    /\ (active'[i] # active[i] => active[i] /\ ReturnOperation(i) /\ active'[3-i] = active[3-i]))]_vars
Recovered == <>(first = "failed" /\ second = "complete" /\ phase = "closed")
NoRetryWitness == ~(attempt = 2 /\ first = "failed" /\ phase = "running" /\ launcher = "refused")
NoEarlyForce == [][~(phase = "running" /\ active # <<FALSE,FALSE>> /\ active' = <<FALSE,FALSE>> /\ force = "claimed")]_vars
NoLateJoin == ~(phase = "closed" /\ force = "joined")
NoBothLeases == [][~(phase = "running" /\ leases = <<"held","held">> /\ force = "claimed"
                       /\ force' = "returned" /\ leases' = <<"invalid","invalid">>)]_vars
\* Either callback may leave first, before or after force has invalidated both leases.
AfterForce(i) == phase = "running" /\ force = "returned" /\ active = <<TRUE,TRUE>>
                 /\ ~active'[i] /\ active'[3-i]
BeforeForce(i) == phase = "running" /\ force = "claimed" /\ force' = "returned"
                  /\ leases[i] = "released" /\ leases[3-i] = "held"
NoAfterForce1 == [][~AfterForce(1)]_vars
NoAfterForce2 == [][~AfterForce(2)]_vars
NoBeforeForce1 == [][~BeforeForce(1)]_vars
NoBeforeForce2 == [][~BeforeForce(2)]_vars
====================================================================================
