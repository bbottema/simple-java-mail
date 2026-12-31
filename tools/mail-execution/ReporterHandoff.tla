-------------------------- MODULE ReporterHandoff --------------------------
EXTENDS Naturals, Sequences
\* One or two stopped operations. Withdrawal has already won. Their numbers
\* identify distinct original cancellation objects at every reporting step.
CONSTANT Fault
ASSUME Fault \in {"none", "before", "after", "skip", "late", "inline", "parallel", "replace", "twice", "early", "revive"}
VARIABLES n, call, queue, starter, live, wake, life, atClose, wrapper,
          picked, seen, completed, retired
results == <<picked, seen, completed, retired>>
vars == <<n, call, queue, starter, live, wake, life, atClose, wrapper, results>>
Init ==
    /\ n \in 1..2
    /\ call = [i \in 1..n |-> "held"] /\ queue = <<>>
    /\ starter = 0 /\ live = FALSE /\ wake = FALSE /\ life = "open" /\ atClose = "none"
    /\ wrapper = [i \in 1..n |-> "inert"]
    /\ picked = <<>> /\ seen = <<>> /\ completed = <<>> /\ retired = 0

\* An executor that must first create a thread can throw without ever
\* accepting the report. The submitting operation is already inert.
Reject(i) ==
    /\ i <= n /\ Fault = "before" /\ call[i] = "held" /\ starter = 0 /\ ~live
    /\ call' = [call EXCEPT ![i] = "lost"]
    /\ UNCHANGED <<n, queue, starter, live, wake, life, atClose, wrapper, results>>
Attempts == {"first", "overlap", "later", "retry"}
Place(i) ==
    /\ i <= n /\ call[i] = "held" /\ call' = [call EXCEPT ![i] =
       IF starter # 0 THEN "overlap" ELSE IF wake /\ ~live THEN "later" ELSE "first"]
    /\ queue' = Append(queue, i)
    /\ UNCHANGED <<n, starter, live, wake, life, atClose, wrapper, results>>

\* An outstanding launch occupies the only worker slot even if construction
\* will throw. Another prestart can return without launching anything.
Launch(i) ==
    /\ i <= n /\ call[i] \in Attempts /\ (~live \/ Fault = "parallel") /\ starter = 0 /\ starter' = i
    /\ UNCHANGED <<n, call, queue, live, wake, life, atClose, wrapper, results>>
Join(i) ==
    /\ i <= n /\ call[i] \in Attempts /\ starter # i /\ (live \/ starter # 0)
    /\ call' = [call EXCEPT ![i] = IF @ = "overlap" /\ ~live /\ call[starter] # "retry" THEN "joined" ELSE "returned"]
    /\ UNCHANGED <<n, queue, starter, live, wake, life, atClose, wrapper, results>>
Start ==
    /\ starter # 0 /\ live' = TRUE /\ starter' = 0
    /\ call' = [call EXCEPT ![starter] = IF @ = "retry" THEN "recovered" ELSE IF @ = "later" THEN "rescued" ELSE "started"]
    /\ UNCHANGED <<n, queue, wake, life, atClose, wrapper, results>>
Fail ==
    /\ starter # 0 /\ starter' = 0
    /\ call' = [call EXCEPT ![starter] = IF @ # "retry" /\ Fault # "skip" THEN "retry" ELSE "spent"]
    /\ wake' = (wake \/ call'[starter] = "spent")
    /\ queue' = IF Fault = "after" THEN Tail(queue) ELSE queue
    /\ wrapper' = IF Fault = "revive" THEN [wrapper EXCEPT ![starter] = "restored"] ELSE wrapper
    /\ UNCHANGED <<n, live, life, atClose, results>>
Late(i) ==
    /\ i <= n /\ wrapper[i] \in {"inert", "restored"}
    /\ wrapper' = [wrapper EXCEPT ![i] = IF @ = "inert" THEN "ignored" ELSE "submitted"]
    /\ UNCHANGED <<n, call, queue, starter, live, wake, life, atClose, results>>

