----------------------------- MODULE SharedClose -----------------------------
EXTENDS Naturals, FiniteSets

\* Two inline callbacks on A's two workers. Their targets borrow A's
\* executor. Each target has one asynchronous send (or an independent
\* synchronous call). A blocked callback can return only after shutdown,
\* interruption, or a refusal of the blocking request.
CONSTANTS Mode, Fault
ASSUME /\ Mode \in {"same", "siblings", "sync", "interrupt", "withdraw", "race", "draining", "callbacks"}
       /\ Fault \in {"none", "perTarget", "split", "leaked", "rejectFirst", "active", "repeat", "countOnly"}

Workers == {1, 2}
Targets == IF Mode = "same" THEN {"B"} ELSE {"B", "C"}
Target(i) == IF i = 1 \/ Mode = "same" THEN "B" ELSE "C"
VARIABLES call, work, closing, permits
vars == <<call, work, closing, permits>>
Waiting == {i \in Workers : call[i] = "waiting"}
Returned == {i \in Workers : call[i] \in {"returned", "refused", "interrupted"}}
Pending(b) == work[b] \in {"admitted", "queued", "running", "reporting"}
Counts(i) == Pending(Target(i)) \/ (Fault = "active" /\ work[Target(i)] = "sync")
\* A withdrawn operation may release demand while the close caller is
\* still waiting. WorkerWaitGraph also tracks indirect dependencies.
Competitors(i) == {j \in permits : Counts(j) /\ (Fault # "perTarget" \/ Target(j) = Target(i))}
\* In the callback case worker 1 reports C while closing B, and worker 2
\* reports B while closing C. A third, idle worker cannot finish either report.
Limit == IF Mode = "callbacks" THEN 3 ELSE 2
Cycle(i) == Mode = "callbacks" /\ (3 - i) \in Waiting
Room(i) == ~Counts(i)
            \/ /\ Fault # "rejectFirst" /\ Cardinality(Competitors(i)) < Limit - 1
               /\ (Fault = "countOnly" \/ ~Cycle(i))
            \/ (Fault = "repeat" /\ Target(i) \in closing)

Init ==
    /\ call = [i \in Workers |-> "inside"]
    /\ work = [b \in Targets |->
        IF Mode = "callbacks" THEN "reporting"
        ELSE IF b = "C" /\ Mode = "sync" THEN "sync"
        ELSE IF b = "C" /\ Mode = "race" THEN "new" ELSE "admitted"]
    /\ closing = IF Mode = "draining" THEN Targets ELSE {}
    /\ permits = {}

\* B's claim precedes the close. C's admission can also lose to it.
Admit(b) ==
    /\ work[b] = "new"
    /\ work' = [work EXCEPT ![b] = IF b \in closing THEN "declined" ELSE "admitted"]
    /\ UNCHANGED <<call, closing, permits>>
Queue(b) ==
    /\ work[b] = "admitted"
    /\ work' = [work EXCEPT ![b] = "queued"]
    /\ UNCHANGED <<call, closing, permits>>
Start(b) ==
    /\ work[b] = "queued"
    /\ Cardinality(Returned) > Cardinality({t \in Targets : work[t] = "running"})
    /\ work' = [work EXCEPT ![b] = "running"]
    /\ UNCHANGED <<call, closing, permits>>
Finish(b) ==
    /\ (work[b] \in {"running", "sync"}
        \/ (work[b] = "reporting" /\ (IF b = "B" THEN 2 ELSE 1) \in Returned))
    /\ work' = [work EXCEPT ![b] = "done"]
    /\ UNCHANGED <<call, closing, permits>>
Withdraw ==
    /\ Mode = "withdraw" /\ work["B"] \in {"admitted", "queued"}
    /\ work' = [work EXCEPT !["B"] = "done"]
    /\ UNCHANGED <<call, closing, permits>>

\* Each call, including one joining an existing drain, checks whether
\* the target needs a worker. Reservation and closing entry are atomic.
CanCall(i) ==
    /\ call[i] = "inside"
    /\ (Mode # "interrupt" \/ i = 1 \/ call[1] = "interrupted")
Reject(i) ==
    /\ CanCall(i) /\ ~Room(i)
    /\ call' = [call EXCEPT ![i] = "refused"]
    /\ UNCHANGED <<closing, permits, work>>
CheckOnly(i) ==
    /\ Fault = "split" /\ CanCall(i) /\ Room(i)
    /\ call' = [call EXCEPT ![i] = "checked"]
    /\ UNCHANGED <<closing, permits, work>>
Wait(i) ==
    /\ (IF Fault = "split" THEN call[i] = "checked" ELSE CanCall(i) /\ Room(i))
    /\ call' = [call EXCEPT ![i] = "waiting"]
    /\ closing' = closing \cup {Target(i)}
    /\ permits' = IF Counts(i) THEN permits \cup {i} ELSE permits
    /\ UNCHANGED work
Leave(i) ==
    /\ call[i] = "waiting"
    /\ LET stop == Mode = "interrupt" /\ i = 1 IN
       /\ (stop \/ work[Target(i)] \in {"done", "declined", "new"})
       /\ call' = [call EXCEPT ![i] = IF stop THEN "interrupted" ELSE "returned"]
       /\ permits' = IF stop /\ Fault = "leaked" THEN permits ELSE permits \ {i}
    /\ UNCHANGED <<closing, work>>

WorkerStep(i) == Reject(i) \/ CheckOnly(i) \/ Wait(i) \/ Leave(i)
SendStep(b) == Admit(b) \/ Queue(b) \/ Start(b) \/ Finish(b)
Move == UNCHANGED vars \/ (\E i \in Workers : WorkerStep(i)) \/ (\E b \in Targets : SendStep(b)) \/ Withdraw
Run == Init /\ [][Move]_vars
       /\ \A i \in Workers : WF_vars(WorkerStep(i))
       /\ \A b \in Targets : WF_vars(SendStep(b))

\* Test useful service as well as avoiding deadlock. A refusal must have
\* a live competitor and an actual dependency at the time of the decision.
AllowedRefusal == \A i \in Workers :
    (call[i] # "refused" /\ call'[i] = "refused") =>
        (Pending(Target(i)) /\ \E j \in Workers : j # i /\ call[j] = "waiting" /\ j \in permits /\ Pending(Target(j)))
NoUnnecessaryRefusal == [][AllowedRefusal]_vars
NoLostPermit == permits \subseteq Waiting
Settles == <>(Returned = Workers /\ permits = {} /\
             \A b \in Targets : work[b] \in {"done", "declined"})
NoConcurrentWait == ~(\E i \in Workers : call[i] = "refused" /\ Cardinality(Waiting) = 1)
NoInterruptedWait == ~(call[1] = "interrupted" /\ call[2] = "waiting")
NoClosedEntry == ~("C" \in closing /\ work["C"] = "declined")

\* The first caller still occupies its worker while the other one hears
\* the refusal. Only after inspecting both states may the latter leave.
FirstCaller == call[1]
SecondCaller == call[2]
BothDone == IF (\A b \in Targets : work[b] = "done") /\ Returned = Workers /\ permits = {} THEN "finished" ELSE "outstanding"
\* The caller can observe a refusal or a successful close before a
\* later task starts. Check entry and return on their own transitions.
WorkerOutcome == [][(\A i \in Workers :
    /\ (call[i] # "waiting" /\ call'[i] = "waiting" =>
        /\ closing' = closing \cup {Target(i)}
        /\ (i \in permits' <=> work[Target(i)] \in {"admitted","queued","running","reporting"}))
    /\ (call[i] # "refused" /\ call'[i] = "refused" => closing' = closing)
    /\ (call[i] # "interrupted" /\ call'[i] = "interrupted" =>
        call[i] = "waiting" /\ Mode = "interrupt" /\ i = 1)
    /\ (call[i] # "returned" /\ call'[i] = "returned" =>
        /\ work[Target(i)] \in {"new","done","declined"}
        /\ ~(Mode = "interrupt" /\ i = 1)))]_vars
AdmissionOrder == [][(\A b \in Targets :
    (work[b] = "new" /\ work'[b] # "new") =>
        work'[b] = IF b \in closing THEN "declined" ELSE "admitted")]_vars
=============================================================================
