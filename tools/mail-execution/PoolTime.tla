------------------------------- MODULE PoolTime -------------------------------
EXTENDS Naturals, Sequences
\* Start after selection. Tick independently of the caller's progress.
\* Zero allows one immediate claim with setup under the overall deadline.
CONSTANT Fault
VARIABLES phase, remaining, poolTicks, rateTicks, total, immediate
vars == <<phase, remaining, poolTicks, rateTicks, total, immediate>>
Init == /\ phase = "pool" /\ immediate \in BOOLEAN
        /\ remaining = IF immediate THEN 0 ELSE 3
        /\ poolTicks = 0 /\ rateTicks = 0 /\ total = 5
Live == total > 0 /\ (immediate \/ remaining > 0)
Ignored == \/ Fault = "omit" /\ phase = "waiting"
           \/ Fault = "validate" /\ phase = "validation"
           \/ Fault = "late" /\ phase = "granted"
Pool ==
    /\ Live /\ (phase \in {"setup","pickup"} \/
                 (~immediate /\ phase \in {"pool","validation","waiting","awake","granted"}))
    /\ poolTicks' = poolTicks + 1 /\ total' = total - 1
    /\ remaining' = IF immediate \/ Ignored THEN remaining ELSE remaining - 1
    /\ UNCHANGED <<rateTicks,phase,immediate>>
Advance(old,new) ==
    /\ phase = old /\ phase' = new
    /\ UNCHANGED <<remaining,poolTicks,rateTicks,total,immediate>>
Validate == Live /\ Advance("pool","validation")
Miss == Live /\ Advance("validation", IF immediate THEN "busy" ELSE "waiting")
Wake == Live /\ Advance("waiting","awake")
Reenter == (Live \/ Fault = "expired") /\ Advance("awake","rate")
Rate ==
    /\ Live /\ phase = "rate" /\ rateTicks' = rateTicks + 1
    /\ remaining' = IF Fault = "charge" THEN remaining - 1 ELSE remaining
    /\ total' = IF Fault = "pause" THEN total ELSE total - 1
    /\ UNCHANGED <<phase,poolTicks,immediate>>
Grant ==
    /\ Live /\ phase = "rate" /\ phase' = "granted"
    /\ remaining' = IF Fault = "reset" THEN 3 ELSE remaining
    /\ UNCHANGED <<poolTicks,rateTicks,total,immediate>>
\* Resume passes the send deadline check after a grant. The worker can
\* reach the pool with no borrowing time left. Validate authorizes the
\* first provider check and needs both clocks.
Resume == total > 0 /\ Advance("granted","pool")
\* Expose the two counters independently of the remaining budget. A delayed
\* worker spends a pool tick after Grant, even before it reports Resume.
Ticks(n) == <<"0","1","2","3","4","5">>[n+1]
Remaining == Ticks(remaining)
Measured == Ticks(rateTicks) \o "/" \o Ticks(poolTicks)
Borrow == (Live \/ Fault = "borrow") /\ Advance("validation","setup")
Setup == Live /\ Advance("setup","pickup")
Accept == (Live \/ Fault = "accept") /\ Advance("pickup","done")
\* Until the final handoff, the current owner returns a late lease.
Expire == ~Live /\ phase \notin {"done","busy","expired","returned"}
          /\ Advance(phase, IF phase = "pickup" \/ (phase = "setup" /\ Fault # "drop") THEN "returned" ELSE "expired")
Next == Pool \/ Validate \/ Miss \/ Wake \/ Reenter \/ Rate \/ Grant \/ Resume \/ Borrow \/ Setup \/ Accept \/ Expire
Run == Init /\ [][Next]_vars /\ WF_vars(Expire)
TimeKept == (IF immediate THEN remaining = 0 ELSE remaining + poolTicks = 3)
            /\ total + poolTicks + rateTicks = 5
\* Judge each new authorization by elapsed ticks. Running out of time
\* during work already underway is legal.
BeforeDeadline == poolTicks + rateTicks < 5
WithinBudget == BeforeDeadline /\ (immediate \/ poolTicks < 3)
LiveBorrow == phase = "done" => WithinBudget
StartWithTime == [][(phase # phase' /\ phase' \in {"validation","setup"}) => WithinBudget]_vars
LiveReentry == phase = "rate" => poolTicks < 3
RejoinWithTime == [][(phase = "awake" /\ phase' = "rate") => WithinBudget]_vars
Immediate == immediate => phase \notin {"waiting","awake","rate","granted"} /\ rateTicks = 0
ReturnLate == (phase \in {"setup","pickup"} /\ ~WithinBudget) ~> (phase = "returned")
NoDeadlineFirst == ~(total = 0 /\ remaining > 0)
NoImmediateSetup == ~(immediate /\ phase = "done" /\ poolTicks = 4)
NoImmediateReturn == ~(immediate /\ phase = "returned" /\ poolTicks = 5)
\* Only a zero-wait miss ends as busy. Otherwise expiry needs an
\* exhausted budget. Immediate pickup is a legal option while live.
ExpiryReason ==
    /\ (phase = "busy" => immediate)
    /\ (phase \in {"expired","returned"} => ~WithinBudget)
\* A rate grant is still possible on the last tick of either budget.
CanGrant == phase = "rate" /\ WithinBudget
            => ENABLED (Next /\ phase' = "granted")
\* While the caller waits for a new turn, the overall clock keeps
\* running. Only a live grant can resume the borrowing clock.
GrantWithTime ==
    [][/\ (phase = "rate" /\ phase' = "granted" => WithinBudget)
       /\ (phase = "granted" /\ phase' = "pool" => BeforeDeadline)]_vars
CanAccept == phase = "pickup" /\ WithinBudget => ENABLED (Next /\ phase' = "done")
=============================================================================
