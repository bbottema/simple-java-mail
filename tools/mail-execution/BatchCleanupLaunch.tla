----------------------------- MODULE BatchCleanupLaunch -----------------------------
EXTENDS Naturals
CONSTANTS KeepFailure, GuardLauncher

\* Two launch attempts. The first is refused by Thread.start. Existing
\* views identify that attempt. Close later retries without reopening entry.
VARIABLES phase, admission, attempt, first, second, launcher
vars == <<phase, admission, attempt, first, second, launcher>>

Init ==
    /\ phase = "idle" /\ admission = "open" /\ attempt = 0
    /\ launcher = "idle"
    /\ first = "absent" /\ second = "absent"

Claim ==
    /\ phase \in {"idle", "retryable"} /\ attempt < 2
    /\ phase' = "starting" /\ admission' = "sealed" /\ attempt' = attempt + 1
    /\ launcher' = "constructing"
    /\ first' = IF attempt = 0 THEN "pending" ELSE first
    /\ second' = IF attempt = 1 THEN "pending" ELSE second

\* Only the launcher can start the worker. A callback during construction
\* that closes this same executor cannot wait for the worker to finish.
CallClose ==
    /\ phase = "starting" /\ launcher = "constructing"
    /\ launcher' = IF GuardLauncher THEN "refused" ELSE "blocked"
    /\ UNCHANGED <<phase, admission, attempt, first, second>>

Reject ==
    /\ launcher # "blocked" /\ UNCHANGED launcher
    /\ phase = "starting" /\ attempt = 1
    /\ phase' = "retryable"
    /\ first' = IF KeepFailure THEN "failed" ELSE "pending"
    /\ UNCHANGED <<admission, attempt, second>>

Launch ==
    /\ launcher # "blocked" /\ UNCHANGED launcher
    /\ phase = "starting" /\ attempt = 2
    /\ phase' = "running"
    /\ UNCHANGED <<admission, attempt, first, second>>

Drain ==
    /\ phase = "running"
    /\ phase' = "closed" /\ second' = "complete"
    /\ UNCHANGED <<admission, attempt, first, launcher>>

Next == Claim \/ CallClose \/ Reject \/ Launch \/ Drain \/ (phase = "closed" /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Claim) /\ WF_vars(Reject) /\ WF_vars(Launch) /\ WF_vars(Drain)

Producer ==
    /\ (first = "pending" => attempt = 1 /\ phase = "starting")
    /\ (second = "pending" => attempt = 2 /\ phase \in {"starting", "running"})
LauncherFree == launcher # "blocked"
Sealed == attempt > 0 => admission = "sealed"
Recovered == <>(first = "failed" /\ second = "complete" /\ phase = "closed")
NoRetryWitness == ~(attempt = 2 /\ first = "failed" /\ phase = "running" /\ launcher = "refused")
====================================================================================
