---- MODULE DaemonAdmission ----
EXTENDS Naturals, FiniteSets, DaemonAdmissionDecision

(* 1 and 2 are new identities. Observer 3 uses identity 1, with either
   identical or changed content. The ledger study also reads a later handle
   directly, without another network connection. One command can wait. *)
CONSTANTS Slots, Workers, Fault
ASSUME Slots \in {2, 3} /\ Workers \in {1, 2}
       /\ Fault \in {"none", "duplicate", "overwrite", "release", "cross", "expired", "stale"}
Identities == 1..2
Observers == 1..3
Id(o) == IF o = 3 THEN 1 ELSE o

VARIABLES owner, free, job, result, stopped, drained, gone, control, retained, later
vars == <<owner, free, job, result, stopped, drained, gone, control, retained, later>>
Init ==
    /\ owner = [o \in Observers |-> [phase |-> "fresh", submitted |-> FALSE,
                                    captured |-> "none", observed |-> "none",
                                    afterEviction |-> FALSE, reply |-> "none"]]
    /\ free = Slots
    /\ job = [i \in Identities |-> "none"]
    /\ result = [i \in Identities |-> "absent"]
    /\ stopped = FALSE /\ drained = FALSE /\ gone = FALSE /\ control = FALSE /\ retained = "first" /\ later = "none"

(* transferExecutionRequest holds admissionGate through all three decisions.
   Stop and application admission cannot interleave. A worker already
   admitted may still complete. Reply capacity counts queued owners too.
   Immediate refusals in Reserve, Change and Reject combine the intake
   decision with the attempted response and close. Only a transferred
   channel has a separate reply owner, answer and release. *)
GateOpen == \A o \in Observers : owner[o].phase \notin {"reserved", "registered"}
Held == {o \in Observers : owner[o].phase \notin {"fresh", "closed"}}
Reserve(o) ==
    /\ GateOpen /\ owner[o].phase = "fresh" /\ (o # 3 \/ result[1] # "absent")
    /\ LET decision == TransferDecision(~stopped, free > 0) IN
       IF decision = "reserve"
       THEN /\ owner' = [owner EXCEPT ![o].phase = "reserved"] /\ free' = free - 1
       ELSE /\ owner' = [owner EXCEPT ![o].phase = "closed", ![o].reply = decision]
            /\ UNCHANGED free
    /\ UNCHANGED <<job, result, stopped, drained, gone, control, retained, later>>

Register(o) ==
    /\ owner[o].phase = "reserved"
    /\ owner' = [owner EXCEPT ![o].phase = "registered",
                             ![o].captured = CASE o = 1 -> "first" [] o = 2 -> "second"
                                              [] OTHER -> IF Fault = "stale" THEN "first" ELSE retained]
    /\ result' = IF o = 3 THEN result ELSE [result EXCEPT ![o] = "pending"]
    /\ UNCHANGED <<free, job, stopped, drained, gone, control, retained, later>>

Change ==
    /\ owner[3].phase = "reserved"
    /\ owner' = [owner EXCEPT ![3].phase = "closed", ![3].reply = "changed"]
    /\ free' = free + 1
    /\ UNCHANGED <<job, result, stopped, drained, gone, control, retained, later>>

Enqueue(o) ==
    /\ owner[o].phase = "registered"
    /\ owner' = [owner EXCEPT ![o].phase = "queued"]
    /\ UNCHANGED <<free, job, result, stopped, drained, gone, control, retained, later>>

