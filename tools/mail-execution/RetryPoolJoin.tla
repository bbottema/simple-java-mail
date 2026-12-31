----------------------------- MODULE RetryPoolJoin -----------------------------
EXTENDS ExecutionDependencies
CONSTANT Rule
ASSUME Arrangement = "retry" /\ CloseMode = "async" /\ OtherWork /\ Fault = "none"
VARIABLES sender, holder, turn, peer, spare, connected, bumped, second, parked, fits
Rate == INSTANCE RatePoolJoin WITH Fault <- Rule
rateVars == <<sender, holder, turn, peer, spare, connected, bumped, second, parked, fits>>
allVars == <<vars, rateVars>>
Retrying == retried /\ phase["otherSend"] = "usingB"
Settled == Rate!Settled
\* B admitted the holder before this run. A competing claim can enter
\* while B is open. Both must return before B drains. The newsletters
\* use a different Mailer sharing the rate group, so B never drains them.
ReadyToDrain == Rate!BorrowersDone \/ Rule = "detach"
Initial == Init /\ Rate!Init
\* The first refusal parks the operation. Only the resumed worker borrows
\* again. The other send's observer may have started closing B meanwhile.
Lifecycle ==
    /\ (\/ \E s \in Sends : Admit(s) \/ Enqueue(s) \/ Start(s) \/ Retain(s) \/ Finish(s)
        \/ Park \/ Due \/ Resume \/ CallClose \/ (ReadyToDrain /\ Drain) \/ Terminate \/ Return
        \/ Accept("observed")
        \/ (Settled /\ Accept("otherSend")))
    /\ UNCHANGED rateVars
Pool ==
    /\ (Retrying \/ (Settled /\ Rule # "freeze") \/ (retried /\ Rule = "early"))
    /\ Rate!Work /\ UNCHANGED vars
External ==
    /\ Retrying /\ ~Settled
    /\ (\/ Rule \notin {"success","second","freeze"} /\ Rate!StopWaiting
        \/ shutdown = "open" /\ Rate!Compete)
    /\ UNCHANGED vars
Noise == Other /\ UNCHANGED rateVars
Step == Lifecycle \/ Pool \/ External \/ Noise
Check == Initial /\ [][Step]_allVars /\ WF_allVars(Lifecycle) /\ WF_allVars(Pool) /\ WF_allVars(Noise)
RetrySafe == Safe /\ CorrectLifetime /\ Rate!TurnKept /\ Rate!NoStrandedPeer
Drained == shutdown \in {"terminating","closed"} => Rate!BorrowersDone
RetryFinishes == <>(Complete /\ shutdown = "closed" /\ Settled /\ Rate!BorrowersDone /\ Rate!PeersDone)
NoLaterGrant == ~(shutdown = "closed" /\ sender = "done" /\ second = "waiting")
NoWaitingDuringDrain == ~(Retrying /\ sender = "sleep" /\ shutdown = "draining")
\* A due alarm and a queued handoff still have no worker to borrow on.
\* Other borrowers and newsletters may finish after the sender leaves.
WorkerBeforeBorrow == [][sender' # sender =>
    retried /\ phase["otherSend"] = "usingB"]_allVars
RetryRateGrants == Rate!RateGrants
=============================================================================
