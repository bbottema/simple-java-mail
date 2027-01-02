# 08 — Cross-machine contracts

[Catalogue](README.md) · [Previous: Angus transport abort](07-angus-transport-abort.md)

Use the [execution hierarchy](README.md#execution-hierarchy) to follow one operation. Switch to the [resource ownership graph](README.md#resource-ownership-graph) when another caller can use the same place, connection or recovery history. At that boundary, identify the object both parties mean and the event that changes what a third caller can observe.

## When can a private pool start?

An invalid primary must stop its private failover Mailer from warming up. A primary whose pool
fails to start after configuration passed has a different obligation. Its child may already have
connected and must drain. The [construction model](../../tools/mail-execution/RouteActivation.tla)
distinguishes preparation, registration, warmup, retirement and Session reuse. In Java,
[the construction tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SessionApplicationContractTest.java)
hold a real greeting or the return from a child's shutdown to distinguish these orders.
During the drain, check both facts independently. The primary still owns its Session and
its provisional settings are still applied. Holding ownership alone could conceal early
restoration. A successful build also requires the last local registration check and both
members to have started successfully.

## One turn, two acknowledgements

Suppose a retry has won the last place and its worker fails to start. The send owes the application a result, and the executor still has to retire the task. The reporting thread could be busy with an earlier cancellation. Which event lets a competing dispatcher reserve the place?

```mermaid
sequenceDiagram
    participant Op as MailSendOperation
    participant Turn as One retry Turn
    participant Gate as MailSendAdmission
    participant Peer as Another caller
    Op->>Turn: Claim reporting before execution
    alt Executor leaves first
        Gate->>Turn: Record the gate to release on pickup
        Peer->>Gate: Reserve now
        Gate-->>Peer: Still full
        Op->>Turn: Reporter picks up the result
        Turn->>Gate: Release this pending completion
    else Reporter picks up first
        Op->>Turn: Clear the reporting obligation
        Peer->>Gate: Reserve now
        Gate-->>Peer: Still full
        Gate->>Turn: Executor leaves and finds no report owed
        Gate->>Gate: Release the place
    end
    Peer->>Gate: Reserve now
    Gate-->>Peer: Granted if still free and first in line
```

The [operation](01-send-operation.md) decides the terminal result once. Its `Turn` identifies this particular trip through the executor. The [admission gate](03-executor-admission.md#race-reporting-and-removal-finish-in-either-order) changes the count once both obligations have cleared. A callback can still be writing the result to storage.

The diagram applies when the completion worker owes a report for an admitted turn. To decide which rule applies,
check who claimed the send and who claimed [physical exit](03-executor-admission.md#who-returns-one-physical-place).

| Who finishes the send? | When can another caller take the place? |
| --- | --- |
| Initial caller after a failed handoff | At physical exit. The failed starter may return the place before reporting. A worker that already started or a peer that claimed exit may still hold it after reporting. |
| Completion worker after a queued stop, a stranded task or a rejected retry | After both report pickup and physical exit. A worker that read the task but lost the logical claim can still owe that exit. |
| Worker that claimed the logical turn | On worker exit, even if a future already carries the result. A parked retry competes again for a new place. |

For example, pause a borrowed executor's worker before the logical claim. The borrowing Mailer can report
cancellation, recover its [retry permit](11-mail-send-retries.md#when-a-worker-has-read-the-retry) and even
finish its own shutdown. The supplier's last executor place stays occupied until the worker skips the action and exits.

The distinction matters during backoff for an ordinary async send too. Once the previous worker has exited, the logical send still exists and its place is available again. A separate [retry ticket](11-mail-send-retries.md) limits parked work. A timer from an earlier wait cannot start a later turn.

Compare [reporter first](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-finished-before-pickup.json) and [executor first](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-removal.json). [RetryWorkerJoin](../../tools/mail-execution/RetryWorkerJoin.tla) checks the send and admission counts together. The [startup replay](../../modules/simple-java-mail/src/test/resources/mail-execution/join-retry-startup.json) holds reporting open and actually tries to reserve both places. Checking only the final SMTP receipt or the final free count would miss an early release.

## From a daemon command to a Mailer

The [CLI daemon](16-cli-daemon.md) admits a command before it borrows a Mailer. A duplicate request can occupy
another reply slot without running another command. The command uses the synchronous Mailer view, so a temporary
SMTP refusal can lead to another [submission attempt](11-mail-send-retries.md) on the same command thread.
Disconnecting a client leaves the command and its lease alone.
[DaemonShutdownRelayTest](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownRelayTest.java)
counts observers, commands and SMTP submissions separately.

## From a queue signal to one send

Use the decision owner to follow an interrupted handoff. Each row has its own winner. Returning a grant says nothing about whether an outbox was empty. A new send also cannot inherit another operation’s receipt from its exception.

| What interrupted the handoff? | Who decides what happens next? | Evidence |
| --- | --- | --- |
| A pool grant and a prepare-ahead grant share one worker | After a busy read, check published room at the offer. Confirm the live route after FIFO admission. | [MixedListeners](../../tools/mail-execution/MixedListeners.tla) · `MixedListenerReplayTest` · `listener-mixed-*` |
| The next registration leaves while the gate is full | The next surviving source keeps its turn. A new source joins at the back. | [ListenerRotation](../../tools/mail-execution/ListenerRotation.tla) · `ListenerContinuityTest` · `listener-retire-*` |
| A second listener resumes before a due timer runs | The earlier listener still learns about recovery. A later deadline retains its own alarm. An empty outbox needs an application wake. | [ListenerAlarm](../../tools/mail-execution/ListenerAlarm.tla) · `ListenerContinuityTest` · `listener-due-*` |
| A place returns between listener visits | The dispatcher keeps the next chance for the source that found the gate full. No place has been promised yet. | `DispatchAdmissionJoinTest` · `join-dispatch-opening` |
| Cancelling a withdrawn retry alarm throws | The stop remains final. The reporter still takes the ticket and releases its permit. | `RetryStopJoinTest` · `stop-alarm-failed` |
| Recording failed before cleanup or after acceptance | The send owns the receipt and failure. Optional reporting cannot veto an eligible retry or erase the outcome. | `HistoryDecisionTest` and `TerminalPublicationTest` |
| A callback wins the last place while its registration closes | Admission assigns the place and the invocation together. Retirement returns every unused place before completing. | `CapacityDispatchTest.retirementAccountsForAnAcquiredGrantBeforeCallbackEntry` |
| Two callback handoffs finish in either order | Empty or expired entry requires an application wake. A failed pool lookup outranks a rejected handoff. Returning an admission place cannot clear either wait. | `CapacityListenerModelTest.everyPairOfGrantEndingsSeesTheRightNextOpening` |
| A retained batch reconsiders a cluster | Keep the original members, choose again with current room and permissions, and stop on a newly prohibited failure. | `ConnectionFailoverTest.retainedBatchRechecksBothRoomAndPermissionAcrossTheOriginalCluster` |
| Pool lookup failed before the handler entered | The [handler’s demand](15-capacity-listeners.md#what-can-wake-a-handler) waits for a new pool observation, a resume after pause or an application wake. | `CapacityListenerModelTest.poolRecoveryRestartsAnUnreadOutboxAfterTheFinalCheckFails` |
| Thread creation fails after retry admission | The retry retains its place until both worker withdrawal and reporting pickup. While the completion worker is blocked, another caller can reserve only the remaining place. | `RetryWorkerJoinTest` · `join-retry-startup` |
| The reporter finishes first | A completed result can coexist with a charged worker place and no pending reports. The other caller gets that place when the executor acknowledges exit. | `MailSendReportFirstTest` · `completionPrecedesExecutorRetirement` |
| A peer starts the physical task while the original factory throws | The caller can still report failure before the worker claims the logical send. The worker skips the body and returns the place once. | `MailSendPeerStartupTest` · `wrapperStartedBeforeThrowButCallerClaimsFailure` |
| Handoff threw after the worker started | The [physical turn](03-executor-admission.md#who-returns-one-physical-place) stays with the worker until it exits. | `MailSendExecutorTest.aLateHandoffFailureCannotReturnTheRunningWorkersPlace` |
| No worker could start after admission | The [executor](03-executor-admission.md#when-a-worker-cannot-start) must win removal before retiring a queued turn. The operation chooses one terminal report. | `MailSubmissionOutcomeTest.aFailedWorkerStartCannotStrandAnAlreadyAcceptedSend` |
| A participant closes during recovery | The [retained route](10-connection-failover.md#retained-scopes-and-shutdown) keeps every admitted owner through recheck and disposal. | `ConnectionFailoverTest.eachAdmittedParticipantDrainsTheRestOfTheRetainedBatch` |
| A nested operation throws its own stop exception | The [outer control](04-stop-and-deadline-control.md#transitions-and-executing-threads) combines the winning stop with the current submission evidence. | `MailSendControlTest.onlyStopsIssuedByThisSendCanPassThroughTranslationUnchanged` |

The application still decides whether a job can be claimed. For instance, [RelayDesk](../../tools/integration-patterns/relaydesk/src/main/java/RelayDeskApplication.java) locks the route row and checks its revision and pause in the same transaction that claims a reply. It releases that lock before composing or submitting the email. Closing a listener cannot undo a claim already committed.

An application may use [capacity listeners](15-capacity-listeners.md) without sending anything. When it submits through a grant, the normal observer and cleanup path applies from that call onward. A broker acknowledgement remains an application decision.

One individual asynchronous submission has two detached views. `getCompletion()` carries the receipt or exception, and `getOutcome()` makes the terminal facts available to the job owner, including a receipt after a cleanup error. Application code can still lose a database write or receive an executor rejection when persisting those facts. The storage continuation has its own lifecycle. A send never repeats because an observer or storage task failed.

Only a refusal at lifecycle entry or the initial executor handoff sets `getAdmissionRejectionReason()`. A closed Mailer can refuse work before an operation exists. At handoff the operation must win the transition out of `ADMITTING` before recording a refusal. A caller-runs executor may throw after executing the task, a handler may relay another send's exception, and a returning retry may fail to acquire a worker. None of those events can turn an admitted email into one that never started.

```mermaid
sequenceDiagram
    participant App as Application
    participant Listener as Listener task
    participant Gate as MailSendAdmission
    participant Send as Send operation
    App->>Listener: Register paused and connect the outbox
    App->>Listener: Resume for the first check
    opt Later arrival
        App->>Listener: Wake after committing an invoice
    end
    Listener->>Gate: Wait in FIFO on callback thread
    Gate-->>Listener: Hold one admission place
    Listener->>App: Fetch and prepare one job
    App->>Send: Submit through grant
    Send->>Gate: Transfer held place
    Gate-->>Send: Admit or record refusal
    Listener-->>Gate: Return any unused grant
    Note over Send: An admitted retry keeps this operation
    Send-->>App: Outcome with admission reason or execution facts
```

The built-in gate publishes closure before the lifecycle owner checks whether cleanup can begin. Neither decision takes the other monitor. The dispatcher uses the same gate for rotation, registration entry and grant ownership, releasing it between registrations and before inspecting the pool. Registration close detaches unstarted invocations under that lock, then wakes grant waiters outside it. A discarded invocation left in an application executor can no longer enter its handler. [Inspection scheduling](15-capacity-listeners.md#sharing-turns-across-registrations) separately ensures that a wake during the last empty read gets another pass.

A pool opening is advisory. Even a pool-conditioned grant holds only admission. A timed send must also [check provider support on the current cluster](06-pool-claims-and-leases.md#lock-and-signal-ownership). This happens on the send path. No capacity query runs a provider check. Slow discovery must leave the shared registry available for other routes.

[SubmissionEvidence](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SubmissionEvidence.java) belongs to one attempt. Timing can start during adapter lookup. Only actual provider entry hands receipt ownership to the new invocation. Until then a returning retry retains the previous refusal, even if discovery throws an exception carrying another email's receipt. The attempt clears its references when it freezes the outcome. A handle without observers needs no timings or histories. `isSuccessfulAndFullyAccepted()` combines the two facts for a job update. A false result can still include confirmed acceptance.

A [custom gateway](../adr/0044-durable-mail-queue-handoff.md#keep-delivery-instructions-with-a-custom-handoff) can resolve delivery instructions inside the callback using that invocation's prepared message. No new executor or transport is involved. If the callback propagates a nested send's exception, keep the exception intact and exclude the nested receipt from this operation's outcome. A cancellation wrapper uses only this operation’s evidence.

If the storage executor rejects that update, an inline future continuation can run on a sending thread. Polar Meridian logs the attempt ID there and leaves the claim protected for reconciliation. A storage worker that accepted the task can attempt a guarded hold after a failed write.

The [Polar Meridian application](../../tools/integration-patterns/polar-meridian/README.md) has two other dependencies outside SJM. A handler can still be writing a job after its HTTP connection closes. Shutdown waits for handlers before closing the resources they use. A second instance can also start while the first records acceptance. Schema changes take the jobs lock before the attempts lock, in the same order as the job update and its foreign-key check.

The two dispatchers serialize the allowance decision for one quota group and workload, then lock only their own claim for update. They read other jobs’ priority without locking those rows. The transaction records the charge or the deferral. When a worker takes a waiting job again, its priority can last for up to thirty seconds of preparation with no database lock held. Other jobs can then pass it while its claim stays protected against replay. This policy belongs to the application under [ADR 0044](../adr/0044-durable-mail-queue-handoff.md).

The [shared HTTP adapter](../../tools/integration-patterns/application-support/src/main/java/org/simplejavamail/examples/support/ExampleHttp.java) and the HTTPS receiver give current responses one second to finish. The JDK listener can consume an interrupt during that wait. A short-lived thread runs the timed stop while the closing caller waits for it, then drains the handler executor without cancelling writes. An interrupt before, during or after the listener stop remains visible to the caller. Independent cleanup steps save the signal between resources and restore it at the end.

The [AWS correspondence worker](../../tools/integration-patterns/aws-correspondence/README.md#stop-the-worker) stops polling before waiting for its consumers. A timeout or interruption can leave a consumer using the Mailer or an AWS client. Keep those dependencies open until a later call confirms the workers have finished. `ResourceCleanup.closeAll` continues after failures, so only use it for the independent cleanup steps after the wait succeeds.

A handler saving a package in the [custom handoff receiver](../../tools/integration-patterns/custom-handoff/README.md#stop-the-receiver) needs the receiver’s monitor. Close callers coordinate on a different lock and wait for the same drain. This assumes the handler eventually returns.

A [retiring registration](15-capacity-listeners.md#retiring-one-registration) can finish before the send it admitted. Conversely, [a cancelled turn](03-executor-admission.md#race-reporting-and-removal-finish-in-either-order) can leave the queue before it returns capacity. The application can await handler retirement, then Mailer shutdown, then its own storage writes. No one of those completions stands for all three.

## One ordinary send, from work to observation

For an ordinary pooled send, the resource boundary comes before the observation boundary. The per-lease abort registration is fenced before healthy reuse. On failure, cancellation can start invalidation/disposal before that fence; the finishing path then fences the registration and waits for invalidated disposal before reporting the outcome. This wait also applies when release or invalidation throws: the first cleanup failure remains primary and later failures are suppressed. See [exceptional cleanup paths](06-pool-claims-and-leases.md).

The following steps run on the send worker or synchronous caller. Abort and pool disposal can run concurrently; the resource steps below identify what this finishing thread waits for on the normal path.

```mermaid
flowchart TD
    Work["Capture SMTP result or failure<br/>and leave the SMTP monitor"]
    Work --> Lease["Fence lease stop action<br/>Return healthy lease or await invalidated disposal"]
    Lease --> Scope["RoutedConnectionScope finishes<br/>proxy, allowance and participant cleanup"]
    Scope --> Control["MailSendControl.close<br/>Retire alarm and fence remaining actions"]
    Control --> Attempt["MailSendAttempt<br/>Claim notification once and capture completedAt"]
    Attempt --> Observer["Invoke inline observer<br/>and wait for it to return"]
    Observer --> Future["Publish completion<br/>Non-async continuations may run here"]
    Future --> Owner["After completing call returns<br/>MailSendOperations.finished decrements active"]
```

The terminal observer is not invoked while holding the operation's control monitor, registration monitor, or SMTP monitor acquired by this send path. This is a scoped statement, not a claim that arbitrary application code never runs under any lock: MIME/data-source code can run inside provider work, and application callers may themselves hold locks across a synchronous send.

[MailSendOperations.beginEmail](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java) admits the operation. [MailerImpl.executeEmailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) coordinates [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java), [ReadyMailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java), [RoutedConnectionScope](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedConnectionScope.java), [AcquiredMailTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java), and [MailSendOperation.finish](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java). `SendMailClosure` and `TransportRunner` perform conversion/submission, not transport cleanup. See [lease ownership](06-pool-claims-and-leases.md) for the actual CAS and fencing details.

For an ordinary **unpooled** send, `AcquiredMailTransport.close()` closes the direct transport and then closes its abort registration before returning. Do not generalize the pooled lease's fence-before-return rule into “every transport's abort registration closes before transport cleanup”: the direct path keeps abort available during cleanup. A stop during QUIT cleanup must not erase acceptance already observed.

Failed setup has another cross-class boundary: acquisition finishes cleanup before `MailConnectionRoute` considers continuation. If cancellation arrives during that cleanup, the stopped result must retain the caught setup failure and any suppressed cleanup errors. It contacts no alternative and publishes no invented receipt. Authenticated SOCKS remains foreground-only, so pool maintenance defers without starting proxy negotiation or recording a false server outage.

## Observer handoff changes one completion boundary

The optional observer executor belongs to the application. Simple Java Mail hands over an immutable outcome before publishing its result; it does not wait for a separately scheduled observer body to finish or drain that executor during Mailer shutdown.

```mermaid
sequenceDiagram
    participant W as Terminal-path thread
    participant N as Observer notifier
    participant E as Application executor
    participant O as Application observer worker
    participant F as Completion future
    W->>N: notifyCompletion(outcome)
    N->>E: execute(notification)
    E-->>N: Accepted handoff
    N-->>W: Return
    par Result path
        W->>F: Publish receipt or failure
    and Application-owned path
        E->>O: Run notification when scheduled
        O->>O: onMailSendCompleted(outcome)
    end
```

There is no guaranteed order between the observer body's start/finish and future completion in this second diagram. The executor may start the observer before `execute` returns. A direct executor can run it entirely inline; a blocking executor can delay handoff. The overload is an executor handoff, not a guarantee of a new thread.

[MailSendObserverNotifier](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendObserverNotifier.java) logs and ignores observer `RuntimeException`s. It also logs an executor's rejected handoff without falling back to running the observer inline; that notification is not delivered by the library. These rules do not promise isolation from every `Error`, a permanently blocked callback, or an executor that violates its own contract.

[MailSendAttempt](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAttempt.java) claims per-email notification once with an `AtomicBoolean`. Its `completedAt` precedes the observer call/handoff, and its `completed` field is not the operation's future state. The `MailSendOutcome` is a snapshot, not a control channel: changing observation scheduling does not let an observer change the selected SMTP receipt or caller-facing failure.

## Thread ownership

These are roles, not a promise of a particular thread name. A custom executor may choose different scheduling, including direct execution.

| Work | Normal execution role | Relevant boundary |
| --- | --- | --- |
| Ordinary email preparation/validation | Executor execution for async sends; caller for synchronous sends | Selection precedes templates/validation, which precede resource acquisition. A direct executor can use the submitting thread. Deadline-support validation may construct and close an unconnected `Transport`. |
| Bounded executor admission | Submitting caller or retry dispatcher | May wait for capacity. The operation marker covers the call to the executor, including hooks that run inline. Admission timeout is distinct from the total send budget. |
| Accepted async send | Configured send executor | Worker owns work, resource cleanup, and normal completion. |
| Cancelled or timed-out operation with a pending turn | Per-Mailer completion executor after the operation detaches its current turn | No send worker needs to become free. The stale task cannot run email work. |
| Cancellation signal | Thread calling `requestCancellation()` | Registered stop actions run synchronously outside the control monitor. The method requests stopping; it does not await the send result. |
| Deadline signal | Per-Mailer deadline scheduler | Signals stop actions; queued terminal notification is handed to the separate completion executor. |
| Inline terminal observation | The terminal-path thread above | Slow callbacks delay their result and can delay subsequent callbacks on the single queued-completion worker. |
| Offloaded observation | Application executor | Mailer waits for handoff, not separately scheduled application processing. |
| Non-async future continuations | A thread completing the future, or the attaching caller if already complete | Offloading observers does not also offload these continuations. |
| Shutdown launch | First caller of `closeAsync()` for this attempt | Seals admission, publishes the attempt and releases the monitor before copying Session settings and starting cleanup. |
| Graceful resource shutdown | Dedicated shutdown thread | Waits for active work and owned executor termination, closes pools and owned failover Mailers, then waits for live settings copies before releasing the Session. |

The deadline scheduler therefore does not have to run a slow terminal observer to signal a different operation's timeout. This is not an absolute real-time guarantee: stop actions themselves execute synchronously and may take time. Nor does it make all queued cancellations complete concurrently: their terminal paths share one completion worker per Mailer.

`withinOperation` is a same-thread dynamic context marker, not a JDK scheduling primitive. It lets `Mailer.close()` reject a self-wait from an operation/inline callback. It does not transfer execution or acquire a monitor. See [Mailer lifecycle](02-mailer-lifecycle.md) for nested context restoration and the guard's limits.

## The three send shapes have different scopes

| Shape | Tracked work and timeout budget | Transport ownership | Observation and final completion |
| --- | --- | --- | --- |
| Ordinary send | One operation covers selection, preparation, execution and cleanup, including any admission wait and retries. | Failed acquisitions settle before the next candidate. A submission retry can reacquire a transport on the selected destination. | Per-email observation after cleanup, then its result. |
| Simple batch | One operation/control for the whole batch. Iterator access and preparation occur during execution. | An intentionally shared connection; configured failover can return to an earlier destination between emails. | Per-email observation while transport stays open; aggregate result after batch cleanup. First failure stops untouched emails. |
| `withOpenConnection` | One tracked outer scope; opening and each send have separate operations/budgets. Application gaps are not per-send work. | One selected transport stays pinned across the callback's sends: a pooled lease on the configured failover path, otherwise the dedicated direct path. An abort can make it unusable. | Per-email observation after that send's abort registration closes, while shared transport remains in scope. Outer scope retires after callback and transport cleanup. |

There is no per-email callback for an untouched batch element. A queued batch cancelled before execution does not open the iterable. `withOpenConnection` is not an async batch handle: its callback controls which emails are submitted on that shared connection.

Sources: [SendMailsInSimpleBatchClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsInSimpleBatchClosure.java), [SendMailsWithOpenConnectionClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsWithOpenConnectionClosure.java), and [MailerImpl.withOpenConnection](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java).

### Wall-clock observation versus the timeout budget

Outcome timestamps use `Instant`; deadline accounting uses a monotonic elapsed-time budget. Inline observer work, or time spent handing an outcome to an observer executor, pauses that budget. It does **not** remove that elapsed time from wall-clock timestamps. In a simple batch this prevents one email's observer from consuming the next email's remaining send budget. For ordinary sends, control has already been closed by the time the terminal observer runs.

The batch's transport is still shared during its per-email observer pause. Deadline pausing does not disable explicit cancellation: a caller can still request cancellation and abort the active shared transport. Application gaps inside an open-connection callback are outside individual send budgets rather than being timed and later subtracted. Its outer scope still keeps shutdown from declaring that callback finished.

## Cross-machine lock and handoff rules

One short decision assigns each send turn or retry ticket. Registration fences prevent callbacks from outliving the resource generation they target. The following table describes when each handoff occurs.

| Boundary | Protection and ordering | Why it matters |
| --- | --- | --- |
| Lifetime → control construction | Count the operation under the lifecycle monitor. Create its control and schedule the deadline after releasing that monitor. | Shutdown waits for a counted operation even during setup. Failed setup returns that count. |
| Retry → executor | Only the matching ticket can request a new turn. Hand it off with the retained route in the execution context. | A retry through A, B and C protects all three against self-wait, including when a borrowed executor runs inline or rejects the task. |
| Stop decision → registration action | Snapshot under control monitor; release it before `Registration.fire`. Action runs outside registration monitor too. | Pool/socket work does not execute under the central control monitor. |
| Registration completion → resource reuse | Owning `Registration.close` waits for another thread's action, releasing its registration monitor during `wait`. Control-list removal occurs after releasing that monitor. | A late callback cannot follow an old lease into its next borrower. Self-close is a specifically weaker path; see page 05. |
| SMTP command/response → physical abort | Provider command/response state is protected by the SMTP transport monitor; raw-socket abort deliberately does not acquire it. | Closing blocked I/O can release the worker that currently holds the SMTP monitor. |
| SMTP result → observer | Capture provider facts, leave provider work, finish resource disposition, then construct/dispatch ordinary-send outcome. | Prevent stale facts and reentrant pool-size-one sends from sharing the old lease. |
| Terminal notification → owner decrement | Control cleanup and notification happen before `finished()` acquires the owner monitor. | Inline observer and synchronous completion continuations remain part of tracked work. |
| Owner drain → internal drain future | Claim cleanup once under the owner monitor. Release it before shutting down internal workers and completing `drained`. | A continuation can inspect the Mailer without holding the decision lock. |
| Shutdown → Session retirement | [Register a live reader](02-mailer-lifecycle.md#copying-session-settings-during-shutdown) before copying properties. Freeze settings outside the admission and preparation monitors. | A property callback can join shutdown and return. A new Session owner cannot change the old Mailer's rehearsal settings. |
| Executor → connection check | [Claim the pending check](03-executor-admission.md#who-can-start-a-connection-check) once, then check admission at execution. | Even a task retained by the executor loses access to the Mailer when scheduling failure wins. |
| Settings access → diagnostic check | [Refuse nested checks](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running) on the same thread during route capture and live preparation copies, including previews and shutdown. | An inner failure preserves the outer restriction. Once the outer reader returns, a validator can start its own check. |
| Probe → next relay | [Remember interruption](10-connection-failover.md#inspecting-routes) across settings reads, [proxy requests](14-authenticated-socks-bridge.md#setup-and-closure) and nested provider cleanup. Recheck the next path and keep every captured finding. | A skipped relay prevents overall success. An unrelated member closing leaves the next check eligible. |

The following arrows **do** mean acquiring the destination while still holding the source lock. They show selected nested paths observed in the SJM/control and upstream-pool code, not every lock in the process. Upstream names and versions are detailed on [page 06](06-pool-claims-and-leases.md).

```mermaid
flowchart TD
    Check["Destination check lock"] --> Owner["Operations monitor"]
    Owner --> Waits["Shared worker close waits"]
    Claim["Generic claimLock"] --> ClaimControl["Upstream ClaimControl monitor"]
    Claim --> Dispose["Generic deallocateLock"]
    Selection["Cluster selectionLock"] --> Registry["Pool registryLock"]
    Initialization["Pool initializationLock"] --> Pool["Pool object monitor"]
```

There is deliberately no control → SJM registration edge: the control releases its monitor before firing or fencing registrations. Registration removal takes the two monitors sequentially, not nested. Likewise, raw-socket abort does not acquire the SMTP monitor. Those missing dependencies are important design choices; this partial graph is not evidence that arbitrary application callbacks or upstream internals cannot form other cycles.

Authenticated proxy resources belong to their physical connection. Ordinary, routed, retained and probe work uses the direct socket described in [ADR 0043](../adr/0043-direct-authenticated-socks-sockets.md); there is no separate proxy counter, listener monitor or synchronous proxy-start closure. Socket creation follows execution/allowance admission and retains the original transport's release/disposal boundary. Rejected or retired queued work cannot start proxy negotiation. Authenticated destinations retain foreground-only setup, preserving passive construction.

The [SOCKS socket facade](../../modules/authenticated-socks-module/src/main/java/org/simplejavamail/internal/authenticatedsockssupport/socks5client/SocksSocket.java) holds one physical socket and per-connection credentials. Its state monitor protects admission, logical destination publication and closure flags. No network operation or physical close runs under that monitor. The existing connect budget spans TCP/authentication/CONNECT, and failed setup preserves the first failure with suppressed cleanup causes. Supported abort reaches the already-captured physical handle without a local EOF observer or forwarding handoff. See the [socket ownership guide](14-authenticated-socks-bridge.md).

Socket publication remains fenced against prior cancellation, and pooled abort registration remains fenced against a later borrower. A dedicated probe receives fresh socket state. This ownership map does not claim to cover arbitrary application callback or upstream lock graphs; [ADR 0017](../adr/0017-deadlines-and-physical-cancellation.md) retains their support boundaries.

## Requests are not transport facts

```mermaid
flowchart TD
    Stop["Cancellation or deadline request"] --> Reason["Record first stop reason"]
    Reason --> Action["Signal current claim or abort hook"]
    Action --> Settle["Actual execution settles and resource cleanup runs"]
    Settle --> Facts{"Interpret already captured provider facts"}
    Facts -->|"Final acceptance"| Accepted["Preserve acceptance"]
    Facts -->|"Stopped before commit became possible"| Unsent["Known unsent where evidence supports it"]
    Facts -->|"Commit possible, no final reply"| Ambiguous["Unknown acceptance and duplicate risk"]
    Accepted --> Outcome["Receipt or failure, then terminal observation and result"]
    Unsent --> Outcome
    Ambiguous --> Outcome
```

This is a conceptual decision sketch, not the complete SMTP status classifier. Rejections and partial-recipient failures have their own receipt facts. A stop that arrives after acceptance does not prove that the email was unsent; closing a socket is not an SMTP rollback. Conversely, an earlier unrelated failure must not be relabelled merely because cleanup later crosses a deadline. See the [failure snapshot](04-stop-and-deadline-control.md) and [Angus commit boundary](07-angus-transport-abort.md).

The public [MailSend](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSend.java) separates `requestCancellation()` from `getCompletion()`. Completion views are detached: cancelling or manually completing one of those `CompletableFuture` views does not cancel the send or overwrite the library's authoritative result. Request stopping on the send handle; inspect its completion for what actually happened.

## Progress depends on more than lock order

- A running non-cooperative data source may not return immediately after cancellation. Socket abort prevents further useful SMTP progress but cannot forcibly make arbitrary application code return. Completion waits for real execution/cleanup, not an invented early result.
- An inline observer can block its own send's result indefinitely. A completion continuation can do the same to owner retirement, even with observer offloading enabled.
- An inline observer after an ordinary single send can perform a **synchronous** reentrant send using the returned pool-size-one lease. An observer inside a failover-enabled simple batch runs while its scope still retains the lease; a nested send needing that same exhausted pool cannot proceed. A pinned callback has the same capacity constraint. Separately, an observer that queues more work to a saturated executor and waits for it can create an application-level dependency cycle.
- `Mailer.close()` checks the current operation, privately owned Mailers and workers, and competing close calls on the same built-in executor. The [shared-worker model](../../tools/mail-execution/SharedClose.tla) exercises repeated calls, simultaneous waits and interruption. The [worker wait graph](../../tools/mail-execution/WorkerWaitGraph.tla) tracks nested synchronous callers, live participants and parked turns that depend on the same executor. Joining `closeAsync()` inside a callback bypasses the guard. Use an independent thread for waits involving opaque executors, retries across separate executors or application locks.
- Provider-neutral receipts and cooperative stop checks do not imply provider-neutral physical abort. For actual sending, total deadlines require a supported lifecycle adapter; an unsupported caller-owned Session or `CustomMailer` is rejected for a configured total timeout before sending. Logging-only mode is exempt. See page 07 for supported Angus wiring and limitations.

For [closure from an inline observer](02-mailer-lifecycle.md#closing-another-mailer-from-an-observer), follow the wait through the earlier operation as well as the current one. The [shared model](../../tools/mail-execution/ExecutionDependencies.tla) checks the observer's return even when unrelated activity can continue indefinitely. Its [wait inventory](../../tools/mail-execution/wait-contracts.json) records the release paths and assumptions for that example.

### Returning a place can depend on the same account

An ordinary send and a batch can share both the last connection and a sending limit. The regular sender gives up its
preparation turn before waiting for a place. The batch can then send and release its connection. Two batches can also
hold each other's preferred connection. Each can finish on the current route if the preferred pool has no room.
A timeout alone would hide either cycle until a customer had waited for the whole limit.

The [wait inventory](../../tools/mail-execution/wait-contracts.json) follows `pool-room` through `retained-lease` to
`rate-turn`. A rate waiter can also depend on a delayed sender returning to the queue. This `rate-reentry`
dependency exists only while the older sender has room and time left. Losing the opening wakes followers before
the sender sleeps again. The [joined retry check](../../tools/mail-execution/RetryPoolJoin.tla) exercises this wait
while the selected Mailer drains and unrelated work keeps running. A holder admitted by that Mailer must return its
lease before shutdown completes. Newsletters on a different Mailer can still use their shared account after closure.
The model keeps those participants alive until each finishes, even if the invoice has already succeeded or stopped.
[Allowance handoff](09-sending-limits.md#when-the-last-connection-is-taken) and
[batch recovery](10-connection-failover.md#retained-scopes-and-shutdown) explain where those dependencies end.

### The pool can become a dependency after close starts

An admitted send can change destinations after shutdown begins. Pool retirement can call the provider after
the last send leaves. The [pool worker rules](06-pool-claims-and-leases.md#who-runs-physical-pool-work) cover both
cases. A send turn can need an allocator or disposal callback to return. Both kinds of shutdown also need the
retiring registration to finish. Inside that callback, a blocking close could add a dependency in the opposite
direction. Both facades refuse an unfinished wait before changing lifecycle state.

The [wait inventory](../../tools/mail-execution/wait-contracts.json) treats provider return as an external
assumption. The [pool models](../../tools/mail-execution/README.md#who-can-finish-a-pool-callback) test the
specific cycles and the existence of a cleanup owner. Application locks or waiting on futures inside provider
code can still prevent progress.

Two other handoffs can finish in either order. The pool can finish disposal before a borrower reads the
acquired connection, and the provider can accept an email before its deadline aborts that connection.
The [lease pickup check](../../tools/mail-execution/LeasePickup.tla) keeps the send result, outstanding
tracking and the next borrow separate. See [the pinned example](06-pool-claims-and-leases.md#a-late-deadline-on-a-pinned-email).

Suppose a relay temporarily refuses an email. On the next attempt the adapter throws a checked exception
while SJM is asking which features it supports. The caller still needs the original refusal. A support check
cannot replace the last answer from the relay. The same applies if preparing cancellation for the new
connection fails. Dispose of the transport and release the unused allowance before settling the send.
See [adapter discovery](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CheckedProviderExitTest.java)
and [cancellation setup](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CheckedLifecycleAdapterTest.java).

Once the provider starts a new submission, the previous refusal has lost its authority. Both public result views settle
with the same submission failure, subject to normal stop precedence. A missing receipt gives no permission
to replay. Retire the unsafe connection even if the application catches the error in a pinned callback.
Check the [provider boundary tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverProviderContractTest.java)
and [second invocation after a refusal](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/RetryProviderBoundaryContractTest.java).

## Regression evidence

Follow [the caller who can observe the next decision](../../tools/mail-execution/README.md#which-caller-owns-the-next-decision) when extending the replay suite. For example, a dead worker leaves a retry in its queue. A competing sender can tell whether the Mailer returned a place too early, even when both operations eventually finish.

The [joined schedules](../../tools/mail-execution/README.md#when-owners-share-a-decision) keep several owners in the same execution. For example, they return a place between two listener visits, hold up a retry report or keep a retained batch active while an intermediate Mailer closes. Each scenario delays one external response until the caller can see who still owns the work.

The [handoff replay guide](../../tools/mail-execution/README.md#replaying-a-handoff-across-domains) pairs each Java schedule with the accepted model. Start with the caller who can see the difference. A reservation tests whether the last place returned, a new offer tests whether work is still wanted, and the receiving relay identifies the destination. Each scenario checks the whole sequence of observations. The tests below also cover effects outside the models.

| Contract | Test source and exact method(s) | What the test exercises |
| --- | --- | --- |
| Queued retirement frees capacity before terminal application work | [MailSendOperationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java): `queuedCancellationReclaimsCapacityBeforeInvokingItsObserver` | Holds the send worker busy; the cancelled operation's observer itself checks that the queue is already empty. |
| Deadline signalling stays separate from slow terminal observation | Same class: `slowTerminalObserverCannotBlockOtherDeadlineSignals` | A slow queued-terminal observer does not prevent another control from recording timeout. It does not prove arbitrary stop actions are nonblocking. |
| Inline observation remains tracked; handoff does not await application processing | Same class: `inlineObserverTimeIsNotPartOfTheSendDeadlineAndShutdownWaitsForIt`; [MailSendObserverDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendObserverDispatchTest.java): `outcomeIsHandedOffBeforeCompletionWithoutWaitingForItsApplicationExecutor` | Exercises the two different observation boundaries rather than assuming all executors run asynchronously. |
| Rejection and direct executors keep their explicit semantics | Same dispatch class: `rejectedHandoffDoesNotReplaceSuccessfulOrFailedSends`, `directExecutorRunsInlineAndCallbackRuntimeExceptionsRemainIsolated` | Rejected handoff is not a failed send; direct execution remains inline. |
| Batch timeout excludes inline observer time | [MailSendExecutionControlTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendExecutionControlTest.java): `inlineObserversBetweenBatchEmailsDoNotConsumeTheBatchBudget` | Blocking/time-consuming observation between reached emails does not exhaust the shared send budget. |
| Shared scopes differ from ordinary leases | Same class: `openConnectionGetsFreshPerEmailBudgetsAndDoesNotTimeApplicationGaps`, `simpleBatchSharesOneBudgetAndDoesNotReachUntouchedEmails`, `cancelledQueuedSimpleBatchNeverOpensTheIterable` | Fresh per-email budgets, whole-batch budget, and lazy untouched input. |
| Cancelled pool claims do not abort the current borrower | Same class: `poolAcquisitionCanBeCancelledWithoutAbortingItsCurrentBorrower` | Holds the borrower's final SMTP reply; confirms the waiter is blocked in upstream claim code; cancels it; then completes and reuses the original connection. |
| Lease cleanup precedes ordinary terminal observation | Same class: `aPoolSizeOneObserverCanSendAgainAfterTheCancelledLeaseIsDisposed` | A synchronous send from the observer succeeds after disposal at pool size one. |
| Late stop does not erase acceptance; non-cooperative work remains real work | Same class: `acceptedUnpooledSendSurvivesDeadlineDuringQuitCleanup`, `nonCooperativeDataSourceDelaysCompletionButCannotSendAfterCancellation` | Acceptance survives abort during cleanup; blocked source delays completion until released. |
| Cancellation during failed setup cleanup retains evidence | [FailoverProviderContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverProviderContractTest.java): `cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover` | Uses the public handle while a fault provider's close is held on a latch. Setup and suppressed cleanup failures survive; no alternative is contacted, including with the pool artifacts absent. |
| Authenticated connection setup remains foreground-only | [FailoverProxyContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverProxyContractTest.java); [DestinationConnectionObserverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DestinationConnectionObserverTest.java) | Public sync/async wire controls preserve primary routing and lease reuse; the immutable gate prevents pre-send proxy setup. |

## When changing this contract

Recheck all three send shapes, both observer modes, queued versus running stop, admission rejection, and shutdown. In particular, moving result publication before an inline observer or moving lease return after it is a contract change, not an internal cleanup. Update the relevant public Javadocs and the [API expansion workflow](../API_EXPANSION_WORKFLOW.md) checks when public behavior changes.
