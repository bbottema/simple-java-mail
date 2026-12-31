---------------------------- MODULE ProbeStartup ----------------------------
\* One connection check can run before execute returns, or after the executor
\* reports a rejection. Once picked up, inspect the first of two destinations.
\* ProbeHandoff covers the admission monitors and the exchange through cleanup.
CONSTANT Fault
LocalCalls == {"capture", "address", "metadata", "support"}
ASSUME Fault \in {"none", "overwrite", "late", "credentials", "source", "forget", "connect", "draft", "command",
                  "defer", "discarded", "restart", "abandon", "settings", "revive", "earlyReport",
                  "invalidContact", "localToken", "bypassCleanup", "noRestore", "invent", "loseClaim",
                  "skipReady", "earlyPeer", "invalidWrite", "readEntry", "skipToken"} \cup LocalCalls
VARIABLES phase, rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command, supplied
vars == <<phase, rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command, supplied>>

Init ==
    /\ phase = "offered" /\ rejected = FALSE /\ work = "skipped"
    /\ interruptedAt = "none" /\ flag = FALSE
    /\ remembered = FALSE /\ command = "skipped"
    /\ credentials = "skipped" /\ connection = "skipped" /\ other = "skipped"
    /\ outcome = "pending" /\ supplied = FALSE

\* An executor can retain a copy of the task even when it throws.
LosesClaim == Fault = "loseClaim" /\ phase = "session" /\ ~flag
Reject ==
    /\ ~rejected
    /\ rejected' = TRUE
    /\ work' = IF LosesClaim THEN "skipped" ELSE work
    /\ phase' = CASE LosesClaim -> "done"
                    [] Fault = "restart" /\ phase = "done" /\ outcome = "reported" -> "session"
                    [] OTHER -> phase
    /\ outcome' = IF LosesClaim \/ (phase = "offered" /\ Fault # "defer") \/ (outcome = "reported" /\ Fault = "overwrite")
                  THEN "rejected" ELSE IF Fault = "earlyReport" /\ phase = "session" THEN "reported" ELSE outcome
    /\ UNCHANGED <<interruptedAt, flag, credentials, connection, other, remembered, command, supplied>>

Pickup ==
    /\ phase = "offered"
    /\ IF rejected /\ Fault \notin {"late", "revive"}
       THEN /\ phase' = "done" /\ UNCHANGED work
       ELSE /\ phase' = "session" /\ work' = "started"
    /\ credentials' = IF rejected /\ Fault = "discarded" THEN "requested" ELSE credentials
    /\ outcome' = CASE rejected /\ Fault = "defer" -> "rejected"
                     [] rejected /\ Fault = "revive" -> "pending"
                     [] OTHER -> outcome
    /\ UNCHANGED <<rejected, interruptedAt, flag, connection, other, remembered, command, supplied>>

\* The recorded event survives a supplier's blocking wait clearing the Java flag.
Interrupt ==
    /\ phase \in {"session", "draft", "token", "ready", "setup", "beforeWrite", "localReady", "settings"} \cup LocalCalls
    /\ interruptedAt = "none"
    /\ interruptedAt' = phase /\ flag' = TRUE
    /\ UNCHANGED <<phase, rejected, work, credentials, connection, other, outcome, remembered, command, supplied>>

\* An invalid Email can still require provider discovery to report support.
\* A callback in that lookup can consume the flag after validation failed.
InspectDraft ==
    /\ phase = "session" /\ ~flag /\ phase' = "draft"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command, supplied>>

Invalid ==
    /\ phase = "draft" /\ phase' = "discovery"
    /\ remembered' = (flag /\ Fault # "draft")
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, command, supplied>>

Discover ==
    /\ phase = "discovery" /\ phase' = "decide" /\ flag' = FALSE
    /\ connection' = IF Fault = "invalidContact" THEN "started" ELSE connection
    /\ command' = IF Fault = "invalidWrite" THEN "issued" ELSE command
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, other, outcome, remembered, supplied>>

\* Each successful return is a chance to observe the flag. A subsequent
\* application call can consume it. A phase can include any finite number of
\* additional lookups (other members, addresses or provider candidates).
BeginLocal ==
    /\ phase = "session" /\ ~flag /\ phase' = "capture"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command, supplied>>

Callback(at, next) ==
    /\ phase = at /\ phase' = next
    /\ remembered' = (remembered \/ (flag /\ Fault # at))
    /\ flag' \in {FALSE, flag}
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, outcome, command, supplied>>

Capture == Callback("capture", "address")
Validate == Callback("address", "metadata")
Prepare == Callback("metadata", "support")
Support == Callback("support", "localReady")
Another == phase \in LocalCalls \cup {"settings"} /\ Callback(phase, phase)

