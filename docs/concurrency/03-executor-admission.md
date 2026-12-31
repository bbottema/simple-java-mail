# Executor admission and worker availability

This bounds waiting work without quietly running SMTP on the submitting thread when the queue is full.

[Catalogue](README.md) · [Send operation](01-send-operation.md) · [Mailer lifecycle](02-mailer-lifecycle.md) · [Stop/deadline control](04-stop-and-deadline-control.md)

## Where to read the code

| Source | Relevant methods |
| --- | --- |
| [MailSendExecutor](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendExecutor.java) | `execute`, `executeReserved`, `submitAdmitted`, `handOffDuringWorkerTurnover`, `remove`, `afterExecute`, `snapshot`. |
| [MailSendOperation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java) | `schedule` distinguishes admission failure from accepted work; `runTurn` arbitrates execution. |
| [MailSendOperations](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java) | `completeUnstarted` attempts removal before terminal reporting. A concurrent executor handoff performs the final check. |
| [AsyncQueueConfig](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/config/AsyncQueueConfig.java) | Resolved capacity, overflow policy, wait timeout. |
| [AsyncQueueRejectionReason](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/AsyncQueueRejectionReason.java) | Queue full, executor shutdown, wait timeout, wait interruption and expiry before use. |

Each built-in executor has one [admission gate](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAdmission.java). Imagine a send returning from a retry wait just as an outbox wants the last place. The send knows its deadline and the outbox knows whether it has work. Only the gate can decide which request gets the place. The same rule applies if another Mailer borrows the executor through a wrapper.

Ordinary submissions enter `admitTask`. A [capacity callback](15-capacity-listeners.md) or direct reservation can acquire a place before fetching a job. Both paths use `awaitTurn` to check earlier tickets and room. A reserved send transfers its place through `executeReserved` without waiting a second time. FIFO ends at admission. No SMTP connection has been reserved.

An ordinary send with a zero wait receives `QUEUE_FULL` when there is no turn. A bounded wait can time out on the submitting thread. The JDK rejection handler sees only tasks that have already won admission.

Individual async sends enter this gate before destination-specific preparation. A worker selects the destination, applies its templates and mandatory
locks, and validates the email before waiting for allowance or acquiring a connection. These ordinary checks occupy that execution slot; they are not
full MIME rehearsal and do not move attachment encoding onto the caller. Basic argument errors still throw directly. Operational preparation failures
complete the accepted send exceptionally. Caller-runs executors may perform the work on the submitting thread, by their own contract.

For a Mailer that owns its executor, `MailerImpl` calls `MailerOperationalSettings.createOwnedExecutor()`. An explicit worker count and keep-alive also work without pooling. The no-batch fallback uses a single worker when no count is supplied. Its workers are non-daemon even when created by a daemon request thread.

Use `AsyncExecutionConfig.builder()` for typed queue settings. The Mailer resolves `simplejavamail.defaults.async.queue.*` and Java overrides before supplying the effective `AsyncQueueConfig`. A supplied executor controls its own admission. The separate `BatchTransportExecutor` still uses `NonJvmBlockingThreadPoolExecutor` by default and does not inherit this queue policy.

## Queue shapes and conceptual states

| Configured capacity | Concrete queue | Meaning |
| --- | --- | --- |
| `-1` | `LinkedBlockingQueue` | No configured waiting-capacity bound. |
| `0` | Fair `SynchronousQueue` | Direct rendezvous with a worker; stores no waiting task. |
| Positive | Fair `ArrayBlockingQueue` | That many waiting tasks; running workers are additional. |

Worker core and maximum counts both equal the configured worker limit. A positive keep-alive enables core worker expiry. Consequently even an executor that is not shut down can temporarily have zero live workers.

The admission monitor protects the arrival deque, admitted turns, held places, listener decisions and executor lifecycle. With a finite queue the invariant is **admitted + held ≤ workers + waiting capacity**. Admitted work includes stopped turns waiting for reporting. The executor snapshot reports active, queued, reserved and pending completion counts separately. They are sampled at different times. Never reconstruct the gate from them.

## Requests and reserved places

Two checks can refuse an expired reservation. If the Mailer has closed admission when the application calls `sendMail`, the call fails at entry with `EXECUTOR_SHUT_DOWN`. Once the operation passes that check, `Place.consume` uses the first decision on that particular place. If expiry already returned the place, a later shutdown cannot replace `RESERVATION_EXPIRED`. If the deadline elapsed but nobody processed it before shutdown revoked the grant, revocation wins.

