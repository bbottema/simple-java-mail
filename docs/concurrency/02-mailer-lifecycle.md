# Mailer operation lifetime and graceful shutdown

This lets shutdown wait for the work the Mailer still owns without making a send worker wait for itself.

[Catalogue](README.md) · [Send operation](01-send-operation.md) · [Executor admission](03-executor-admission.md) · [Cross-machine contracts](08-cross-machine-contracts.md)

## Where to read the code

| Source | Relevant methods |
| --- | --- |
| [MailSendOperations](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java) | `beginEmail`, `begin`, `openScope`, `withinOperation`, `finished`, `shutdown`, `claimCleanup`, `finishShutdown`, `completeUnstarted`. |
| [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) | `withOpenConnection`, `closeAsync`, `drainExecutorAndCloseConnectionPools`, `close`. |
| [SendMailsWithOpenConnectionClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsWithOpenConnectionClosure.java) | `runOpenConnectionCallback`, `openSmtpTransport`, `sendMail`, `closeTransportIfOpened`. |
| [MailSendOperation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java) | `executeWork` and `finish` install context and release lifetime bookkeeping. |

Each Mailer has one `MailSendOperations` owner. It counts all active operations and borrowed scopes for shutdown. Each [`MailSendOperation`](01-send-operation.md) coordinates its own work. An async retry can give up its executor place while it still counts against shutdown on several Mailers.

