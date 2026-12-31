---------------------------- MODULE PoolCallbackJoin ----------------------------
EXTENDS ExecutionDependencies

\* A's physical pool callback asks to close B. The inherited "observer"
\* records this caller, in place of the ordinary result observer. No send
\* on A is required. Only B admits work. The two executors are independent.
CONSTANTS Scenario, Rule
ASSUME /\ Arrangement = "separate" /\ Fault = "none" /\ ~OtherWork
       /\ Scenario \in {"late", "retiring", "reciprocal", "finished", "independent", "publication"}
       /\ Rule \in {"protected", "snapshot", "startsOnly", "all", "workerOnly"}

VARIABLES route, reverse, decision
extra == <<route, reverse, decision>>
all == <<vars, extra>>
job == "otherSend"
Reciprocal == Scenario = "reciprocal"
Physical == Scenario # "independent"

Initial ==
    /\ Init /\ route = "unknown" /\ reverse = "absent" /\ decision = "none"

Enter ==
    /\ observer = "absent" /\ observer' = "inside"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, shutdown, other, extra>>

\* Use the same admission, handoff, execution and logical drain as the
\* ordinary close model. A send admitted earlier can still choose a route.
Register == Admit(job) /\ UNCHANGED extra
QueueJob == Enqueue(job) /\ UNCHANGED extra
RunJob == Start(job) /\ UNCHANGED extra

\* A competing application initiates shutdown first in the join cases.
BeginDrain ==
    /\ Scenario \in {"retiring", "reciprocal", "finished"}
    /\ shutdown = "open" /\ Active(job) /\ shutdown' = "draining"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, observer, other, extra>>

MayAsk ==
    CASE Scenario \in {"late", "publication"} -> phase[job] # "new"
      [] Scenario = "retiring" -> shutdown = "draining"
      [] Reciprocal -> shutdown \in {"terminating", "closed"}
      [] Scenario = "finished" -> shutdown = "closed"
      [] OTHER -> Active(job)

Refuse ==
    /\ CloseMode = "wait" /\ shutdown # "closed"
    /\ CASE Rule = "all" -> TRUE
         [] Rule = "snapshot" -> route = "pool" /\ Active(job)
         [] Rule = "startsOnly" -> shutdown = "open"
         [] Rule = "workerOnly" -> Physical /\ Scenario # "publication"
         [] OTHER -> Physical

Request ==
    /\ observer = "inside" /\ MayAsk
    /\ decision' = CASE Refuse -> "rejected"
                     [] CloseMode = "async" -> "async"
                     [] OTHER -> "waiting"
    /\ observer' = decision'
    /\ shutdown' = IF Refuse \/ shutdown # "open" THEN shutdown ELSE "draining"
    /\ UNCHANGED <<executorB, phase, queue, retained, retried, other, route, reverse>>

\* The primary outcome can still be unknown when close is called. Only a
\* route through A needs A's allocator or disposal acknowledgement to return.
ChoosePool ==
    /\ Scenario \in {"late", "retiring"} /\ phase[job] = "running"
    /\ route = "unknown" /\ route' = "pool"
    /\ UNCHANGED <<vars, reverse, decision>>
ChooseLocal ==
    /\ phase[job] = "running" /\ route = "unknown" /\ route' = "local"
    /\ UNCHANGED <<vars, reverse, decision>>
Report ==
    /\ route = "local" \/ (route = "pool" /\ observer = "returned")
    /\ (Scenario \in {"retiring", "independent"} => decision # "none")
    /\ (Scenario \in {"reciprocal", "finished"} => shutdown # "open")
    /\ Accept(job) /\ UNCHANGED extra
Release == Finish(job) /\ UNCHANGED extra
LogicalDrain == Drain /\ UNCHANGED extra

\* Both owners can have entered shutdown independently. B's final provider
\* close joins A, whose own physical retirement needs the first callback.
JoinA ==
    /\ Reciprocal /\ shutdown = "terminating" /\ reverse = "absent"
    /\ reverse' = CASE CloseMode = "async" -> "async"
                    [] Rule = "protected" -> "rejected"
                    [] OTHER -> "waiting"
    /\ UNCHANGED <<vars, route, decision>>
LeaveB ==
    /\ reverse \in {"async", "rejected"} \/ (reverse = "waiting" /\ observer = "returned")
    /\ reverse' = "returned" /\ UNCHANGED <<vars, route, decision>>
\* Publishing the workers can invoke a key or class loader. The caller still
\* holds the registry monitor required by the other Mailer's pool cleanup.
Retire ==
    /\ Scenario # "publication" \/ observer = "returned"
    /\ ~Reciprocal \/ reverse = "returned"
    /\ Terminate /\ UNCHANGED extra
LeaveA == Return /\ UNCHANGED extra

Step == Enter \/ Register \/ QueueJob \/ RunJob \/ Request \/ ChoosePool \/ ChooseLocal
        \/ Report \/ Release \/ BeginDrain \/ LogicalDrain \/ JoinA \/ LeaveB \/ Retire \/ LeaveA

\* Each change advances a finite job or a one-shot caller. A stuttering
\* cycle is significant only when no remaining action can make progress.
Check == Initial /\ [][Step]_all /\ WF_all(Step)
Settled == <>(observer = "returned" /\ phase[job] = "done" /\ shutdown \in {"open","closed"})
PoolSafe == ExecutionSafe /\ (decision = "waiting" /\ observer = "returned" => shutdown = "closed")
RefusalKeepsEntry == [][(decision = "none" /\ decision' = "rejected") => shutdown' = shutdown]_all
NoSpuriousRefusal == decision = "rejected" => (Physical /\ CloseMode = "wait" /\ Scenario # "finished")
\* Use the state at the call itself. The target can finish in a reciprocal
\* schedule too. Eventual completion alone could hide a wrong refusal.
RequestContract ==
    [][(decision = "none" /\ decision' # "none") =>
        /\ (decision' = "rejected" <=> (Physical /\ CloseMode = "wait" /\ shutdown # "closed"))
        /\ (decision' = "async" <=> CloseMode = "async")
        /\ (decision' = "rejected" \/ shutdown' # "open")]_all
ReverseContract == (CloseMode = "wait" /\ observer # "returned") => reverse # "waiting"
NoLateRoute == [][~(decision = "rejected" /\ route = "unknown" /\ route' = "pool")]_all
NoAsyncDrain == [][~(decision = "async" /\ route = "unknown" /\ route' = "pool")]_all
ReverseWait == [][(reverse = "absent" /\ reverse' # "absent" /\ CloseMode = "wait" /\ observer # "returned") => reverse' = "rejected"]_all
\* Independent routes can report early. A route using A needs its
\* provider back. Reciprocal cleanup also needs the reverse callback.
CallerHasReturned ==
    /\ (Reciprocal /\ shutdown = "closed" => reverse = "returned")
    /\ (route = "pool" /\ phase[job] \in {"reporting","done"} => observer = "returned")
    /\ (shutdown \in {"terminating","closed"} => phase[job] = "done")
WorkBeforeShutdown == [][
    /\ (phase[job] # "done" /\ phase'[job] = "done" => phase[job] = "reporting" /\ route \in {"local","pool"})
    /\ (phase[job] = "new" /\ phase'[job] # "new" => phase'[job] = "admitted")]_all
=============================================================================