The request states below describe deque membership. A place becomes `RETIRED` when spent or returned unused. When a send spends the place, the gate counts the send as admitted in the same decision. Expired and revoked places keep their separate rejection reasons. A send takes the existing [operation path](01-send-operation.md) when the application calls `sendMail`.

The FIFO holds live requests. `discardInactiveHeads` checks the caller's wait budget, the send control, the callback's withdrawal marker and whether the Mailer still accepts that kind of request. A caller can discover that the head lost its turn before the waiting thread wakes up. The next eligible waiter then gets first choice. If none remain, the Mailer can signal listeners or accept a new request.

```mermaid
stateDiagram-v2
    [*] --> Request
    Request --> Waiting: older waiter or no place, waiting allowed
    Request --> Granted: room and no earlier waiter
    Request --> Refused: full or closed
    Waiting --> Granted: first live waiter and room
    Waiting --> Refused: timeout, stop, withdrawal or shutdown
    Granted --> HELD: reservation
    Granted --> Admitted: ordinary task
    HELD --> RETIRED: unused place returns
    HELD --> Admitted: consume retires reservation and charges turn
    HELD --> EXPIRED: timer, FIFO head or elapsed check wins
    HELD --> REVOKED: Mailer closes
    Admitted --> Returned: worker finishes or initial handoff throws before entry
    Admitted --> PendingReport: unstarted turn leaves before report pickup
    Admitted --> AwaitingExit: reporter takes unstarted turn before physical exit
    PendingReport --> Returned: completion worker takes result
    AwaitingExit --> Returned: wrapper leaves executor
    Returned --> [*]
```

| Event | Decision and side effect | Thread |
| --- | --- | --- |
| `admitTask` | Ask for one turn, with a zero or positive wait. Register a stop wake only for a send that can wait. | Submitting caller or retry dispatcher |
| `awaitTurn` | Register once at the tail. Timed waiting releases the monitor. Recheck the head, interest, deadline and close flags on wake. Remove the ticket on every exit. Charge the winner before removing its ticket. Removing the last live ticket can reveal a spare place, whether it won or withdrew. | Caller or grant task |
| `reserve` | Assign a place and its owner in one step. Publish spare room after unlocking, then arm the alarm against the original deadline. If scheduling fails, retire the matching place and publish that release too. | Acquiring thread |
| `Place.consume` | Check elapsed time even if the alarm ran late. Swap one held place for one admitted task under the same monitor. No second admission. | Sender |
| `Place.returnUnused`, `expireDuePlaces` | The first retirement removes the place from its index and detaches its alarm. Cancel detached alarms outside the monitor. | Closing caller, callback exit, expiry timer, FIFO head or arriving caller |
| `Admitted.start`, `Admitted.claimExit` | Start gives the worker the right to finish the turn. Only a pending turn can be withdrawn. A second exit cannot return its place. | Worker, submitter or queue remover |
| `finishTurn` → `MailSendAdmission.leftExecutor` | The winning exit returns the place or records a pending completion for the reporter. A task waiting for an SMTP lease remains active. | Cancellation, caller or worker |
| `beginDraining()` | Move from `OPEN` to `DRAINING`, revoke unused places and wake waiters. A previously admitted retry can still compete for its next turn. | Mailer shutdown initiator |
| `stop()` | Move to `STOPPED` from either earlier state. All admission ends, including retries. | Cleanup or executor shutdown caller |

## Synchronization ownership