\* An earlier relay has finished. The next owner's live settings can include
\* two converter reads, different locked keys or a direct and inherited read.
VerifySession ==
    /\ phase = "session" /\ ~flag /\ phase' = "settings"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command, supplied>>
ReadSettings == Callback("settings", "address")

\* Observe the first socket independently of the aggregate decision to visit
\* the next route. The setup exchange itself is covered by the token path.
OpenRelay ==
    /\ phase = "localReady" /\ phase' = "decide"
    /\ connection' = IF flag \/ remembered THEN "skipped" ELSE "started"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, other, outcome, remembered, command, supplied>>

\* Resolving the credential source can mean two calls to application code.
\* The fixed-token lookup may clear an interrupt visible after reading the supplier.
ReadSource ==
    /\ phase = "session" /\ flag /\ phase' = "source"
    /\ remembered' = (Fault # "source") /\ flag' = FALSE
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, outcome, command, supplied>>

\* Both an ordinary login and a login after inspecting the draft can ask for a token.
\* Observing a local stop only at Connect would be too late to protect the supplier.
RequestToken ==
    /\ phase \in {"session", "source", "localReady"}
    /\ IF (remembered /\ ~(phase = "localReady" /\ Fault = "localToken")) \/ (flag /\ Fault # "credentials")
       THEN /\ phase' = "decide" /\ UNCHANGED credentials
       ELSE /\ phase' = "token" /\ credentials' = "requested"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, connection, other, outcome, remembered, command, supplied>>

\* A token supplier can return normally, reject credentials, or propagate
\* InterruptedException. An ordinary failure still permits the next route.
TokenFailure ==
    /\ phase = "token" /\ phase' = IF flag THEN "interruptedCause" ELSE "decide"
    /\ flag' = FALSE
    /\ other' = IF Fault = "earlyPeer" /\ flag THEN "requested" ELSE other
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, outcome, remembered, command, supplied>>

Translate ==
    /\ phase = "interruptedCause" /\ phase' = "decide"
    /\ flag' = (Fault # "forget")
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, outcome, remembered, command, supplied>>

\* The supplier's return is an input. An executor failure cannot turn it
\* into a failed lookup by sending the worker straight to the route decision.
TokenReady ==
    /\ phase = "token" /\ supplied' = TRUE
    /\ phase' = IF Fault = "skipToken" /\ rejected /\ ~flag THEN "decide" ELSE "ready"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, remembered, command>>

Connect ==
    /\ phase = "ready"
    /\ IF (flag \/ (rejected /\ Fault = "skipReady")) /\ Fault # "connect"
       THEN /\ phase' = "decide" /\ connection' = "skipped"
       ELSE /\ phase' = "setup" /\ connection' = "started"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, other, outcome, remembered, command, supplied>>

\* Setup is already admitted. A provider can finish that call, including an
\* internal socket replacement. Model the next authorization separately.
\* A pending read can consume a signal visible on entry. Each next write (including a
\* challenge answer) needs permission again. Cleanup is always permitted.
SetupReply ==
    /\ phase = "setup"
    /\ phase' = IF Fault = "bypassCleanup" /\ flag THEN "decide" ELSE "beforeWrite"
    /\ remembered' = (flag /\ Fault # "readEntry")
    /\ flag' \in {FALSE, flag}
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, outcome, command, supplied>>

SetupWrite ==
    /\ phase = "beforeWrite"
    /\ phase' = IF Fault = "abandon" /\ (flag \/ remembered) THEN "decide" ELSE "cleanup"
    /\ remembered' = (remembered \/ flag)
    /\ command' = IF flag \/ (remembered /\ Fault # "command") THEN "skipped" ELSE "issued"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, other, outcome, supplied>>

Cleanup ==
    /\ phase = "cleanup" /\ phase' = "decide" /\ flag' = FALSE
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, outcome, remembered, command, supplied>>

\* Record permission to visit the peer. The second exchange itself adds no
\* information about the first route's right to continue.
Decide ==
    /\ phase = "decide" /\ phase' = "exiting"
    /\ other' = IF flag \/ remembered THEN "skipped" ELSE "requested"
    /\ UNCHANGED <<rejected, work, interruptedAt, flag, credentials, connection, outcome, remembered, command, supplied>>

\* The outer inspection restores the executing thread's status after deciding which routes to skip.
Exit ==
    /\ phase = "exiting" /\ phase' = "done"
    /\ outcome' = IF flag \/ remembered THEN "interrupted" ELSE "reported"
    /\ flag' = (flag \/ (remembered /\ Fault # "noRestore") \/ Fault = "invent")
    /\ UNCHANGED <<rejected, work, interruptedAt, credentials, connection, other, remembered, command, supplied>>

Advance == Pickup \/ ReadSource \/ RequestToken \/ TokenFailure \/ Translate \/ TokenReady \/ Connect
           \/ InspectDraft \/ Invalid \/ Discover \/ SetupReply \/ SetupWrite \/ Cleanup \/ Decide \/ Exit
           \/ BeginLocal \/ Capture \/ VerifySession \/ ReadSettings \/ Validate \/ Prepare \/ Support \/ OpenRelay
Next == Reject \/ Interrupt \/ Another \/ Advance \/ (phase = "done" /\ UNCHANGED vars)
Run == Init /\ [][Next]_vars /\ WF_vars(Advance)

ClaimPreserved == [][work = "started" => work' = "started"]_vars
\* Rejection may arrive between any two worker steps. Keeping the claim alone
\* would let Reject skip the supplier or manufacture an effect on its behalf.
WorkerStep == [][(work = "started" /\ ~rejected /\ rejected') =>
    UNCHANGED <<work, phase, interruptedAt, flag, remembered, credentials, supplied,
                connection, command, other, outcome>>]_vars
\* A healthy session may still do local work. Choosing the direct token path
\* requires the supplier call before it can fail or provide a token.
HealthyToken == [][(RequestToken /\ interruptedAt = "none") => phase' = "token" /\ credentials' = "requested"]_vars
SuppliedToken == supplied /\ interruptedAt = "none" /\ phase # "ready" => connection = "started"
HealthyConnect == [][phase = "ready" /\ phase' # "ready" /\ interruptedAt = "none" => connection' = "started"]_vars
NoEarlyPeer == other = "requested" => interruptedAt = "none" /\ phase \in {"exiting", "done"}
ConnectedCommand == command = "issued" => connection = "started"
NoRejectedSupply == [][~(phase = "token" /\ rejected /\ ~flag /\ supplied' /\ phase' = "ready")]_vars
NoLatePickupConnect == [][~(phase = "ready" /\ rejected /\ connection' = "started")]_vars
NoConsumedStop == ~(phase = "cleanup" /\ interruptedAt = "setup" /\ remembered /\ ~flag /\ command = "skipped")
PickupFinal == outcome = "rejected" => work = "skipped"
\* A retained task might never run. Check settlement at rejection, before pickup.
RejectionPublished == rejected /\ work = "skipped" => outcome = "rejected"
PublishedOnce == [][outcome = "rejected" => outcome' = "rejected" /\ work' = "skipped"]_vars
OnlyAfterWorker == work = "started" /\ phase # "done" => outcome = "pending"
NoInvalidIO == [][(phase \in {"draft", "discovery"}) => connection' = "skipped" /\ credentials' = "skipped"]_vars
NoSetupEscape == [][phase = "setup" => phase' \in {"setup", "beforeWrite", "cleanup"}]_vars
LocalStop == interruptedAt \in LocalCalls \cup {"settings","localReady"} => credentials = "skipped"
RestoredOnExit == phase = "done" => flag = (interruptedAt # "none")
NoLocalToken == ~ (phase = "localReady" /\ interruptedAt = "none" /\ credentials = "skipped"
                   /\ phase' = "token" /\ credentials' = "requested")
NoLocalTokenRequest == [][NoLocalToken]_vars
NoDiscardedEffects == work = "skipped" =>
    credentials = "skipped" /\ connection = "skipped" /\ command = "skipped" /\ other = "skipped"
TerminalStable == [][phase = "done" => UNCHANGED <<phase, work, outcome, credentials, connection, command, other>>]_vars
CleanupBeforeDecision == [][phase = "beforeWrite" => phase' \in {"beforeWrite", "cleanup"}]_vars
NoLateCredentials == interruptedAt = "session" => credentials = "skipped"
NoLateConnect == interruptedAt \notin {"none", "setup", "beforeWrite"} => connection = "skipped"
NoLateCommand == interruptedAt \in {"setup", "beforeWrite"} => command = "skipped"
SetupContinues == phase = "done" /\ interruptedAt = "none" /\ connection = "started" /\ credentials = "requested" => command = "issued"
NoHealthySetup == ~(phase = "done" /\ command = "issued" /\ other = "requested")
NoVisitAfterInvalid == ~(phase = "done" /\ credentials = "skipped" /\ connection = "skipped" /\ other = "requested")
NoLocalVisit == ~(credentials = "skipped" /\ connection = "started" /\ other = "requested" /\ phase = "done")
LocalContinues == (phase = "localReady" /\ interruptedAt = "none" /\ phase' = "decide") => connection' = "started"
LocalProgress == [][LocalContinues]_vars
StopBeforePeer == phase = "done" /\ interruptedAt # "none" => other = "skipped" /\ outcome = "interrupted"
PeerEligible == phase = "done" /\ work = "started" /\ interruptedAt = "none" =>
                     other = "requested" /\ outcome = "reported"
SettledStartup == <>(phase = "done" /\ outcome # "pending")
=============================================================================