\* One reporter takes a task, enters its observer, completes the future,
\* then returns its active operation. Neither producer performs these steps.
Take ==
    /\ queue # <<>> /\ Len(picked) = retired
    /\ (live \/ (Fault = "inline" /\ call[Head(queue)] = "retry"))
    /\ picked' = Append(picked, Head(queue)) /\ queue' = Tail(queue)
    /\ UNCHANGED <<n, call, starter, live, wake, life, atClose, wrapper, seen, completed, retired>>
Notify ==
    /\ Len(seen) < Len(picked) /\ seen' = Append(seen, picked[Len(picked)])
    /\ UNCHANGED <<n, call, queue, starter, live, wake, life, atClose, wrapper, picked, completed, retired>>
Complete ==
    /\ Len(completed) < Len(seen)
    /\ LET token == seen[Len(seen)]
       IN completed' = CASE Fault = "twice" /\ call[token] = "recovered" -> completed \o <<token, token>>
                         [] Fault = "replace" /\ call[token] = "recovered" -> Append(completed, 0)
                         [] OTHER -> Append(completed, token)
    /\ UNCHANGED <<n, call, queue, starter, live, wake, life, atClose, wrapper, picked, seen, retired>>
Retire ==
    /\ retired < Len(completed) /\ retired' = retired + 1
    /\ UNCHANGED <<n, call, queue, starter, live, wake, life, atClose, wrapper, picked, seen, completed>>

\* Shutdown is optional. Its independent worker can start the reporter
\* when the slot is free. Re-arm before checking for another starter.
Shutdown ==
    /\ life = "open" /\ life' = "waiting"
    /\ atClose' = IF wake THEN "later" ELSE IF queue = <<>> /\ ~live THEN "first" ELSE "other"
    /\ UNCHANGED <<n, call, queue, starter, live, wake, wrapper, results>>
Wake ==
    /\ life = "waiting" /\ wake /\ retired < n /\ life' = "helping"
    /\ wake' = (Fault = "late")
    /\ UNCHANGED <<n, call, queue, starter, live, atClose, wrapper, results>>
Assist ==
    /\ life = "helping" /\ live' = (live \/ starter = 0)
    /\ life' = IF Fault = "late" THEN "resetting" ELSE "waiting"
    /\ UNCHANGED <<n, call, queue, starter, wake, atClose, wrapper, results>>
Reset ==
    /\ life = "resetting" /\ life' = "waiting" /\ wake' = FALSE
    /\ UNCHANGED <<n, call, queue, starter, live, atClose, wrapper, results>>
Drain ==
    /\ life = "waiting" /\ (retired = n \/ (Fault = "early" /\ Len(seen) = n))
    /\ life' = "closed"
    /\ UNCHANGED <<n, call, queue, starter, live, wake, atClose, wrapper, results>>

Work == (\E i \in 1..2 : Place(i) \/ Reject(i) \/ Launch(i) \/ Join(i))
        \/ Start \/ Fail \/ Take \/ Notify \/ Complete \/ Retire \/ Wake \/ Assist \/ Reset \/ Drain
Next == Work \/ Shutdown \/ (\E i \in 1..2 : Late(i)) \/ (life = "closed" /\ UNCHANGED vars)
\* Finite attempts. Assume hooks and observers return and enabled workers
\* run. No fairness on shutdown, stale wrappers or a future outside caller.
Run == Init /\ [][Next]_vars /\ WF_vars(Work)