(* An injected enqueue rejection after registration, distinct from a full
   semaphore. Only the NEW owner's ledger future can be refused. *)
Reject(o) ==
    /\ owner[o].phase = "registered"
    /\ owner' = [owner EXCEPT ![o].phase = "closed", ![o].reply = "rejected"]
    /\ result' = [result EXCEPT ![Id(o)] = OnStop(o # 3, FALSE, @)]
    /\ free' = free + 1
    /\ UNCHANGED <<job, stopped, drained, gone, control, retained, later>>

Occupied == Cardinality({i \in Identities : job[i] \in {"assigned", "running"}})
CanQueue == Occupied < Workers \/ \A i \in Identities : job[i] # "waiting"

(* The private executor does not run handlers inline. A worker can finish
   before execute returns, but the gate excludes STOP until the submitted
   flag is set. Fold the private return into the successful submission. *)
Admit(o) ==
    /\ GateOpen /\ owner[o].phase = "queued"
    /\ LET i == Id(o)
           original == o # 3 \/ (Fault = "duplicate" /\ owner[1].submitted)
           decision == SubmitDecision(~stopped, original, result[i], CanQueue)
       IN /\ owner' = [owner EXCEPT ![o].phase = "observing", ![o].submitted = (decision = "submit")]
          /\ job' = IF decision = "submit"
                    THEN [job EXCEPT ![i] = IF Occupied < Workers THEN "assigned" ELSE "waiting"]
                    ELSE job
          /\ result' = IF decision \in {"refuse", "busy"} THEN [result EXCEPT ![i] = "refused"] ELSE result
    /\ UNCHANGED <<free, stopped, drained, gone, control, retained, later>>

Begin(i) ==
    /\ job[i] = "assigned" \/ (job[i] = "waiting" /\ Occupied < Workers)
    /\ job' = [job EXCEPT ![i] = "running"]
    /\ UNCHANGED <<owner, free, result, stopped, drained, gone, control, retained, later>>

Finish(i) ==
    /\ job[i] = "running"
    /\ job' = [job EXCEPT ![i] = "done"]
    /\ result' = [result EXCEPT ![i] = "success"]
    /\ UNCHANGED <<owner, free, stopped, drained, gone, control, retained, later>>

Lose ==
    /\ job[1] = "running"
    /\ job' = [job EXCEPT ![1] = "lost"]
    /\ UNCHANGED <<owner, free, result, stopped, drained, gone, control, retained, later>>

Disconnect ==
    /\ owner[1].phase = "observing" /\ result[1] = "pending" /\ ~gone
    /\ gone' = TRUE
    /\ UNCHANGED <<owner, free, job, result, stopped, drained, control, retained, later>>

(* READY/STATUS and STOP arrive on the independent intake executor. *)
Control ==
    /\ ~stopped /\ free = 0 /\ ~control /\ control' = TRUE
    /\ UNCHANGED <<owner, free, job, result, stopped, drained, gone, retained, later>>

Stop ==
    /\ GateOpen /\ ~stopped /\ stopped' = TRUE
    /\ result' = [i \in Identities |-> OnStop(TRUE, owner[i].submitted /\ Fault # "overwrite", result[i])]
    /\ UNCHANGED <<owner, free, job, drained, gone, control, retained, later>>

(* Normal executor termination does not imply publication of a result.
   DaemonShutdown also covers expiry of the grace period with work live. *)
Drain ==
    /\ stopped /\ ~drained /\ (\A i \in Identities : job[i] \in {"none", "done", "lost"})
    /\ drained' = TRUE /\ result' = [i \in Identities |-> OnDrain(result[i])]
    /\ UNCHANGED <<owner, free, job, stopped, gone, control, retained, later>>

(* Two successes have the same category but different command output.
   Retain the identity of the future read as well as that category. *)
ReadHandle(o) ==
    CASE Fault = "cross" /\ o = 1 /\ ~gone /\ result[1] = "success" /\ result[2] = "success" -> "second"
      [] Fault = "expired" /\ o = 3 /\ retained = "expired" /\ owner[o].captured = "first" -> retained
      [] OTHER -> owner[o].captured

ReadResult(handle) ==
    CASE handle = "first" -> result[1]
      [] handle = "second" -> result[2]
      [] handle = "ambiguous" -> "ambiguous"
      [] handle = "expired" -> "absent"

Reply(o) ==
    /\ owner[o].phase = "observing" /\ result[Id(o)] # "pending"
    /\ LET handle == ReadHandle(o) IN
       owner' = [owner EXCEPT ![o].phase = "answered", ![o].observed = handle,
                             ![o].afterEviction = (o = 3 /\ retained = "ambiguous"),
                             ![o].reply = IF o = 1 /\ gone THEN "lost" ELSE ReadResult(handle)]
    /\ UNCHANGED <<free, job, result, stopped, drained, gone, control, retained, later>>

Release(o) ==
    /\ GateOpen /\ (owner[o].phase = "answered" \/ (Fault = "release" /\ owner[o].phase = "observing"))
    /\ owner' = [owner EXCEPT ![o].phase = "closed"]
    /\ free' = free + 1
    /\ UNCHANGED <<job, result, stopped, drained, gone, control, retained, later>>

(* The byte cap replaces the ledger pointer, never a future already captured.
   The real byte, entry and clock boundaries are checked with RequestLedger. *)
Evict ==
    /\ ~stopped /\ result[1] = "success" /\ retained = "first"
    /\ retained' = "ambiguous" /\ UNCHANGED later
    /\ UNCHANGED <<owner, free, job, result, stopped, drained, gone, control>>

Revisit ==
    /\ ~stopped /\ retained = "ambiguous" /\ later = "none"
    /\ later' = retained /\ UNCHANGED retained
    /\ UNCHANGED <<owner, free, job, result, stopped, drained, gone, control>>

Expire ==
    (* An already captured handle outlives the ledger entry, even in the reply queue. *)
    /\ ~stopped /\ retained = "ambiguous" /\ later # "none" /\ owner[3].captured # "none"
    /\ retained' = "expired" /\ UNCHANGED later
    /\ UNCHANGED <<owner, free, job, result, stopped, drained, gone, control>>