The [dispatcher](15-capacity-listeners.md#one-owner-for-grants-and-entry) chooses the gate as its decision lock once. It rotates the cursor and checks a registration's demand under that lock. Later, when the offered task reaches the head of the FIFO, the gate charges the place and records the owning invocation together. The caller installs any expiry timer and performs any final pool check after unlocking. `publishChanges` delivers wake-ups and cancels detached alarms outside the monitor.

For `onAdmissionGrantedWhenPoolHasRoom`, the [listener](15-capacity-listeners.md#follow-one-callback) checks pool capacity again after leaving the admission monitor. If it finds no room, it releases the held place without entering the application or creating a send. It never waits for a connection while holding that place. `Place.availableForEntry()` verifies elapsed expiry before entering the callback, even when the timer is late. `Place.consume()` checks again at submission.

A scheduled caller can make the same two checks with `reserveIfPoolHasRoom()`. Its immediate request respects earlier waiters. The caller owns a returned reservation. The first call to send or close takes the owner and place together under the reservation monitor, then releases the monitor before entering the Mailer or returning the place. A spent reservation can no longer keep the Mailer alive.

## Race: a reservation expires while the timer is busy

Imagine one worker and no queue. A dispatcher reserves the worker for 50 ms, then stops responding. A second sender waits. The timer thread is busy, but the second sender still gets a turn.

```mermaid
sequenceDiagram
    participant Waiter as First live waiter
    participant Gate as MailSendAdmission
    participant Alarm as Deadline worker
    Waiter->>Gate: Join FIFO behind a held place
    Gate-->>Waiter: Wait until expiry or earlier stop
    Waiter->>Gate: Recheck monotonic time under monitor
    Gate->>Gate: Retire every due grant once
    Gate-->>Waiter: Admit if still eligible
    Alarm->>Gate: Late alarm for old grant
    Gate-->>Alarm: Already retired
```

Untimed places live in a set. Timed places are ordered by deadline, with a sequence number to separate equal deadlines. Prune expired entries before inserting a new deadline so live deadlines remain comparable across clock wrap. An immediate caller can discover expiry but cannot pass a waiting caller. The FIFO head waits for the earliest of its own deadline, its wait limit and the next expiry. If that caller leaves at the same instant, removing its ticket must still expose the opening to the next waiter or listener.

## When can another caller use the worker?

Suppose the Mailer has one worker and no queue. SMTP accepts the message and the transport returns to the pool. While the result observer is running inline, another caller still cannot reserve a place. A synchronous continuation on the completion future can see its receipt while that same worker is busy running the continuation. The worker returns its place in `MailSendExecutor.afterExecute` when the task exits.

An observer handed to another executor can run much later. Once the handoff returns, the send can finish without waiting for that observer to run. With a waiting slot, a competing reservation can also succeed while the worker is busy. It reserves admission and says nothing about when its own email will start.

[WorkerReleaseTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WorkerReleaseTest.java) holds these boundaries open, probes from a second caller and claims every place after exit. The [worker scenarios](../../tools/mail-execution/README.md#when-a-successful-send-returns-its-place) use the built-in executor. Work stopped before execution follows the separate rule below.

## Race: reporting and removal finish in either order

A is sending and B is queued. B expires. The executor removes B and the reporter starts B's observer. Its old place can now go to C. If C expires while that observer blocks, C leaves the queue and `getPendingCompletionCount()` becomes one. All callers still see the same full gate. When the reporter takes C, its place returns before C's observer runs.

Each `MailSendOperation.Turn` uses a private `ReportHandoff` for one atomic exchange between the executor and the reporter. When `claimReport` retires a turn for the completion worker, it marks that turn as awaiting reporting. The executor calls `Turn.holdPlaceUntilReporting` under its own gate. If the marker is still present, the executor installs that gate’s release action and counts one pending completion. This also covers a borrowed facade hiding the real executor.

If the reporter takes the action, it calls `reportingStarted` after leaving the operation monitor. If it arrives first, it clears the marker and the executor releases the place when the turn leaves. The gate never takes the operation monitor. The [send and retry specification](../../tools/mail-execution/README.md) explores both orders.

### When the first completion worker cannot start

Imagine cancelling a queued invoice. Its old executor task is now harmless, but the application
still needs the cancellation result. Starting a thread can call back into the application and throw.
If startup fails before the worker takes responsibility, losing that result would also leave the
Mailer waiting for the invoice at shutdown.

`completeUnstarted` puts the report in the completion worker's queue once. If starting the worker
throws, it tries to start the same worker pool once more. Even when a second cancellation arrives
during construction, only the reporting worker takes results. The cancellation caller and deadline
worker never run the application observer.

If both attempts fail, the queue keeps the report. A later caller posting another report can start
the worker. A shutdown worker already waiting for the drain, or one that starts later, can help too.
`awaitShutdown` listens for another failure before asking for a worker, since a competing launch may
still fail. An idle Mailer has no periodic restart. Progress depends on another opportunity to start
a worker and on the observer returning. [ADR 0016](../adr/0016-bounded-async-admission-and-shutdown.md#starting-the-completion-worker-after-cancellation)
explains why the deadline worker stays out of this recovery path.

[ReporterHandoff](../../tools/mail-execution/ReporterHandoff.tla) checks the two orders around shutdown.
[ReporterStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReporterStartupTest.java)
holds the observer open and checks the result, reporter thread, admission count and eventual drain.

## Race: a retry is cancelled before insertion

The dispatcher matches the waiting ticket and publishes a new `PENDING_TURN`. Cancellation can then retire the operation before the executor can see anything to remove. The executor checks the control before admission and the retirement state after handing off the individual `Admitted` wrapper. If removal loses to a worker, `runTurn` skips retired work and `afterExecute` ends physical ownership. The original SMTP refusal remains available to the completion path.

## Race: two places return while one caller waits

The first release wakes the FIFO head. If a second place returns before that waiter resumes, both releases still see a pending ticket and leave the listeners asleep. The gate charges the waiter and checks the remaining room as it takes the ticket off the queue. It publishes the opening before installing a timed reservation’s alarm, so a slow scheduler cannot hold up an unrelated grant. A cancelled head also exposes any spare capacity. An immediate admission creates no new opening. [CapacityDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CapacityDispatchTest.java) holds the monitor across both returns for a waiting send and a waiting reservation.

The queue policy controls the initial wait. The total send deadline can shorten it. The caller checks the control outside the admission monitor before counting a queue wait timeout. An expired send budget therefore takes effect even when the alarm thread is busy. An interrupted ordinary submission restores the caller's interrupt flag and reports `CAPACITY_WAIT_INTERRUPTED`. An interrupted direct `waitUpTo` propagates `InterruptedException`. A successful direct reservation starts no mail-send clock until used. See [the three time budgets](04-stop-and-deadline-control.md#time-before-a-send).

## Race: the last worker expires while a place is held

```mermaid
sequenceDiagram
    participant App as Report generator
    participant Gate as MailSendAdmission
    participant Worker as Executor
    App->>Gate: Reserve last place
    Worker->>Worker: Idle worker expires
    Note over App: Render report without a worker
    App->>Gate: Consume held place
    Gate-->>App: Place now counts as admitted
    App->>Worker: Execute with a fresh worker
    Worker->>Gate: Return place in afterExecute
```

After a worker finishes its task, `afterExecute` gives back capacity just before that worker can receive the next handoff. If the physical offer misses this gap, `handOffDuringWorkerTurnover` prestarts a worker and retries the transfer of the already admitted task. The zero-capacity queue stores no task. The submitting thread never performs the send. Buffered offers also check worker availability after handoff.

## Who returns one physical place

The JDK can hand the task to a worker while the caller is still in `execute`. Each `MailSendExecutor.Admitted` wrapper protects a single execution turn, even when the same email later retries. The wrapper monitor protects only the following decision.

```mermaid
stateDiagram-v2
    [*] --> PENDING: admitted
    PENDING --> STARTED: worker enters run
    PENDING --> FINISHED: removal or failed handoff wins
    STARTED --> FINISHED: afterExecute wins
    FINISHED --> [*]: finishTurn releases or transfers the place
```

The wrapper monitor covers only `start` and `claimExit`. Queue operations, the send itself and entry into admission
all run outside it. A thread factory can still throw while a different worker picks up the buffered wrapper.

| Where the worker paused | Who can retire the wrapper? | Who can decide the send? |
| --- | --- | --- |
| The JDK took it, before `Admitted.start` | The failed starter can win `claimExit(STARTUP_FAILED)` even if queue removal failed. A later `run` and `afterExecute` do nothing. | The initial caller can report failure. A retry already owes an asynchronous result. |
| After `start`, before `Turn.readOperation` | Only the worker, in `afterExecute`. | A winning retirement detaches the operation. The worker then reads `null`. |
| After reading a live operation, before `runTurn` checks `current` | Still the worker. | A winning retirement clears `current`. The worker skips the action even with its saved reference. |
| After claiming `current` under the control monitor | Still the worker. | Running work checks for a stop. A late handoff failure cannot replace its decision or retire a successor. |

[MailSendPeerStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendPeerStartupTest.java)
holds the first turn between wrapper start and logical claim.
[MailSendExecutorTest.aLateHandoffFailureCannotReturnTheRunningWorkersPlace](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendExecutorTest.java)
holds the worker inside the task. [MailSendRetryHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetryHandoffTest.java)
also pauses a retry on each side of the volatile read.

[WorkerHandoff](../../tools/mail-execution/WorkerHandoff.tla) supplies these physical steps to
[SendRetry](../../tools/mail-execution/SendRetry.tla) on the first turn and each retry. Once the worker claims the
send, the running turn records its exit obligation. Checking the change of owner matters even if the free count stays zero.
The `handoff` entry in the [wait inventory](../../tools/mail-execution/wait-contracts.json) identifies the submitting thread
and the workers it needs. Progress also assumes a started worker eventually runs again to return its place.
[NoWorkerFairness](../../tools/mail-execution/SendRetry-NoWorkerFairness.cfg) drops that assumption so a stopped turn can keep its place indefinitely.

## When a worker cannot start

On the initial submission, when startup failure wins the physical exit, `finishTurn(STARTUP_FAILED)` gives back the place before
`finishRejectedAdmission` freezes the result on the caller. A stop in that gap can take priority over a
library capacity failure. A thread factory’s own `RejectedExecutionException` after handoff survives as the
original exception.

A buffered task can instead lose its worker when the factory keeps returning `null`. The thread removing
the task can arrange reporting before it reaches `leftExecutor`. A peer can even remove the task while
the original caller is still inside `execute`. That call can return or throw while the peer still owes the
place. A Mailer borrowing the executor can finish closing once its own work is complete. The executor
remains responsible for the physical exit.

A worker can also exit after an uncaught error while a second task is queued. The JDK normally replaces that worker. `MailSendExecutor.WorkerLoop` checks for stranded tasks after that attempt. On failure it uses the same restart and retirement rules as the original handoff. The current worker marker covers replacement, including a factory that calls back into the Mailer.

The JDK can count a worker while its thread is still being created. With one worker and one queue place, B can therefore return a handle while A is still starting the only worker. The built-in factory skips inheritable thread-local hooks. This prevents a caller's context-copying code from holding up worker creation or failing it.

`MailSendExecutor.finishTurn` gives the winning withdrawal or worker exit one path back to admission. A first submission can report startup failure directly to its caller. An admitted retry needs the completion worker even if thread creation threw before queue insertion. Record the report obligation before releasing the physical turn. The second acknowledgement returns the place. An unadmitted retry has only its retry permit. If there is queued work and no live worker, `restartQueuedWork` tries to start a replacement.

An application that changes the exposed executor's thread factory can make it return `null`. The JDK may then accept a buffered task without starting any worker. Record that specific failure, try another worker and complete work still stranded in the queue exceptionally. With direct handoff, the initial caller sees the failure immediately. An admitted retry still needs its asynchronous report. A worker still being created by another thread is not evidence that the factory declined.

```mermaid
sequenceDiagram
    participant A as Caller A
    participant E as Built-in executor
    participant B as Caller B
    participant R as Completion worker
    A->>E: Admit A and start the only worker
    B->>E: Queue B behind that worker
    E-->>B: Return handle
    E->>E: Startup fails, release A and try replacement
    alt Worker available
        E->>E: Run B normally
    else Replacement fails and removal wins
        E->>R: Report unstarted B once
        R-->>B: Failure and no new receipt
    end
    E-->>A: Original startup failure
```

The recovery thread can call `finishTurn(STRANDED)` only after it removes B's wrapper. It must still win
`claimExit`. In a different ordering B's submission can still be inside `execute`. Its startup failure can win that
decision between removal and the peer's exit claim. Conversely, a peer that already claimed exit still owes
`leftExecutor` even if the original caller reports failure first.
`MailSendOperation.Turn.workerUnavailable` uses the existing completion path, including the previous refusal on a retry.
Checks and probes have their own futures. Neither the second caller nor the recovery thread runs the queued SMTP work.
Application executors own their own guarantees about accepted tasks.

[MailSubmissionOutcomeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSubmissionOutcomeTest.java) holds worker creation open in `aFailedWorkerStartCannotStrandAnAlreadyAcceptedSend`. It checks both successful replacement and an unavailable replacement, including queued connection checks and shutdown. `ownedWorkerStartsWithoutInheritingTheSubmittingApplicationsState` installs a throwing inheritance hook.

## Who can start a connection check

A borrowed executor can queue a probe, fail to create a worker and run the saved task on a later
submission. For async `testConnection()` and both kinds of probe, `ConnectionCheck.claim()` takes
the pending action and future out of the task in one step. Only the first caller gets them.

Pickup also determines which thread must be free to run a diagnostic. For example, an
executor can run a test immediately inside a settings getter. The future then carries
the [same-thread refusal](../adr/0016-bounded-async-admission-and-shutdown.md#checks-during-route-capture).
If a separate worker picks up the test, it checks its own circumstances. The getter
must let go of the settings before waiting for that worker.

| Who takes the action | What the caller can observe |
| --- | --- |
| Worker | The worker checks for cancellation and [Mailer shutdown](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running). If admitted, it owns the exchange and cleanup. An executor exception after pickup cannot replace its result. |
| Submitting thread after scheduling fails | Rejection yields a failed future with `MailSendRejectedException`. Other runtime failures keep their cause. Running the saved task later cannot request credentials or open a socket. |
| Failed worker replacement | `workerUnavailable` fails the future. A later worker finds an empty task. |

An `Error` from `execute` propagates on the submitting thread in either order. The task may already
have run when the caller sees the error. [MailerPickupContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerPickupContractTest.java)
checks both orders, including what happens when unrelated work later starts a worker.

## Race: shutdown happens while a capacity waiter succeeds

The Mailer counts work being scheduled so completion and observers remain safe during close. If closure wins, the initial wait fails with `EXECUTOR_SHUT_DOWN`. If a transfer wins, the Mailer drains that operation even if the JDK task has yet to start. A parked retry still belongs to the [Mailer lifetime](02-mailer-lifecycle.md#what-counts-as-active). It can compete for a new executor place during drain, even though it gave up its previous one.

For example, one caller holds the only place and a second waits for a reservation. When shutdown revokes the first place, the second caller becomes ineligible immediately. A retry that returns before the waiting thread wakes can use the free worker. A live retry already in the FIFO keeps its turn.

For example, hold the last reservation while an admitted retry waits. Start shutdown and
let a newer retry ask for the place before the older one wakes up. The older retry still
enters first. Checking only that the queue eventually empties would also pass if shutdown
had dropped that retry altogether.

A timed reservation can also win a place just before shutdown revokes it. If the scheduler then refuses its alarm, the caller gets `EXECUTOR_SHUT_DOWN` with the scheduler error attached as a suppressed exception. If the gate is still open, the caller sees the scheduler error directly and another caller can use the returned place. `MailSendAdmissionTest` checks both orders.

The [timer replays](../../tools/mail-execution/README.md#reference-coverage) include forced orders and an open race. In `alarm-race`, a caller who has seen the grant revoked cannot also receive the raw scheduler failure. Both individual observations are legal in different schedules. The whole history must agree with one schedule.

## Reporting the initial admission decision

Executor admission and physical queue entry can be observed separately. A retry in `handOffDuringWorkerTurnover` has a place but may still be waiting for pickup. A borrower also counts asynchronous work before executor admission begins. The [shared shutdown decision](02-mailer-lifecycle.md#closing-another-mailer-from-an-observer) uses this lifecycle information because a queue snapshot cannot distinguish these cases.

A Mailer can borrow another Mailer's executor. If the owner has reserved its last place, the borrower sees the owner's `QUEUE_FULL` decision on its individual outcome. `MailSendExecutor.refusedByGate` identifies the exact failure for `MailSendOperation.finishRejectedAdmission`. A caller-supplied executor can also signal rejection through `RejectedExecutionException`. After admission, worker creation failure leaves the reason absent even if the thread factory throws another send's rejection. The original exception remains available on the outcome.

## Invariants and boundaries

Synchronous sends do not join the FIFO. A simple batch takes one executor place even when its iterator yields thousands of emails. A supplied executor controls its own admission. Calling a blocking wait from a worker which must itself free the last place can still delay progress. An application must avoid dependency cycles in its own handlers.

## Tests and the interleavings they establish

[ReservationExpiryTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReservationExpiryTest.java) holds alarm installation open and lets the deadline pass independently of alarm delivery. It checks expiry on callback entry and on transfer, with and without a successor already using the place. [WorkerReplacementTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WorkerReplacementTest.java) follows an ordinary job or a retry across worker loss. A retry that cannot run retains the previous 451. [BufferedWorkerStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BufferedWorkerStartupTest.java) covers a null thread factory even when the JDK accepted the task into its queue.

[RetryWorkerJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryWorkerJoinTest.java) blocks the completion thread with an earlier cancellation, then kills the worker with a retry queued. If the replacement fails, one place goes to the competing sender. The other remains in `getPendingCompletionCount()` until reporting starts. The test probes both places again after the send finishes.

[AdmissionHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AdmissionHandoffTest.java) keeps a waiting callback from resuming until another caller has tried an immediate reservation. A withdrawn ticket cannot hide an opening. A live ticket keeps its turn. The two-place case checks the opening announcement separately from the next offer. [DirectPoolClaimTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DirectPoolClaimTest.java) gives a successor the expired place before the original pool check returns. Room, a full pool and an exception must all leave that successor in control.

[MailSendAdmissionTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendAdmissionTest.java) runs generated actions against a separate ledger of granted, admitted and pending turns. It checks each transition against a controlled clock, including direct handoff and bounded queues. Separate races block the timer, withdraw the FIFO head and cross clock wrap. The public Mailer test holds the actual deadline worker while a waiting sender takes an expired place.

`aBlockedCancellationReportBoundsAllThreeWaysToAdmitMoreWork` exercises send, reservation and listener pressure through the Mailer. `aWorkerTakingTheStoppedTaskDuringRemovalReturnsExactlyOnePlace` forces worker pickup during removal. `aWrappedMailerExecutorAlsoGetsItsPlaceBackWhenReportingStarts` exercises an executor hidden behind an application wrapper. `aDelayedDeadlineAlarmDoesNotTurnTheSendDeadlineIntoAQueueRejection` holds the timer thread past the send budget.

| Test source / method | Evidence |
| --- | --- |
| [MailSendExecutorTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendExecutorTest.java) — `aWaitingSenderRestartsWorkersThatExpiredWhileThePlacesWereReserved` | Holds every place until the idle worker expires, then releases a reservation. Capacities zero and one both execute once on a non-caller thread without a rejection count. |
| Same — `failedReplacementAfterAbruptWorkerExitRetiresAlreadyQueuedWork` | The replacement factory throws or declines after an abrupt worker exit. A queued connection check must finish and give its place back. |
| Same — `anIdleExecutorRestartsAfterItsLastWorkerExpires` | Repeats send/complete/confirmed-worker-expiry twenty times. |
| Same — `shutdownReleasesAnAdmissionWaiterAndDoesNotDiscardAcceptedWork` | Confirms the producer is timed-waiting before shutdown, checks prompt shutdown rejection and completion of previously queued work, for capacities zero and one. |
| Same — `concurrentProducersCannotOversubscribeTheWaitingQueue` | Holds two workers, races 24 producers for five queue slots, checks exactly five accepted and 19 queue-full rejections, then verifies those five execute. |
| Same — `capacityExcludesActiveWorkers` | Saturates three workers and separately fills configured waiting slots for capacities zero, one and four. |
| [MailSendQueueTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java) — `boundedWaitAdmitsAfterCapacityIsFreedWithoutRunningOnTheSubmittingThread` | Releases a held custom transport, observes all submitted emails, and checks the admission caller did not execute transport work. |
| Same — `zeroCapacityRejectsWhileBusyAndBoundedWaitingCanTimeOutOrBeInterrupted` | Checks capacity timeout plus interrupt rejection and preserved caller interrupt flag. |
| Same — `rejectionIsObservedOnCallerAndDoesNotOpenBatchOrConnectionTestResources` | Checks caller-thread outcome, no started timestamp/receipt, untouched rejected batch iterable, and no rejected connection-test invocation. |
| [MailSendOperationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java) — `admissionUsesTheRemainingDeadlineAndReportsOnTheSubmittingThread` | Uses a send deadline shorter than capacity wait, checks timeout/caller notification and zero execution of expired work. |

The [public queue tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java) cover FIFO order in `reservationsAndSendsShareArrivalOrderAndDoNotBarge`, worker expiry in `aGrantSurvivesExpiryOfTheLastIdleWorker` and closure during a pending send in `closingRejectsAWaitingSendBeforeTheBusyWorkerReturns`. These tests force specific interleavings. They cannot enumerate every instant when a worker can expire.
