# CLI daemon coordination

A client can lose its connection while the relay is still deciding whether to accept the message.
The daemon keeps the command alive, lets another client observe its result and keeps track of the
Mailer until cleanup finishes. Each decision has a different owner.

[Catalogue](README.md) · [Running the daemon](../../modules/cli-module/DAEMON.md) ·
[Daemon contracts](../adr/0019-local-cli-daemon.md#verify-daemon-coordination-separately-from-mail-execution) ·
[Mailer contracts](../adr/0047-predictable-mail-execution.md#where-the-cli-daemon-meets-the-mailer)

| Follow this object | Owner | When its responsibility ends |
| --- | --- | --- |
| A client channel and a reply slot | [DaemonServer][server], from intake to `ExecutionReplyTask` | Intake handles a refusal or the reply owner closes. A disconnected client can still have a worker waiting for the result. |
| A retained request ID | [RequestLedger][ledger] | The completed entry expires or leaves under capacity pressure. Each existing observer keeps the future it captured. |
| A cached Mailer | [DaemonMailerRegistry][registry] | Construction fails or cleanup settles, even if the entry left lookup earlier. |
| The instance lock | [DaemonServer][server] and the stop budget in [DaemonShutdown][shutdown] | Clean release waits for the daemon's workers and Mailer cleanup. A standalone process can instead reach its termination deadline. |

## Who can submit a command

The server has separate executors for intake, execution replies and application work. Intake handles
`READY`, `STATUS` and `STOP` directly. An authenticated `EXECUTE` crosses the admission gate twice.

1. On the intake thread, `transferExecutionRequest` checks `READY`, reserves a reply slot, registers
   the request and queues its reply task. With no slot it returns busy before registering anything.
   If registration fails, intake returns the slot. If reply submission fails after registration,
   only a new owner can complete its unsubmitted command as refused. Intake keeps the channel and
   releases the reservation.
2. On the reply worker, `admitApplicationRequest` checks the registration and server state again.
   Only the new owner of a pending result can submit application work. With four application workers
   busy, a fifth command can still enter the application queue. Rejection by the application executor
   completes that result as busy. An accepted command can start after stop has begun.
3. Outside the gate the reply worker waits for the captured result and attempts the write.
   Its `finally` closes the channel and returns the slot once. Forced shutdown also closes abandoned
   queued owners. A failed write cannot cancel or resubmit the command. An interrupted reply worker
   can report ambiguity to its own client without changing the shared result.

In this example A is running, a second observer of A is waiting and B is still queued for a reply worker.
The first client has disconnected. The arrows show the decisions at the gate and ledger.

```mermaid
sequenceDiagram
    participant I as Intake
    participant G as Admission gate
    participant L as Request ledger
    participant A as Application A
    participant D as Duplicate client
    I->>G: STOP acquires the gate
    G->>G: Enter QUIESCING
    G->>L: Refuse B, still unsubmitted
    Note over G,L: A was submitted. Keep its result pending.
    G-->>I: Release the gate
    I->>I: Close listener and acknowledge STOP
    A->>L: Publish A's result
    L-->>D: Reply worker writes the captured result
```

The ledger compares the operation, working directory and ordered arguments for the same UUID.
Changing the content is refused. A matching duplicate captures the current future. The ledger counts
the UTF-8 bytes of both output streams and subtracts them when it removes a result. Above 8 MiB it
can replace a result with an ambiguous answer for later observers.
An earlier observer can still read the original output after that replacement and even after
[entry expiry](../../modules/cli-module/src/test/resources/daemon-execution/daemon-admission-expired.json).

An observer can already see a result while the ledger's completion callback is waiting for
the ledger monitor. Keep that entry until the callback has accounted for its output and
recorded completion. Record the event separately from its clock reading. Zero is a valid
reading, as is a negative value. Compute age from elapsed nanoseconds, including across
signed clock rollover.

Ordinary pruning removes completed entries older than five minutes. At the 512-entry limit the ledger
can remove a completed entry older than twice the protocol's two-minute freshness window. If none
qualifies, a new ID gets a busy response. A new ID, a forgotten entry or another daemon session can
lead to a fresh execution. An ambiguous reply alone gives no basis for resending.

The [command uses the synchronous Mailer](08-cross-machine-contracts.md#from-a-daemon-command-to-a-mailer).
[DaemonShutdownRelayTest][relay-test] disconnects the first client and attaches two more. With retries
disabled the relay sees one submission. With an eligible 451 and a retry policy it sees two submissions.
Both cases execute one command and the relay accepts the message once.

Two independent probes for the same profile can each hold a lease on one cached Mailer.
While the first waits for a greeting, the second waits for the [connection check lock](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running).
The daemon can still accept STOP. During graceful shutdown it drains both commands before retiring
the Mailer. [DaemonShutdownRelayTest][relay-test] holds the first greeting until both leases are active
and STOP is acknowledged, then checks both replies and the final exit.

## Which Mailer still belongs to the daemon

Before acquiring a Mailer, check Picocli’s assignments after argument-file expansion. The
[pin option](../adr/0018-cli-from-builder-contracts.md) with an equals sign can otherwise
become an optional username. A malformed request gets an argument error without a lease
or a new profile. A later valid request still follows the normal lookup.

On a cache miss, `registerEntry` rechecks the profile, reserves capacity, records ownership and
publishes one construction future. Other ordinary callers can join it. `tryAcquireExisting` returns
a miss immediately if construction is pending. A lease increments the entry's active count. Each lease
can return its own share once.

The diagram follows one entry. A replacement for the same profile has a separate identity and close future.

```mermaid
stateDiagram-v2
    [*] --> Building: publish construction future
    Building --> Ready: factory succeeds
    Building --> Settled: factory fails
    Ready --> Removed: ordinary retirement with no leases
    Ready --> Removed: forced shutdown retirement
    Building --> AwaitingFactory: forced shutdown retirement
    AwaitingFactory --> Removed: factory succeeds
    AwaitingFactory --> Settled: factory fails
    Removed --> Closing: claim close once
    Closing --> Observing: close wait interrupted
    Closing --> Settled: close returns or fails
    Observing --> Settled: detached cleanup answers
    Settled --> [*]
```

A slow factory can outlast the idle timeout. The creator records the first idle timestamp just
before it publishes the Mailer. A sweep or a capacity scan can then see a ready Mailer before
the creator takes its first lease. Construction time contributes nothing to its idle age.

For example, the cache holds two Mailers and a third profile needs a place. If A became ready
before B's last lease returned, A can be the oldest idle Mailer even if nobody has borrowed it yet.
A's creator then has to acquire again. Reverse those two events and B is the older candidate.
[The registry tests](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistryTest.java)
cover both orders, including when the monotonic clock crosses its signed limit.

The last lease to return starts a fresh idle interval. The sweep checks elapsed time and retires
the entry under the same monitor. A sweep that waited for the release sees the new timestamp.
The entry survives at the exact timeout and expires only after it.

At capacity, `retireOldestIdle` samples each entry under its own monitor. The scan considers the
oldest idle Mailer first, then other idle Mailers, then entries that were busy or still being built.
It keeps that order and rechecks eligibility at each entry. If A gained a lease, the scan can still
retire B. Even if no candidate qualifies, `reserveCapacityOrRetireOldest` tries again for a permit.
A factory may have failed and returned one during the scan. A reservation that loses to shutdown
returns its permit without publishing an entry.

Removing the exact entry returns its slot **before** close. If an interrupted `close()` ends the
caller's wait, `closeAsync()` continues to observe that Mailer's cleanup. A replacement can use the
slot while the original is still owned. Finishing the old close cannot close the replacement.

`closeAfterExecutorDrainAsync` freezes the owned entries under `shutdownGate`. It then stops the
reaper and forces retirement outside the gate, including entries still leased or under construction.
An ordinary acquire already in flight can win a lease between freeze and forced retirement.
Existing-only lookup checks the gate and refuses after freeze. A late successful factory still owes
one close. A failed factory leaves no Mailer to close.

Shutdown starts independent close threads for entries it retires. Its `allOf` waits for every frozen
close future, including a removed entry still under observation. A [failure on B](../../modules/cli-module/src/test/resources/daemon-execution/registry-early-failure.json)
cannot finish the wait while A is pending. An interruption already resolved before freeze still counts as a historical failure
but contributes no future to this wait.

## When the daemon releases the instance lock

An authenticated stop can claim standalone exit authority **before** acquiring `admissionGate`.
The first monotonic start fixes both deadlines. A repeated stop or a lost client gives no extra time.

| Step in [DaemonServer][server] | What must happen |
| --- | --- |
| `requestStop` | Enter `QUIESCING` under the gate, refuse unsubmitted originals and leave submitted results intact. Close the listener outside the gate. |
| `drainApplicationRequests` | Allow the remainder of the 30-second application grace. If the wait fails, request interruption. Complete still-pending ledger results as ambiguous, even after normal executor termination if a task produced no result. A late command cannot replace a completed result. |
| `retireMailerRegistry` and `drainNetworkWorkers` | Start registry cleanup and wait for intake and reply workers using the remainder of the same 60-second total. On unsuccessful network waits, close connections, interrupt workers and close abandoned tasks. |
| `awaitOwnedWorkAndCleanup` | Use any remaining time for application termination and registry cleanup. Continue checking all three executors and the frozen close futures until they finish or the process exits. Closing a socket alone cannot satisfy that check. |
| Final cleanup | Remove this session's discovery state, release the instance lock, mark `STOPPED` and signal the latch. |

If authenticated standalone stop wins, its watchdog can halt the JVM at the original deadline, even
if another JVM shutdown hook later blocks. If JVM shutdown wins first, its hook starts a separate
stop initiator and waits only for the remaining budget. A later stop cannot take over that exit.
An embedded server has no authority to halt its host. It keeps the lock past the budget while work
remains. Neither a stop acknowledgement nor process exit establishes SMTP acceptance.

## What can block while a lock is held

| Held by | Calls and re-entry | What can still proceed |
| --- | --- | --- |
| Intake or a reply worker holding `admissionGate` | Registration takes the ledger monitor. Both private submissions use bounded queues and `AbortPolicy`. They can start threads but never run the submitted command or reply inline. A command can finish before `execute` returns. The submitter records `applicationSubmitted` before unlocking. On reply rejection, `releaseOwnership` re-enters the gate on the intake thread. | A stalled submission delays other transfers, admission, stop at the gate and owner removal. Already submitted commands can finish. `READY` and `STATUS` skip the gate, though status needs the ledger. Only the holder can leave the synchronized block. |
| A thread completing results under the ledger monitor | `completeIncomplete` can run the private `whenComplete` callback inline. `retainCompletedResult` re-enters the same monitor to count UTF-8 bytes and discard output. It does no socket I/O, command work or gate acquisition. A competing completion may publish its future before accounting acquires the monitor. | Registration, pruning and status accounting wait for the holder, potentially delaying a gate owner. A second completion cannot overwrite the first. Reply tasks wait on futures outside the gate. |
| A cache miss holding `entryCreationLock` | Publication nests `shutdownGate`. Capacity eviction can call `Mailer.close()` inline on the creating thread, after releasing the entry monitor and without holding the shutdown gate. The creation monitor is reentrant on that thread only. | Other misses can wait until close returns, throws or transfers observation after interruption. Existing leases, factory answers, ready lookups, the idle sweep and shutdown can progress. A close that depends on a different thread creating a new profile can block that thread. |

Existing-only lookup takes `shutdownGate` then the entry monitor. Entry methods never call back into
either registry lock. Factory execution and construction waits occur outside both registry locks.
The detached cleanup callback can run inline on an already completed future. It settles the original
entry once without reacquiring the creation lock. These specific call paths explain why the current
locking works. Recheck them if adding a callback, changing an executor policy or moving a close.

## Checks and progress assumptions

Weak fairness assumes a continuously available step eventually runs. It gives no elapsed-time bound.

| Bounded check | What must progress | Java evidence |
| --- | --- | --- |
| [DaemonAdmission][admission-model] | Two identities and a duplicate compete for reply slots and application workers. There are finitely many requests and no repeated work. With `Advance` weakly fair, admitted observers eventually release their slots. The model also covers an application that exits without a result. | [Admission replay][admission-replay], [reply rejection, saturation and missing results][admission-test], [ledger retention][ledger-test]. |
| [DaemonMailerRegistry][registry-model] | Freeze, candidate checks, reservation, publication and each factory and close must eventually advance when enabled. The [held-close case][held] omits A's cleanup guarantee and checks that other entries can still settle. A single active flag stands for protection through the last lease. The model checks that a second occupied slot leaves the sweep available. Java tests check elapsed idle time and the order of the age samples. | [Registry replay][registry-replay], [construction and leases][registry-test], [multiple lease handles][lease-test], [changing eviction candidates][eviction-test], [interrupted cleanup][registry-shutdown-test]. |
| [DaemonShutdown][shutdown-model] | The controller, clock and armed watchdog can advance even if the command, network or close never returns. The model uses uninterrupted waits and a command that either succeeds or remains live. Java interruption can shorten the waits. | [Shutdown replay][shutdown-replay], [budgets and exit authority][shutdown-test], [remaining network time][network-test], [process deadlines and instance locks][process-test], [control under full reply pressure][saturation-test]. |

Shutdown reuses [command decisions][decision] and [cleanup ownership][cleanup]. Its logical clock
separates grace from the total deadline. It cannot establish thread creation, scheduler fairness,
wire delivery, operating-system lock behavior or JVM termination. Follow `daemon-admission`,
`daemon-registry` and `daemon-shutdown` in the
[Java wait inventory](../../tools/mail-execution/wait-contracts.json). Use the
[wait review](../../tools/mail-execution/README.md#reviewing-java-waits) and the
[CLI process checks](../DEVELOPMENT.md#exercising-cli-process-modes) when changing a handoff.

[server]: ../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonServer.java
[ledger]: ../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/RequestLedger.java
[registry]: ../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistry.java
[shutdown]: ../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdown.java
[admission-model]: ../../tools/mail-execution/DaemonAdmission.tla
[registry-model]: ../../tools/mail-execution/DaemonMailerRegistry.tla
[held]: ../../tools/mail-execution/DaemonMailerRegistry-Held.cfg
[shutdown-model]: ../../tools/mail-execution/DaemonShutdown.tla
[decision]: ../../tools/mail-execution/DaemonAdmissionDecision.tla
[cleanup]: ../../tools/mail-execution/DaemonCleanup.tla
[admission-replay]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonAdmissionReplayTest.java
[admission-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonExecutionAdmissionTest.java
[ledger-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/RequestLedgerTest.java
[registry-replay]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistryReplayTest.java
[registry-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistryTest.java
[lease-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonExistingMailerLeaseTest.java
[eviction-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistryEvictionTest.java
[registry-shutdown-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistryShutdownTest.java
[shutdown-replay]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownReplayTest.java
[relay-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownRelayTest.java
[shutdown-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownTest.java
[network-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownNetworkTest.java
[process-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonBoundedShutdownProcessTest.java
[saturation-test]: ../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonControlSaturationProcessTest.java
