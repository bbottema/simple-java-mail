---------------------- MODULE ExecutionDependencies ----------------------
EXTENDS Naturals, Sequences, FiniteSets

\* Two sends, one worker and one queue slot per built-in executor. B can
\* borrow A's worker. Only the result observer of "observed" calls close.
CONSTANTS Arrangement, CloseMode, OtherWork, Fault
ASSUME /\ Arrangement \in {"self", "separate", "borrowed", "accepted", "retry",
                            "borrowerSelf", "owner", "idle", "overlap"}
       /\ CloseMode \in {"wait", "async"} /\ OtherWork \in BOOLEAN
       /\ Fault \in {"none", "forgetExecutor", "skipGuard", "skipWorker", "skipOperation",
                     "noTermination", "earlyReturn", "dropOwner", "unguarded", "queueOnly"}

Sends == {"otherSend", "observed"}
Delegated == Arrangement \in {"accepted", "retry"}
Reverse == Arrangement \in {"borrowerSelf", "owner"}
Borrowing == Reverse \/ Arrangement \in {"borrowed", "idle", "overlap"}
Target == IF Arrangement \in {"self", "owner"} THEN "A" ELSE "B"
Owner(s) == IF Delegated THEN "A"
            ELSE IF Reverse THEN (IF s = "observed" THEN "B" ELSE "A")
            ELSE IF s = "observed" THEN "A" ELSE "B"

VARIABLES executorB, phase, queue, retained, retried, observer, shutdown, other
vars == <<executorB, phase, queue, retained, retried, observer, shutdown, other>>
Worker(s) == IF Owner(s) = "A" THEN "A" ELSE executorB
Active(s) == phase[s] \notin {"new", "done"}
OnWorker(s) == phase[s] \in {"running", "usingB", "reporting"}
HoldsTarget(s) == (Active(s) /\ Owner(s) = Target) \/ (Target = "B" /\ s \in retained)
Queued(s) == s \in {queue[i] : i \in 1..Len(queue)}
InUse(e) == {s \in Sends : Worker(s) = e /\ OnWorker(s)}
Buffered(e) == {s \in Sends : Worker(s) = e /\ Queued(s)}
PlacesUsed(e) == Cardinality({s \in Sends :
    Worker(s) = e /\ (OnWorker(s) \/ Queued(s) \/ phase[s] = "handoff")})

Init ==
    /\ executorB \in (IF Fault = "forgetExecutor" THEN {"A", "B"}
                      ELSE IF Borrowing THEN {"A"} ELSE {"B"})
    /\ phase = [s \in Sends |-> "new"] /\ queue = <<>> /\ retained = {}
    /\ retried = FALSE /\ observer = "absent" /\ shutdown = "open" /\ other = 0

\* Hold the first SMTP reply while the second send enters. Reverse the
\* borrowing direction only after the control send has finished.
Arrival(s) ==
    CASE Delegated -> s = "otherSend" \/ phase["otherSend"] = "usingB"
      [] Reverse \/ Arrangement = "idle" -> s = "otherSend" \/ phase["otherSend"] = "done"
      [] OTHER -> s = "observed" \/ observer = "inside"

Admit(s) ==
    /\ phase[s] = "new" /\ Arrival(s) /\ shutdown = "open"
    /\ phase' = [phase EXCEPT ![s] = "admitted"]
    /\ UNCHANGED <<executorB, queue, retained, retried, observer, shutdown, other>>

\* Lifecycle admission precedes physical handoff. After parking, the
\* dispatcher can hold an admitted place while waiting for queue pickup.
Enqueue(s) ==
    /\ phase[s] \in {"admitted", "handoff"} /\ Buffered(Worker(s)) = {}
    /\ phase' = [phase EXCEPT ![s] = "queued"]
    /\ queue' = Append(queue, s)
    /\ UNCHANGED <<executorB, retained, retried, observer, shutdown, other>>

Start(s) ==
    /\ Queued(s) /\ InUse(Worker(s)) = {}
    /\ queue' = SelectSeq(queue, LAMBDA t : t # s)
    /\ phase' = [phase EXCEPT ![s] = "running"]
    /\ UNCHANGED <<executorB, retained, retried, observer, shutdown, other>>