Advance == Stop \/ Drain \/ Change \/ Lose
        \/ (\E o \in Observers : Register(o) \/ Enqueue(o) \/ Reject(o) \/ Admit(o) \/ Reply(o) \/ Release(o))
        \/ (\E i \in Identities : Begin(i) \/ Finish(i))
Next == Advance \/ (\E o \in Observers : Reserve(o)) \/ Disconnect \/ Control
     \/ Evict \/ Revisit \/ Expire \/ (drained /\ Held = {} /\ UNCHANGED vars)

(* Each event consumes a finite opportunity. Even the optional environment
   steps cannot indefinitely postpone an admitted observer, worker or stop. *)
Run == Init /\ [][Next]_vars /\ WF_vars(Advance)
RepliesDrain == <>[](drained /\ Held = {} /\ free = Slots)
(* In particular, rejecting or closing a duplicate cannot complete or
   replace an existing future, even while the original is still queued. *)
ObserverReadOnly == [][owner[3]' # owner[3] => UNCHANGED <<job, result>>]_vars
OriginalOnly == ~owner[3].submitted
AcceptedSurvives == \A i \in Identities : owner[i].submitted => result[i] # "refused"
Accounting == free \in 0..Slots /\ free + Cardinality(Held) = Slots /\ Occupied <= Workers
           /\ Cardinality({i \in Identities : job[i] = "waiting"}) <= 1
Disposition ==
    \A i \in Identities :
       /\ (job[i] # "none") = owner[i].submitted
       /\ (stopped /\ ~owner[i].submitted => result[i] \in {"refused", "absent"})
       /\ (job[i] \in {"assigned", "waiting", "running"} => result[i] = "pending")
       /\ (job[i] = "done" => result[i] = "success")
       /\ (job[i] = "lost" => result[i] = (IF drained THEN "ambiguous" ELSE "pending"))
ClosedDisposition ==
    \A o \in Observers :
        /\ (owner[o].phase \in {"answered", "closed"}) = (owner[o].reply # "none")
        /\ (owner[o].phase = "answered" => owner[o].observed # "none")
        /\ (owner[o].observed = "none" => owner[o].reply \in {"none", "stopped", "full", "changed", "rejected"})
CapturedOutput ==
    /\ later \in {"none", "ambiguous"}
    /\ \A o \in Observers : owner[o].observed # "none" =>
        /\ owner[o].observed = owner[o].captured
        /\ owner[o].captured \in (CASE o = 1 -> {"first"} [] o = 2 -> {"second"} [] OTHER -> {"first", "ambiguous"})
        /\ owner[o].reply = (IF o = 1 /\ gone THEN "lost"
                             ELSE IF owner[o].captured = "ambiguous" THEN "ambiguous"
                             ELSE result[Id(o)])

(* Check the decision when it takes effect. Comparing the reply with
   a handle captured too early would accept the same mistake twice. *)
Registration == [][
    /\ (owner[3].phase = "reserved" /\ owner'[3].phase = "registered"
        => owner'[3].captured = retained)
    /\ (Change => owner'[3].reply = "changed")
    /\ \A o \in Observers : Reserve(o) =>
        IF stopped THEN owner'[o].reply = "stopped"
        ELSE IF free = 0 THEN owner'[o].reply = "full"
        ELSE owner'[o].phase = "reserved"
]_vars
\* Count work independently of CanQueue. There is one waiting place beyond the workers.
Room == Cardinality({i \in Identities : job[i] \in {"assigned", "running", "waiting"}}) < Workers + 1
AdmissionAvailable == \A i \in Identities :
    GateOpen /\ owner[i].phase = "queued" /\ ~stopped /\ result[i] = "pending" /\ Room => ENABLED Admit(i)
AvailableWork == [][\A i \in Identities :
    (Admit(i) /\ ~stopped /\ result[i] = "pending" /\ Room) =>
        owner'[i].submitted /\ job'[i] = (IF Occupied < Workers THEN "assigned" ELSE "waiting")]_vars
ControlAvailable == ~stopped /\ free = 0 /\ ~control => ENABLED Control

NoSharedReply == ~(gone /\ stopped /\ owner[3].reply = "success" /\ Held = {})
NoQueuedRefusal == ~(stopped /\ control /\ job[1] = "running" /\ owner[2].phase = "queued"
                      /\ result[2] = "refused" /\ owner[3].reply = "full")
NoMissingResult == ~(drained /\ owner[3].reply = "ambiguous" /\ owner[1].reply = "ambiguous")
NoCapturedOutput == ~(owner[3].afterEviction /\ later = "ambiguous" /\ owner[3].reply = "success")
====