`MailSendOperations` starts a deadline worker (`sjm-deadline-*`), a serial terminal-reporting worker (`sjm-control-completion-*`) and a [retry dispatcher](11-mail-send-retries.md#one-async-retry-turn) on demand. Synchronous sends run on the caller. Async sends use the configured executor. The separate terminal worker handles sends retired before execution so a slow observer cannot occupy the deadline watcher.

The Mailer's built-in send, deadline, control-completion, retry, capacity and shutdown workers start with the provider class loader captured at construction. Skipping inheritable thread-local hooks keeps application code out of worker creation. A retained public send handle releases its stop action at cancellation or completion, so that reference cannot keep the scheduler and Mailer alive.

## States are derived, not an enum

The built-in gate publishes closure to new callers. A Mailer borrowing an executor reads its own `closing` flag instead. When `closing` is set and `active` reaches zero, `claimCleanup` sets `cleanupStarted` once. The winner signals shutdown to the private workers and completes `drained`. The Mailer still has to finish its own cleanup before `closeAsync()` completes.

```mermaid
stateDiagram-v2
    [*] --> Accepting
    Accepting --> Accepting: begin or openScope increments active
    Accepting --> Accepting: finished decrements active
    Accepting --> Draining: shutdown with active greater than zero
    Accepting --> CleaningUp: shutdown with active equal to zero
    Draining --> Draining: finished but active remains positive
    Draining --> Draining: retainCurrentScope extends admitted work
    Draining --> CleaningUp: last finished decrements active to zero
    CleaningUp --> Drained: finishShutdown signals private workers and completes drained
    note right of Draining
        begin and openScope now reject.
        Existing work is not cancelled.
    end note
```

| Event | Guard / state change | Acting thread |
| --- | --- | --- |
| `begin(success, failure)` | Check closure and increment `active` under the owner monitor. Construct the control outside it. A failed initialization releases the count. | Send caller or open-connection caller. |
| `openScope()` | Use `tryOpenScope()` and throw if this Mailer has closed admission. | Open-connection caller or delegated sending thread. |
| `tryOpenScope()` | Admit a selected peer or a connection check under its owner monitor. A closing Mailer declines before the operation uses its resources. | Selecting thread or thread starting the check |
| `retainCurrentScope()` | An already admitted operation can extend its participant's lifetime through submission and cleanup. An unrelated caller cannot create a new scope during drain. | Executing send or retained connection |
| `beginAsyncEmail` / `beginAsync` | Record the active operation and, for a direct borrower, worker demand before executor admission. | Sending thread. |
| `finished` | Release outstanding worker demand and decrement `active`. The last participant can claim cleanup once shutdown has started. | Completing send thread, private completion worker or scope owner. |
| `shutdown()` | Close the built-in gate before entering the owner monitor. Record closure and claim cleanup if every participant has finished. | Shutdown initiator and dedicated shutdown thread. |
| `Scope.close()` | A scope-local `closed` flag prevents sequential double release, then calls `finished`. | Thread leaving the connection, check or delegated scope. |
| `MailerImpl.closeAsync()` | Under Mailer monitor, reuse the owned `shutdownFuture` if present; otherwise close operation admission and start the dedicated cleanup thread. Return a detached completion view. | Any caller, including one initiating shutdown without blocking. |
| `MailerImpl.close()` | Check the current operation and owned workers down the private ownership chain. Coordinate a wait on a shared worker before starting or joining shutdown. | Calling thread. |

## Closing while a producer prepares a job

An admitted operation can still be inside `Executor.execute`. `MailSendOperations.schedule` enters the same owner scope for initial, reserved and retry handoffs. The same guard surrounds the executor call for asynchronous connection tests and probes. A blocking close inside a thread factory or rejection handler fails immediately. `closeAsync()` can request shutdown, provided that handler returns without waiting for it. See [MailSubmissionOutcomeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSubmissionOutcomeTest.java) (`rejectionHandlerCannotWaitForItsOwnHandoffToDrain` and `workerCreationCanFailWithAnotherSendsRejectionAfterAdmission`).

A retry can retain the initiating Mailer A, an intermediate B and the selected destination C. The operation marker checks the retained scopes at the instant a callback asks to close a Mailer. A blocking close for A, B or C during that handoff fails immediately. An unrelated D can close. As each scope is released it ceases to count, even if an executor decorator is still returning from an inline call. [MailSendRetrySmtpContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java) exercises both rejection and inline execution on that route.

`MailSendOperations.shutdown` closes the owned admission gate before waiting for the active count. A send waiting for its **first** place is tracked while its rejection is reported. It never reaches SMTP. A waiting reservation has no active send count. The gate rejects both waiters and revokes holds, including those without an expiry. A parked retry is already admitted and may return while the gate is draining.

`MailerImpl.closeAsync` retires the [capacity dispatcher](15-capacity-listeners.md) without joining application callbacks. A registration closing on its own still lets a running callback use its place. Mailer close can revoke it. An in-progress consumption and revocation compete under the same admission monitor. An executor borrowed from another Mailer remains under that owner's control.

See [MailSendQueueTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java) for `closingWithoutAPlaceWakesReservationWaitersAndDoesNotInterruptHandlers` and `closingRejectsAWaitingSendBeforeTheBusyWorkerReturns`.

## Closing while a connection check is running

Suppose a probe is waiting for the server greeting. Another asynchronous connection test can still reach the executor's admission policy. With one worker and no queue, immediate rejection returns a failed future while the probe is still waiting. Calling `closeAsync()` closes admission and returns a future without waiting for the greeting.

`MailerImpl.withConnectionCheck` serializes physical tests and probes under a separate lock. Once inside, it obtains a scope from `tryOpenScope()` before using the Session. Shutdown waits for that scope, including for synchronous probes and checks running on borrowed executors. The operation marker prevents a custom check from calling blocking `close()` on itself. Refuse new checks before handing them to a borrowed executor once shutdown is visible. A previously queued check rechecks closure at execution. Scheduling alone creates no scope.

[Timed cluster validation](06-pool-claims-and-leases.md#lock-and-signal-ownership) can inspect a different Mailer's Session. `DestinationConnectionObserver.checkDeadlineSupport` uses the caller's existing scope on its own member. It briefly borrows a live peer's scope before touching that Session. A peer closing before this step cannot be selected and a stale observer cannot touch a replacement owner's Session. [PoolCapacityWatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolCapacityWatchTest.java) blocks the check through closure and then reuses that Session.

## Retiring an outbox before closing the Mailer

Use [registration retirement](15-capacity-listeners.md#retiring-one-registration) when a handler should finish preparing and handing off an invoice. Await `registration.closeAsync()` first, then `mailer.closeAsync()`. The first future covers application handlers and unused grants. The second covers admitted sends and Mailer cleanup. A database continuation handed to a separate executor belongs to the application. Keep that executor alive until all sends finish, then drain its writes.

Calling `mailer.closeAsync()` directly still shuts admission and revokes unused places. A callback can start shutdown without holding it open.

## Lock and ownership map

| Mechanism | Protects / owns | Nesting and waiting rules |
| --- | --- | --- |
| `synchronized (MailSendOperations)` | The active count, borrowed-worker demand, the start of draining and the right to initiate cleanup. | `enter` reads the built-in gate's published lifecycle without locking it. A borrower checks its executor's wait records before sealing entry. |
| [WorkerCloseWaits](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/WorkerCloseWaits.java) | Blocking calls on one built-in executor. | The target's lifecycle decision may enter this monitor. Only inspect the supplied owner snapshots here. Never take a Mailer lock, invoke application code or wait here. |
| `synchronized (MailerImpl)` | Publication and reuse of the owned `shutdownFuture`. | `closeAsync` stops logical admission through the owner while holding this monitor; it does not wait there or shut down the executor before retry drain. |
| `connectionCheckLock` | Physical connection tests and probes on this Mailer. | Only executing checks take this lock. The shutdown thread waits for the running check through the active count. |
| Session Properties monitor | Exclusive construction ownership token and converter retirement. | Claim before configuration; retire only the exact owner's token after drain/cleanup succeeds. No configuration, pool callbacks, I/O or waiting while held. Distinct Sessions sharing Properties still conflict. |
| `CURRENT_OPERATION` | Per-thread stack of participating Mailer-operation owners, including required inline callbacks. | No lock. Push owner, run immediately, restore/remove in `finally`. Self-wait checks inspect the complete stack. |
| Executor `CURRENT_WORKER` | Identity of the SJM-owned executor whose worker is running on this thread. | `WorkerLoop` covers task execution and replacement of a failed worker. |
| `Scope.closed` | One participant's release status. | Its owner releases the scope once. A volatile read allows an executor hook to check for a self-wait across threads. |
| `ScopedMailSender.callbackThread` / `delegate` | Application access to one callback-owned connection. | Check the callback thread before reading the delegate. Clear it in `finally` before connection cleanup. An escaped sender can no longer invoke or retain the route. |
| `SEQUENCE` | Names private worker pairs uniquely. | `AtomicInteger`; no lifecycle authority. |

The dedicated shutdown thread waits on executor termination and futures after leaving both the Mailer and owner monitors. `finishShutdown` stops private workers and completes `drained` after the owner has committed the cleanup decision and released its monitor.

Closing admission and checking the active count are separate steps. When the built-in gate publishes closure, an operation already counted can finish its handoff or receive a refusal. A later `enter()` sees closure even if the shutdown thread has yet to reach the lifecycle monitor. The lifecycle monitor never acquires the gate or control monitor.

## Race: shutdown begins while a send is still reporting

```mermaid
sequenceDiagram
    participant A as Application<br/>owner
    participant M as Mailer<br/>monitor
    participant O as Operations<br/>monitor
    participant W as Send<br/>worker
    participant S as Shutdown<br/>thread
    W->>W: Send work and transport<br/>cleanup return
    W->>W: Begin inline observer
    A->>M: Acquire for<br/>closeAsync
    M->>M: Stop new logical<br/>send admission
    M->>O: Acquire, set closing<br/>active remains positive
    O-->>M: Release<br/>drained still pending
    M-->>S: Start dedicated<br/>daemon cleanup thread
    M-->>A: Publish shutdown future<br/>release Mailer monitor
    S->>S: Await logical operation drain<br/>including parked retries<br/>No SJM monitor held
    W->>W: Observer returns<br/>Complete result and<br/>inline continuations
    W->>O: Acquire, decrement<br/>active to zero
    O->>O: Claim cleanup
    O-->>W: Release owner monitor
    W->>W: Stop private workers and complete drained
    W->>W: Restore context<br/>task returns
    S->>S: Shut down owned executor<br/>await termination
    S->>S: Close connection pools and owned failover Mailers<br/>retire Session ownership<br/>complete shutdown future
```

If the send uses a caller-owned executor, shutdown skips executor termination entirely, but still waits for SJM's accepted operations. Already cancelled wrappers can remain queued in that external executor without retaining active SJM work. SJM never shuts down that executor or an observer executor.

Accepted sends are drained, not cancelled. A queued/admitting operation has its own [stop/deadline rules](04-stop-and-deadline-control.md). The asynchronous shutdown future represents pool closure as well as send drain; a send result alone does not.

Session ownership is retained through that drain. Starting shutdown cannot let another Mailer replace a converter still needed by accepted work. After successful cleanup, `releaseSessionOwnership()` removes only the current Mailer's token and converter; another Mailer may then reuse the Session. Failed cleanup retains the guard. Repeating the old Mailer's already-completed shutdown cannot retire a newer owner's context. See [the Session ownership boundary](06-pool-claims-and-leases.md#session-ownership-before-registration).

Rehearsal and validation have a separate preparation context under [ADR 0014](../adr/0014-send-time-rehearsal.md#preparation-outlives-sending-resources-accepted-2-november-2026). Each call pins MIME metadata before application/content callbacks; shutdown freezes a retained view for subsequent calls. Open calls observe effective Session settings, while a later sending Session owner cannot replace an older Mailer's preparation policy. The context copies property containers, borrows opaque values and excludes sending-owner/converter registrations.

Preparation creates no accepted send and does not hold up resource cleanup or Session reuse. A caller-owned content source can therefore remain blocked while sending cleanup completes. Work deliberately run inside an accepted send or on the Mailer's owned executor still keeps that enclosing lifetime and blocking-close self-wait guard. Snapshot failure remains a preparation failure; the shutdown path still initiates its existing cleanup, including when a fatal metadata-capture Error propagates.

## Why `withinOperation` is a context marker

```mermaid
sequenceDiagram
    participant W as Executing<br/>thread
    participant T as CURRENT_OPERATION
    participant C as Inline<br/>observer
    participant M as Mailer.close
    W->>T: Save previous frame and enter operation
    W->>W: Execute work and release delegated scopes
    W->>C: Invoke observer<br/>on same thread
    C->>M: close
    M->>T: Does any frame still retain this Mailer?
    T-->>M: Yes, the initiating operation does
    M-->>C: Throw IllegalStateException<br/>Do not begin shutdown
    C-->>W: Return
    W->>W: Complete result<br/>owner.finished
    W->>T: Restore the previous frame or remove the marker
```

The marker also surrounds synchronous sends, sends running on caller executors, private queued-completion work, and the full open-connection callback. Nested calls do not simply clear the marker: restoring the prior value preserves the surrounding operation after nested work returns or throws.

Each execution frame checks the current participants. Suppose A reaches B, then C, whose cluster selects D. The initiating Mailer A owns the operation. The route retains one scope for each distinct delegate B, C and D. If D cannot be retained, release C then B. If an inline executor completes the route before returning, a close check sees immediately which delegates have already left. A surrounding operation still protects its own participants.

A retained batch keeps those scopes through the inline observer and across a replacement attempt. The new route takes ownership before the old route releases its delegates. The stage list still determines which message locks apply and where a later email can resume. It cannot tell whether a live scope still belongs to this thread.

The guard cannot detect arbitrary cross-thread cycles involving application locks or futures. Calling `closeAsync().get()` explicitly
from one's own callback also bypasses the convenience `close()` guard; initiating shutdown and waiting for it are different actions.

### Closing another Mailer from an observer

An inline result observer still occupies the worker that called it. Suppose B borrows A's only worker. If A's observer calls `B.close()` while B needs that worker, the call throws `IllegalStateException`. B may have entered its lifecycle without reaching the queue yet. The reverse call matters too. Even after A's own operations finish, closing A waits for the worker running B's observer to terminate.

```mermaid
sequenceDiagram
    participant W as A's worker
    participant B as Borrowing Mailer B
    participant E as Shared executor
    W->>B: Request blocking close
    B->>B: Check active scopes and worker ownership
    opt B has unfinished async work on this executor
        B->>E: Check remaining workers and waiting callers
        E-->>B: Reserve a wait or refuse
    end
    alt Refused
        B-->>W: Throw and preserve existing shutdown state
    else Permitted
        B->>B: Seal entry in the same decision
        B-->>W: Start or join cleanup
        W->>W: Await the future outside both monitors
        W->>E: Retire any reservation on every exit
    end
```

With two workers, one can wait while the other picks up B's send. If the second calls close on another borrower needing the same executor, the second wait is refused. When B's and C's callbacks wait on each other, even a third worker cannot finish either callback. Each live wait records its callers and target until the call returns or throws. The executor checks the chain before accepting another wait.

An idle borrower or one with only an independent synchronous send needs no reservation. A cancelled queued send can release its worker dependency when the private reporter takes over. Inline processing on the borrowed worker retains the dependency through observer and future completion. A privately constructed failover child also protects its parent against a blocking self-wait. A supplied failover Mailer keeps its own lifecycle.

An indirect wait can still occur across independent executors. A previous send from A through B can count towards B's lifetime during a retry delay. Its next turn needs A's worker. B's own queue can be empty throughout.

When that dependency is possible, initiate `B.closeAsync()` and let the observer return. Await completion from an independent application thread. Waiting on the future inside the observer recreates the same dependency. An independent B with work that can finish on its own worker can still close normally. The [dependency checks](../../tools/mail-execution/README.md#who-can-end-a-wait) exercise both arrangements.

### Closing from a pool callback

Suppose B’s provider is closing a connection. It calls `A.close()` while A is still trying its primary relay.
If A then fails over to B, A can wait for the same worker that is still inside the provider. A lookup of A’s
current destination would have missed that possibility. Two providers can also join each other’s shutdown
after all sends have finished.

The [pool callback scope](../../modules/core-module/src/main/java/org/simplejavamail/api/internal/batchsupport/PoolCallbackScope.java)
marks the physical work on the thread doing it. Both `MailerImpl.close()` and `BatchTransportExecutor.close()`
check it before entering lifecycle locks. A completed shutdown still supplies its original result, including failure.
An unfinished wait throws `IllegalStateException` even for another instance. Refusal leaves an open target usable
and lets an existing shutdown continue. A failed launch of standalone cleanup leaves a retry due.

The registering thread enters the scope while publishing the pool. Creating a worker can consult an overridden
context class loader, and updating the registry can invoke the cluster key. Both calls run before the new worker
can protect itself. A reentrant close here could otherwise wait for cleanup that needs the registration monitor.
The earlier inspection of a disconnected transport owns no registration and remains independent.

Call `closeAsync()` or standalone `shutdown()` inside the callback, return, then observe completion from independent
code. Calling `get()` or `join()` inside that same callback can recreate the wait. Ordinary send observers, provider
submission, application batch bodies and disconnected registration checks keep their existing rules outside
[physical pool work](06-pool-claims-and-leases.md#who-runs-physical-pool-work). An ordinary worker still checks
the operations it owns and the workers its target needs.

## What counts as active

| Work | Lifetime counted by `active` |
| --- | --- |
| Ordinary synchronous/asynchronous send | From successful `begin`, through preparation/admission/execution, cleanup, inline observer or handoff, and private future completion. |
| Simple batch | One operation for the complete batch; per-email observers execute within it. |
| Delegated destination | A scope on every participating Mailer. A retained batch keeps these scopes during primary reconsideration and release. A closing intermediate can drain an existing batch without accepting another one. |
| Open connection | One scope for opening, callback gaps, per-email sends and final transport cleanup; opening and each email also register nested operations. |
| A queued send retired by cancellation | Remains active until terminal reporting finishes on the private completion worker. |
| Observer accepted by an external executor | Only the handoff is counted; its later application work is not. A direct executor runs within the counted handoff. |
| Non-async future continuations | Those executed by the finishing thread can delay `complete(...)` returning and therefore delay `finished()`. Independent async continuations are not joined. |
| Connection tests and probes | `withConnectionCheck` owns a scope from the start of the actual check through cleanup, including on borrowed executors. Both checks fail with `IllegalStateException` before scheduling on a closing Mailer. A queued check tests closure again before starting. Actual scheduling rejection uses `MailSendRejectedException`. The owned executor also drains its own queue. |

Open-connection scope accounting is separate from deadlines: application gaps and final scope cleanup have no send deadline, while opening and each email have their own control. Keeping `active > 0` through those gaps prevents pool shutdown from racing the still-open scope. The callback's `MailSender` is a scoped, sequential helper, not a concurrent shared transport.

Supplied failover Mailers are borrowed and remain independently owned. A parent closes only privately constructed named Mailers, after its work drains.
Construction failure rolls back those owned resources, not supplied Mailers or executors. See [connection failover](10-connection-failover.md).

## Standalone batch executor lifecycle

[`BatchTransportExecutor`](../../modules/batch-module/src/main/java/org/simplejavamail/batch/BatchTransportExecutor.java) owns a separate
operation counter, executor and pool engine. It does not enter `MailSendOperations` or produce Email observations. Its shutdown contract follows
the [standalone clarification in ADR 0016](../adr/0016-bounded-async-admission-and-shutdown.md#standalone-batch-shutdown-accepted-22-october-2026).

If executor startup throws an `Error` before submitted work starts, retire that operation's admission accounting and propagate the same `Error`.
Graceful shutdown does not wait for work that was never started. This does not close a supplied executor or retire another accepted operation.

| Boundary | Owner and ordering |
| --- | --- |
| Admission | `lifecycleMonitor` protects OPEN/CLOSING/CLOSED, the accepted-operation count and forced-shutdown escalation. Closing stops new work. |
| Registration | Inspect the Session and capture its token source outside the facade monitor. Recheck entry under the monitor before publishing the inspected Session. Shutdown may win while inspection runs. |
| Actual cleanup | Private `shutdownCompletion` represents the current drain, owned-executor termination and pool-engine shutdown. `close()` waits on this private completion. Forced escalation counts until cancellation and invalidation return. |
| Caller observation | `shutdown()` and `shutdownNow()` return fresh detached futures. Mutation, cancellation or timeout of a view cannot affect private cleanup or another view. |
| Local self-wait | `CURRENT_EXECUTION` retains a stack of facade owners through synchronous work, supplied-executor handoff and inline completion/cancellation callbacks. `close()` rejects a matching live owner. Inline completion can release the operation before `execute` returns. Each scope restores the previous frame in `finally`. |
| Cleanup startup | The caller that publishes the attempt owns startup outside the monitor. During thread construction the launcher is the only producer. A callback such as a custom thread’s class-loader lookup may call `shutdown()` but cannot block in `close()` on that executor. The worker keeps the provider class loader and skips application inheritance. If launch throws, its views fail with the original cause and the next shutdown call can claim a new launch while entry stays sealed. |

Retirement follows the callback and its inline completion work. Forced cancellation can complete an operation future before its running callback
has exited, but cleanup still waits for the accepted-operation count. Supplied executors remain open and must continue executing admitted work.
Callbacks can initiate graceful or forced shutdown and return; awaiting that shutdown from within the counted work remains unsupported. Nested
facades preserve outer owners, so entering another facade does not permit blocking close of an outer operation's owner. This does not detect
arbitrary cross-thread waits.

Submitting threads can still receive a rejection after an executor has started the task. Rejection settles only an
unstarted operation. Once a worker claims it, it owns the result and releases the accepted operation after notifying
inline continuations. Forced shutdown can report cancellation earlier, while cleanup still waits for the running callback.

[`BatchTransportExecutorShutdownTest`](../../modules/batch-module/src/test/java/org/simplejavamail/batch/BatchTransportExecutorShutdownTest.java)
contains the detached-view, reentrant handoff, provider inspection, startup retry, nested-owner and forced-escalation regressions. Its cleanup-failure case injects a
failed engine shutdown future to exercise authoritative failure propagation; it does not assert that every upstream transport-disposal failure
fails whole-pool shutdown. Existing transport release/invalidation and consumer tests retain their separate coverage.

## Tests and boundaries

[RetryEntryScopeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryEntryScopeTest.java) starts a synchronous connection check while a sender is creating a worker. A failing token source sees both owners. On return only the outer sender remains protected. [RetryTurnTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryTurnTest.java) checks the initiating, intermediate, selected and unrelated Mailers during an executor handoff that can run inline and then throw.

| Test source / method | Evidence |
| --- | --- |
| [MailSendOperationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java) — `inlineObserverTimeIsNotPartOfTheSendDeadlineAndShutdownWaitsForIt` | Holds an inline observer, asserts current-operation identity, proves drain remains pending beyond the send timeout, then releases the observer and observes completion/drain. |
| Same — `slowTerminalObserverCannotBlockOtherDeadlineSignals` | Blocks the serial completion worker in one observer; another operation's deadline signal arrives while both result futures remain pending. |
| Same — `callerExecutorWrapperNeverRunsAfterCancellationEvenWhenItCannotBeRemoved` | SJM drain completes without shutting down the caller executor; its later cancelled wrapper does no work. |
| [MailSendQueueTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java) — `closeFromAnObserverCannotDeadlockItsOwnWorker` | Callback receives `IllegalStateException`; send completes and executor remains open until its external owner closes it. |
| Same — `shutdownStopsAdmissionAndDrainsAcceptedWorkBeforeClosingPools` | Holds a running send with one queued, checks that changing one caller's detached future leaves the others pending, and verifies post-close rejection. Both accepted sends finish before shutdown returns. This fixture uses a custom transport and does not observe a live pool-close event. |
| [MailSendObserverDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendObserverDispatchTest.java) — `outcomeIsHandedOffBeforeCompletionWithoutWaitingForItsApplicationExecutor` | Mailer closes while its handed-off notification is still saved but unexecuted. |
| [MailSendExecutionControlTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendExecutionControlTest.java) — `openConnectionGetsFreshPerEmailBudgetsAndDoesNotTimeApplicationGaps` | Two successful sends share one connection despite a callback gap longer than the per-email timeout. |

`RetryEntryScopeTest.retryWorkProtectsItsOwnParticipantsUntilCleanupReturns` checks the other side of the handoff. The delegate stays protected during retry execution and cleanup, then becomes available to close before result notification. The open-connection budget test checks time spent between sends and leaves shutdown during that gap outside its assertions.

Graceful shutdown has no imposed overall timeout here. A blocked inline observer, non-async continuation, scope callback, non-cooperative application action or executor can keep it pending. The single completion worker serializes queued terminal reports; an application needing independent/buffered observer work must supply its own executor and own its drain policy. Drawing the lifecycle does not establish that arbitrary application wait graphs are safe.
