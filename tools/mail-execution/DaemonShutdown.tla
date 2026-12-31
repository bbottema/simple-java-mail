--------------------------- MODULE DaemonShutdown ---------------------------
EXTENDS Naturals, DaemonAdmissionDecision, DaemonCleanup

\* A is already running. A second reply worker can observe A. A new B then
\* waits in the only queue slot. STOP uses a separate intake worker. The
\* old Mailer has left reusable lookup but is still closing.
\* This join assumes an uninterrupted controller and a command that either
\* succeeds or stays live. Interrupted waits can expire early in Java.
\* DaemonAdmission covers a worker ending without publishing a result.
CONSTANT Fault
ASSUME Fault \in {"none", "early", "extended", "lost", "twice", "overwrite", "networkGrace", "lostFinish"}
VARIABLES standalone, phase, origin, now, start, requests, hook, armed, intake,
          departed, commands, running, result, other, replies, frozen, completed
budget == <<origin, now, start, requests, hook, armed, intake>>
work == <<departed, commands, running, result, other, replies>>
cleanup == <<frozen, completed>>
vars == <<standalone, phase, budget, work, cleanup>>
Terminal == phase \in {"released", "halted"}

Init ==
    /\ standalone \in BOOLEAN /\ phase = "open"
    /\ origin = "none" /\ now = 0 /\ start = 0 /\ requests = 0 /\ hook = FALSE /\ armed = FALSE /\ intake = 0
    /\ departed = FALSE /\ commands = 1 /\ running = TRUE /\ result = "pending"
    /\ other = "absent" /\ replies = {"original"}
    /\ frozen = {} /\ completed = {}

Disconnect ==
    /\ ~Terminal /\ ~departed /\ "original" \in replies /\ departed' = TRUE
    /\ UNCHANGED <<standalone, phase, budget, commands, running, result, other, replies, cleanup>>

Observe ==
    /\ departed /\ replies = {"original"}
    /\ TransferDecision(phase = "open", TRUE) = "reserve"
    /\ replies' = replies \cup {"observer"}
    /\ commands' = IF SubmitDecision(TRUE, Fault = "twice", result, TRUE) = "submit"
                    THEN commands + 1 ELSE commands
    /\ UNCHANGED <<standalone, phase, budget, departed, running, result, other, cleanup>>

QueueOriginal ==
    /\ TransferDecision(phase = "open", replies = {"original", "observer"}) = "reserve"
    /\ replies' = replies \cup {"queued"} /\ other' = "pending"
    /\ UNCHANGED <<standalone, phase, budget, departed, commands, running, result, cleanup>>

\* beginAuthenticatedStop runs before requestStop acquires admissionGate.
\* A second connection accepted earlier can still deliver its STOP frame.
AuthStop ==
    /\ ~Terminal /\ phase # "waiting" /\ requests < 2 /\ requests' = requests + 1
    /\ intake' = intake + 1
    /\ origin' = IF origin = "none" THEN "control" ELSE origin
    /\ armed' = (armed \/ (standalone /\ ~hook))
    /\ start' = IF Fault = "extended" /\ requests = 1 THEN now ELSE start
    /\ UNCHANGED <<standalone, phase, now, hook, work, cleanup>>

JvmShutdown ==
    /\ ~Terminal /\ ~hook /\ hook' = TRUE
    /\ origin' = IF origin = "none" THEN "jvm" ELSE origin
    /\ UNCHANGED <<standalone, phase, now, start, requests, armed, intake, work, cleanup>>

Seal ==
    /\ phase = "open" /\ origin # "none" /\ phase' = "grace"
    /\ result' = OnStop(TRUE, TRUE, result)
    /\ other' = OnStop(TRUE, FALSE, other)
    /\ UNCHANGED <<standalone, budget, departed, commands, running, replies, cleanup>>

\* One tick is the 30-second application grace. The second exhausts
\* the same 60-second budget for network, Mailer cleanup and the watchdog.
Tick ==
    /\ ~Terminal /\ origin # "none" /\ now < 2 /\ now' = now + 1
    /\ UNCHANGED <<standalone, phase, origin, start, requests, hook, armed, intake, work, cleanup>>
GraceExpired == now >= start + 1
Expired == now >= start + 2

Finish ==
    /\ ~Terminal /\ origin # "none" /\ running /\ running' = FALSE
    /\ result' = IF result = "pending"
                 THEN IF Fault = "lostFinish" /\ GraceExpired THEN "ambiguous" ELSE "success"
                 ELSE result
    /\ UNCHANGED <<standalone, phase, budget, departed, commands, other, replies, cleanup>>

Drain ==
    /\ phase = "grace" /\ (~running \/ GraceExpired) /\ phase' = "drained"
    /\ result' = IF Fault = "overwrite" /\ GraceExpired THEN "ambiguous" ELSE OnDrain(result)
    /\ UNCHANGED <<standalone, budget, departed, commands, running, other, replies, cleanup>>