\* Check the actual recorded effects independently of the calls to prestart.
OneReporter == (live => starter = 0) /\ (starter # 0 => call[starter] \in Attempts)
ReportHeld ==
    LET offered == picked \o queue IN
        /\ \A i \in 1..n : (call[i] # "held" <=> \E j \in DOMAIN offered : offered[j] = i)
        /\ \A j \in DOMAIN offered : offered[j] \in 1..n /\ \A k \in 1..(j-1) : offered[j] # offered[k]
StartupHeld == (~live /\ queue # <<>>) =>
    (wake \/ life = "helping" \/ \E i \in 1..n : call[i] \in Attempts)
Inert == \A i \in 1..n : wrapper[i] # "submitted"
OriginalResults ==
    /\ retired <= Len(completed) /\ Len(completed) <= Len(seen)
    /\ Len(seen) <= Len(picked) /\ Len(picked) <= retired + 1
    /\ \A j \in DOMAIN seen : seen[j] = picked[j]
    /\ \A j \in DOMAIN completed : completed[j] = picked[j]
CompleteDrain == life = "closed" => retired = n /\ Len(completed) = n /\ queue = <<>>
ReporterPickup == [][picked' # picked =>
    (live /\ retired = Len(picked) /\ queue # <<>> /\ picked' = Append(picked, Head(queue)))]_vars
\* A pending request for shutdown help does not excuse a later caller
\* from attempting startup. A reservation alone cannot run a report.
LaunchDecision == [][
    /\ (live => live')
    /\ (~live /\ live' =>
        \/ starter # 0 /\ starter' = 0 /\ call'[starter] \in {"started", "recovered", "rescued"}
        \/ starter = 0 /\ life = "helping")
    /\ \A i \in 1..n :
        /\ (call[i] = "held" /\ call'[i] # "held" => call'[i] \in {"first", "overlap", "later"})
        /\ (call[i] \in Attempts /\ call'[i] \in {"returned", "joined"} =>
              live \/ (starter # 0 /\ starter # i))]_vars
RetryOnce == [][(starter # 0 /\ starter' = 0 /\ ~live') =>
    IF call[starter] # "retry" THEN call'[starter] = "retry" ELSE call'[starter] = "spent" /\ wake']_vars
CompletionOrder == [][
    /\ UNCHANGED n
    /\ (Len(queue') > Len(queue) =>
           \E i \in 1..n : call[i] = "held" /\ call'[i] # "held" /\ queue' = Append(queue, i))
    /\ (Len(queue') = Len(queue) => queue' = queue)
    /\ (Len(queue') < Len(queue) => picked' # picked /\ queue' = Tail(queue))
    /\ (seen' # seen => live /\ Len(seen) < Len(picked) /\ Len(seen') = Len(seen) + 1)
    /\ (completed' # completed => live /\ Len(completed) < Len(seen) /\ Len(completed') = Len(completed) + 1)
    /\ (retired' # retired => retired < Len(completed) /\ retired' = retired + 1)]_vars
\* With no launching caller left and no shutdown request, repeated refusal
\* can leave the queue pending. A shutdown request ends this exception.
Cold ==
    /\ life = "open" /\ ~live /\ wake /\ starter = 0
    /\ \A i \in 1..n : call[i] \in {"spent", "joined", "returned"}
    /\ \E i \in 1..n : call[i] = "spent"
Settled ==
    /\ <>(Cold \/ (Len(completed) = n /\ retired = n))
    /\ ((life # "open") ~> (life = "closed" /\ Len(completed) = n /\ retired = n))

NoBusyEnqueue == [][~(n = 2 /\ call[1] = "started" /\ seen = <<1>> /\ completed = <<>> /\ call[2] = "held" /\ queue' = <<2>>)]_vars
NoRetrySuccess == ~(call = <<"recovered">> /\ retired = 1 /\ life = "open")
NoPeerJoin == ~(call = <<"recovered", "joined">> /\ completed = <<1, 2>> /\ retired = 2 /\ life = "open")
NoLaterCaller == ~(call = <<"spent", "rescued">> /\ completed = <<1, 2>> /\ retired = 2 /\ life = "open")
NoWaitingDrain == ~(call = <<"spent", "joined">> /\ life = "closed" /\ atClose = "first")
NoLaterDrain == ~(call = <<"spent">> /\ life = "closed" /\ atClose = "later")
NoBusyAssist == [][~(life = "helping" /\ life' = "waiting" /\ starter # 0 /\ call[starter] = "retry" /\ ~live')]_vars
=============================================================================