\* A's failed setup selects B before provider entry. The retry already
\* holds B's participation and may resume while B is draining.
Retain(s) ==
    /\ Delegated /\ phase[s] = "running"
    /\ (shutdown = "open" \/ s \in retained)
    /\ retained' = IF Fault = "dropOwner" /\ retried /\ s = "otherSend"
                   THEN {} ELSE retained \cup {s}
    /\ phase' = [phase EXCEPT ![s] = "usingB"]
    /\ UNCHANGED <<executorB, queue, retried, observer, shutdown, other>>

FirstReply == Delegated /\ phase["otherSend"] = "usingB" /\ ~retried
Park ==
    /\ FirstReply /\ Arrangement = "retry" /\ Queued("observed")
    /\ phase' = [phase EXCEPT !["otherSend"] = "timer"]
    /\ UNCHANGED <<executorB, queue, retained, retried, observer, shutdown, other>>

Due ==
    /\ phase["otherSend"] = "timer"
    /\ phase' = [phase EXCEPT !["otherSend"] = "due"]
    /\ UNCHANGED <<executorB, queue, retained, retried, observer, shutdown, other>>

Resume ==
    /\ phase["otherSend"] = "due" /\ PlacesUsed("A") < 2
    /\ phase' = [phase EXCEPT !["otherSend"] = "handoff"] /\ retried' = TRUE
    /\ UNCHANGED <<executorB, queue, retained, observer, shutdown, other>>

\* Terminal cleanup drops the route before the inline result observer.
\* The initiating operation and its worker still owe that observer a return.
Accept(s) ==
    /\ phase[s] = (IF Delegated THEN "usingB" ELSE "running")
    /\ ((s = "otherSend" /\ FirstReply) => (Queued("observed") /\ Arrangement = "accepted"))
    /\ phase' = [phase EXCEPT ![s] = "reporting"]
    /\ retained' = retained \ {s}
    /\ observer' = IF s = "observed" THEN "inside" ELSE observer
    /\ UNCHANGED <<executorB, queue, retried, shutdown, other>>

\* In this one-worker configuration even the first dependent waiter would
\* consume the last worker. SharedClose checks competition across workers.
Dependent ==
    /\ Target = "B" /\ executorB = Worker("observed") /\ Owner("otherSend") = "B"
    /\ IF Fault = "queueOnly" THEN Queued("otherSend") ELSE Active("otherSend")
Guarded ==
    \/ Fault # "skipOperation" /\ HoldsTarget("observed")
    \/ Fault # "skipWorker" /\ Target = Worker("observed")
    \/ Fault \notin {"unguarded", "forgetExecutor"} /\ Dependent

CallClose ==
    /\ observer = "inside" /\ phase["otherSend"] # "new"
    /\ (Arrangement = "borrowed" => Queued("otherSend"))
    /\ IF CloseMode = "wait" /\ Fault # "skipGuard" /\ Guarded
       THEN /\ observer' = "rejected" /\ UNCHANGED shutdown
       ELSE /\ shutdown' = "draining"
            /\ observer' = IF CloseMode = "wait" THEN "waiting" ELSE "async"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, other>>

Drain ==
    /\ shutdown = "draining" /\ \A s \in Sends : ~HoldsTarget(s)
    /\ shutdown' = "terminating"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, observer, other>>

\* A borrower never shuts down its supplied executor. Its owner must await
\* the physical worker, even after its own logical operations have left.
Terminate ==
    /\ shutdown = "terminating"
    /\ (Fault = "noTermination" \/ (InUse(Target) = {} /\ Buffered(Target) = {}))
    /\ shutdown' = "closed"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, observer, other>>

Return ==
    /\ observer \in {"async", "rejected"}
       \/ (observer = "waiting" /\ (shutdown = "closed" \/ Fault = "earlyReturn"))
    /\ observer' = "returned"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, shutdown, other>>

Finish(s) ==
    /\ phase[s] = "reporting" /\ (s = "observed" => observer = "returned")
    /\ phase' = [phase EXCEPT ![s] = "done"]
    /\ UNCHANGED <<executorB, queue, retained, retried, observer, shutdown, other>>

Other ==
    /\ OtherWork /\ other' = 1 - other
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, observer, shutdown>>

