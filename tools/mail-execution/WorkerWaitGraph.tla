---------------------------- MODULE WorkerWaitGraph ----------------------------
EXTENDS Naturals, FiniteSets
CONSTANT Rule
ASSUME Rule \in {"correct","dropOwner","direct","stale","perCall","forgetRetry"}

\* SharedClose covers the admission race. Here every callback has entered.
\* The numbered callers 1..4 run on one executor. Caller 1 may be inside
\* a nested synchronous send, a retained route or a shutdown launcher.
\* Its participant can have no async submissions of its own.
VARIABLES mode, call, jobs, entries, noise, overlap
vars == <<mode, call, jobs, entries, noise, overlap>>
Modes == {"cycle","retained","released","longCycle","queue","chain","retry",
          "spare","sync","transfer","nested","branches"}
N == CASE mode = "sync" -> 1
       [] mode \in {"longCycle","chain"} -> 3
       [] mode = "branches" -> 4
       [] OTHER -> 2
Callers == 1..N
Ring == mode \in {"cycle","retained","released","longCycle"}
Limit == IF Ring \/ mode \in {"spare","branches"} THEN N+1 ELSE N
\* Nested shutdown launch records two different calls on the same thread.
Worker(i) == IF mode = "nested" THEN 1 ELSE i
Workers(S) == {Worker(i) : i \in S}
Waiting == {i \in Callers : call[i] = "waiting"}
Active == {i \in Callers : call[i] # "left"}

\* In a ring the first caller needs the last one. Otherwise the chain
\* ends at an additional job. In branches, callbacks 1 and 2 both report
\* for A. They close B and C respectively. Each of B and C tries to close A.
Target(i) == CASE mode = "branches" -> IF i <= 2 THEN i+2 ELSE 1
               [] mode = "nested" -> 3+i
               [] i # 1 -> i-1
               [] Ring -> N
               [] OTHER -> 4
Holds(i,t) ==
    /\ i \in Active /\ ~(i = 1 /\ mode = "released")
    /\ t = IF mode = "branches" /\ i = 2 THEN 1 ELSE i
Owes(t) == IF t \in Callers THEN (\E i \in Active : Holds(i,t)) ELSE jobs[t-3] # "done"
Depends(i,t) ==
    IF i = 1 /\ t = 1 /\ mode = "retained" /\ Rule = "dropOwner" THEN FALSE
    ELSE IF i = 1 /\ t = 1 /\ mode = "released" /\ Rule = "stale" THEN TRUE
    ELSE Holds(i,t)
NeedsWorker(t) ==
    IF t \in Callers THEN Ring /\ t = N /\ t \in Active
    ELSE jobs[t-3] = "queued" \/ (jobs[t-3] = "parked" /\ Rule # "forgetRetry")

\* Follow the waits back from a dependent callback. Every step adds
\* callers or reaches a fixed point in at most N iterations.
RECURSIVE Follow(_,_,_)
Follow(edges, blocked, depth) ==
    IF depth = 0 THEN blocked
    ELSE LET more == {j \in edges : \E k \in blocked : Depends(k,Target(j))}
         IN Follow(edges, blocked \cup more, depth-1)
Guard(i) ==
    LET edges == entries \cup {i}
        direct == {j \in edges : NeedsWorker(Target(j))}
        tied == IF Rule = "direct" THEN direct ELSE Follow(edges,direct,N)
        used == IF Rule = "perCall" THEN tied ELSE Workers(tied)
        cycle == \E j \in Follow(edges,{i},N) : Depends(j,Target(i))
    IN cycle \/ Cardinality(used) >= Limit

Init ==
    /\ mode \in Modes
    /\ call = [i \in Callers |-> "inside"] /\ entries = {} /\ noise = 0 /\ overlap = FALSE
    /\ jobs = <<CASE Ring \/ mode = "branches" -> "done" [] mode = "sync" -> "independent"
                  [] mode = "retry" -> "parked" [] OTHER -> "queued",
                IF mode = "nested" THEN "queued" ELSE "done">>
Ask(i) ==
    /\ i \in Callers
    /\ call[i] = "inside"
    /\ (mode # "nested" \/ i = 1 \/ call[1] = "waiting")
    /\ IF Guard(i)
       THEN /\ call' = [call EXCEPT ![i] = "refused"] /\ UNCHANGED entries
       ELSE /\ call' = [call EXCEPT ![i] = "waiting"] /\ entries' = entries \cup {i}
    /\ UNCHANGED <<mode,jobs,noise,overlap>>
Interrupt(i) ==
    /\ mode = "branches" /\ i \in {1,2} /\ i \in Waiting
    /\ call' = [call EXCEPT ![i] = "interrupted"] /\ entries' = entries \ {i}
    \* Remember the ordering for the witness without restricting earlier interruptions.
    /\ overlap' = (call = <<"waiting","waiting","inside","inside">>)
    /\ UNCHANGED <<mode,jobs,noise>>
Leave(i) ==
    /\ i \in Callers
    /\ call[i] \in {"refused","interrupted"} \/ (i \in Waiting /\ ~Owes(Target(i)))
    /\ (IF mode = "nested" /\ i = 1 THEN call[2] = "left" ELSE TRUE)
    /\ call' = [call EXCEPT ![i] = "left"] /\ entries' = entries \ {i}
    /\ UNCHANGED <<mode,jobs,noise,overlap>>
Finish(j) ==
    /\ jobs[j] # "done"
    /\ jobs[j] = "independent" \/ Cardinality(Workers(Active)) < Limit
    /\ jobs' = [jobs EXCEPT ![j] = "done"]
    /\ UNCHANGED <<mode,call,entries,noise,overlap>>
Transfer ==
    /\ mode = "transfer" /\ Waiting = {1} /\ jobs[1] = "queued"
    /\ jobs' = [jobs EXCEPT ![1] = "independent"]
    /\ UNCHANGED <<mode,call,entries,noise,overlap>>
Other == noise' = 1-noise /\ UNCHANGED <<mode,call,jobs,entries,overlap>>
Step == (\E i \in 1..4 : Ask(i) \/ Leave(i) \/ Interrupt(i)) \/ (\E j \in 1..2 : Finish(j)) \/ Transfer \/ Other
Run == /\ Init /\ [][Step]_vars
       /\ \A i \in 1..4 : WF_vars(Ask(i)) /\ WF_vars(Leave(i))
       /\ \A j \in 1..2 : WF_vars(Finish(j))
       /\ WF_vars(Other)

\* Check each decision from its circumstances, independently of the
\* wait records and graph traversal. A later transfer cannot justify
\* taking the last worker now. An independent reporter can release it.
Unsafe(i) ==
    IF mode = "branches"
    THEN (IF i <= 2 THEN i+2 ELSE i-2) \in Waiting
    ELSE /\ Waiting = Callers \ {i}
         /\ mode \in {"cycle","retained","longCycle"}
            \/ (mode \in {"queue","chain","retry","transfer"} /\ jobs[1] \in {"queued","parked"})
Refusal == [][(\A i \in Callers :
    (call[i] = "inside" /\ call'[i] # "inside") => (call'[i] = "refused" <=> Unsafe(i)))]_vars
Recorded == entries = Waiting
EachReturns == <>(Active = {} /\ jobs = <<"done","done">> /\ entries = {})
NoNestedWorkers == ~(mode = "nested" /\ Waiting = Callers /\ jobs = <<"queued","queued">>)
NoTransfer == ~(mode = "transfer" /\ Waiting = Callers /\ jobs[1] = "independent")
NoLongCycle == ~(mode = "longCycle" /\ call = <<"waiting","waiting","refused">>)
NoQueuedChain == ~(mode = "chain" /\ jobs[1] = "queued" /\ call = <<"waiting","waiting","refused">>)
NoTwoBranches == ~(mode = "branches" /\ call = <<"waiting","waiting","refused","refused">>)
NoSplitBranches == ~(mode = "branches" /\ overlap /\ call = <<"interrupted","waiting","waiting","refused">>)
=============================================================================