Freeze ==
    /\ phase = "drained" /\ phase' = "network"
    /\ frozen' = FreezeSet({"old"}, {}, Fault = "lost")
    /\ UNCHANGED <<standalone, budget, work, completed>>

Close ==
    /\ phase \in {"network", "waiting"} /\ completed = {} /\ completed' = {"old"}
    /\ UNCHANGED <<standalone, phase, budget, work, frozen>>

\* An abandoned queued task can be closed at timeout. Otherwise a reply
\* worker must return before B can leave the queue.
ReturnReply(client) ==
    /\ ~Terminal /\ client \in replies /\ replies' = replies \ {client}
    /\ UNCHANGED <<standalone, phase, budget, departed, commands, running, result, other, cleanup>>
ReplyRefused ==
    /\ other = "refused" /\ (phase = "waiting" \/ ~({"original", "observer"} \subseteq replies))
    /\ ReturnReply("queued")
ReplyOriginal == result # "pending" /\ ReturnReply("original")
ReplyObserver == result # "pending" /\ ReturnReply("observer")

\* Intake owns control connections independently of all execution slots.
\* Even after a forced socket close the worker still has to return.
ControlReply ==
    /\ ~Terminal /\ phase # "open" /\ intake > 0 /\ intake' = intake - 1
    /\ UNCHANGED <<standalone, phase, origin, now, start, requests, hook, armed, work, cleanup>>

NetworkDone == intake = 0 /\ replies = {}
\* Return from the two network waits. At timeout the controller can still
\* owe shutdownNow and the closure of abandoned tasks before releasing.
Network ==
    /\ phase = "network" /\ (NetworkDone \/ Expired \/ (Fault = "networkGrace" /\ GraceExpired))
    /\ phase' = "waiting"
    /\ UNCHANGED <<standalone, budget, work, cleanup>>

\* Closing sockets and interrupting tasks does not terminate their workers.
Release ==
    /\ phase = "waiting" /\ NetworkDone /\ CleanupJoined(frozen, completed)
    /\ (~running \/ (Fault = "early" /\ Expired)) /\ phase' = "released"
    /\ UNCHANGED <<standalone, budget, work, cleanup>>

Halt ==
    /\ ~Terminal /\ armed /\ Expired /\ phase' = "halted"
    /\ UNCHANGED <<standalone, budget, work, cleanup>>

Controller == AuthStop \/ JvmShutdown \/ Seal \/ Tick \/ Drain \/ Freeze \/ Network \/ Release \/ Halt
Next == Controller \/ Disconnect \/ Observe \/ QueueOriginal \/ Finish \/ Close
        \/ ReplyRefused \/ ReplyOriginal \/ ReplyObserver \/ ControlReply \/ (Terminal /\ UNCHANGED vars)

\* Every controller action consumes a finite step. Neither the command,
\* the network workers nor the Mailer need return for time to progress.
Run == Init /\ [][Next]_vars /\ WF_vars(Controller)
Progress == <>(Terminal \/ (~armed /\ phase = "waiting" /\ Expired))
            /\ []((phase = "waiting" /\ ~running /\ NetworkDone /\ completed = {"old"}) => <>Terminal)

OriginalDeadline == start = 0
\* The first tick permits draining even if a command is still live. The controller may run later.
DrainAvailable == phase = "grace" /\ (~running \/ now >= 1) => ENABLED Drain
NetworkBudget == phase = "waiting" /\ ~NetworkDone => Expired
ResultStable == [][result # "pending" => result' = result]_vars
SingleCommand == commands = 1
ObserverAvailable == phase = "open" /\ departed /\ replies = {"original"} => ENABLED Observe
\* The clock permits a drain. Only the drain can fence a missing result.
\* A worker that finishes first publishes its known success, even after grace.
Publication == [][
    /\ (Finish /\ result = "pending" => result' = "success")
    /\ (Drain /\ result = "pending" => result' = "ambiguous")
]_vars
ControlIndependent == phase = "open" /\ requests = 0 /\ other = "pending" => ENABLED AuthStop
AcceptedWork == /\ result # "refused" /\ (result = "ambiguous" => GraceExpired)
                /\ (phase # "open" /\ phase # "halted" => other # "pending")
                /\ (result = "success" => ~running)
CloseRetained == phase \in {"network", "waiting", "released"} => "old" \in frozen
LockRetained == phase = "released" => ~running /\ intake = 0 /\ replies = {} /\ completed = {"old"}
ExitAuthority == /\ armed = (standalone /\ origin = "control")
                 /\ (phase = "halted" => armed /\ Expired)
NoCleanStop == ~(phase = "released" /\ ~Expired /\ result = "success" /\ other = "refused")
Held == running /\ result = "ambiguous" /\ other = "refused" /\ completed = {} /\ "old" \in frozen
NoHeldHalt == ~(phase = "halted" /\ Held)
NoHeldLock == ~(phase = "waiting" /\ ~standalone /\ Expired /\ Held)
=============================================================================