Complete == (\A s \in Sends : phase[s] = "done") /\ shutdown \in {"closed", "open"}
Advance ==
    \/ \E s \in Sends : Admit(s) \/ Enqueue(s) \/ Start(s) \/ Retain(s) \/ Accept(s) \/ Finish(s)
    \/ Park \/ Due \/ Resume \/ CallClose \/ Drain \/ Terminate \/ Return \/ Other
    \/ Complete /\ UNCHANGED vars

Run ==
    /\ Init /\ [][Advance]_vars
    /\ \A s \in Sends :
          /\ WF_vars(Admit(s)) /\ WF_vars(Enqueue(s)) /\ WF_vars(Start(s))
          /\ WF_vars(Retain(s)) /\ WF_vars(Accept(s)) /\ WF_vars(Finish(s))
    /\ WF_vars(Park) /\ WF_vars(Due) /\ WF_vars(Resume)
    /\ WF_vars(CallClose) /\ WF_vars(Drain) /\ WF_vars(Terminate) /\ WF_vars(Return) /\ WF_vars(Other)

\* Derive demand from the send's phase independently of the retention
\* record used by Drain. A resumed retry can still be using B.
NeedsB(s) == Delegated /\ (phase[s] = "usingB" \/
    (s = "otherSend" /\ (phase[s] \in {"timer", "due"} \/
        (retried /\ phase[s] \in {"handoff", "queued", "running"}))))
CorrectLifetime == retained = {s \in Sends : NeedsB(s)}
CloseMeansDrained == (observer = "returned" /\ CloseMode = "wait" /\ shutdown # "open") => shutdown = "closed"
WorkerTerminated == shutdown = "closed" => InUse(Target) = {} /\ Buffered(Target) = {}
ExpectedGuard == Arrangement \in {"owner", "borrowerSelf", "self", "borrowed", "overlap"}
ProperRefusal == (observer = "rejected" => (ExpectedGuard /\ CloseMode = "wait" /\ shutdown = "open"))
                 /\ (observer = "returned" /\ shutdown = "open" => ExpectedGuard /\ CloseMode = "wait")
ExecutionSafe ==
    /\ \A e \in {"A", "B"} : Cardinality(InUse(e)) <= 1 /\ Cardinality(Buffered(e)) <= 1 /\ PlacesUsed(e) <= 2
    /\ \A s \in Sends : Queued(s) <=> phase[s] = "queued"
    /\ (shutdown = "closed" => \A s \in Sends : ~HoldsTarget(s))
    /\ (retried => Arrangement = "retry")
Safe == ExecutionSafe /\ (observer = "waiting" => OnWorker("observed"))

ObserverReturns == <>(observer = "returned")
EachSendFinishes == \A s \in Sends : <>(phase[s] = "done")
CloseSettles == (shutdown = "draining") ~> (shutdown = "closed")
NoSelfCloseRefusal == ~(observer = "rejected" /\ shutdown = "open")
NoDrainWitness == ~(observer = "waiting" /\ shutdown = "draining" /\ OnWorker("otherSend"))
NoTerminationWitness == ~(observer = "async" /\ shutdown = "terminating" /\ OnWorker("observed"))
NoHandoffWitness == ~(phase["otherSend"] = "handoff" /\ Queued("observed"))
NoAdmissionWitness == ~(observer = "rejected" /\ phase["otherSend"] = "admitted")

PeerState == phase["otherSend"]
CloseResult == CASE observer = "rejected" -> "rejected"
                 [] shutdown \in {"draining", "terminating"} -> "pending"
                 [] OTHER -> shutdown
FinalState == IF Complete THEN shutdown ELSE "incomplete"
\* Starting termination is already too early if the worker-exit check
\* merely postpones a visible completion. Use the send phases at drain.
DrainedBeforeTermination == shutdown \in {"terminating","closed"} =>
    \A s \in Sends :
        /\ Owner(s) = Target => phase[s] \in {"new","done"}
        /\ Target = "B" => ~NeedsB(s)
CloseDecision == [][(observer = "inside" /\ observer' # "inside") =>
    /\ (observer' = "rejected" <=> (ExpectedGuard /\ CloseMode = "wait"))
    /\ (observer' = "async" <=> CloseMode = "async")
    /\ (observer' = "waiting" <=> (~ExpectedGuard /\ CloseMode = "wait"))
    /\ (shutdown' = IF ExpectedGuard /\ CloseMode = "wait" THEN "open" ELSE "draining")]_vars
=============================================================================
