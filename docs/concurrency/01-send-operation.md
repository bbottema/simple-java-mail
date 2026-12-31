# One send operation

`MailSendOperation` coordinates one logical operation. It decides which turn may run, when to stop and who publishes the result. A send can use several workers over its lifetime and still finish only once.

[Catalogue](README.md) · [Mailer lifecycle](02-mailer-lifecycle.md) · [Executor admission](03-executor-admission.md) · [Cross-machine contracts](08-cross-machine-contracts.md)

## Where to read the code

| Source | Entry points and responsibility |
| --- | --- |
| [MailSendOperation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java) | `schedule`, `runTurn`, `executeSync`, `retireQueuedOperation`, `finish` own this machine. |
| [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) | `executeEmailSend` and the simple-batch execution methods decide what work belongs to the operation. |
| [MailSendOperations](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java) | `beginEmail` handles entry to the Mailer lifetime for individual sends, including a refusal before an operation exists. |
| [MailSendAttempt](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAttempt.java) | `complete` constructs the per-email outcome and gates notification. |
| [MailSendObserverNotifier](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendObserverNotifier.java) | `notifyCompletion` chooses inline invocation or application-executor handoff. |
| [MailSend](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSend.java) | `getCompletion` exposes detached result views; `requestCancellation` signals work rather than cancelling a view. |
| [MailSubmission](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSubmission.java) | An individual send also exposes its terminal outcome through a detached future. The receipt and failure belong to the same execution. |

The public `Mailer.sync()` and `Mailer.async()` views delegate to the same `MailerImpl`. For an individual email, the caller obtains an observation ID, captures the initial Message-ID when needed and creates any per-send handlers before the operation starts. A reserved place can still expire here. The send deadline starts before executor admission.

Two views help when tracing a send through the code.

- **Execution hierarchy.** Inside the operation, `MailerImpl.executeEmailSend` asks [the route](10-connection-failover.md#ownership-and-entry-points) to select a destination and return a prepared scope. For each candidate, `ReadyMailSend.prepare` retains participating Mailers, applies the selected templates and cumulative message locks, validates and reserves allowance before acquiring transport resources. Once the route returns, the operation can submit or [retry on that destination](11-mail-send-retries.md#one-async-retry-turn).
- **Resource ownership graph.** Two operations can compete for the same [executor place](03-executor-admission.md#requests-and-reserved-places), [sending allowance](09-sending-limits.md) or [pool lease](06-pool-claims-and-leases.md). Each shared owner decides among its callers. A synchronous send skips executor admission. An async send enters admission before selection, even if a direct executor runs it on the caller's thread.

A simple batch uses one operation, opens its iterable during execution and reports each reached email separately. Opening a connection and sending individual emails through its callback use separate operations inside a longer-lived [scope](02-mailer-lifecycle.md#what-counts-as-active).

## Entry through a reservation

A composed Email can be shared by several sends. `InternalEmail.messageIdentity()` captures the ID and its inspection under the same short lock that publishes a generated ID. Copying projects headers with that captured ID. Governance resolves it once and restores only the matching inspection. No lock covers template resolution, copying content or updating a different Email. An application needing an individual result should read that attempt's outcome. The original draft can receive a later ID.

Serialization takes the same snapshot. `Email.writeMessageState` takes just the two references under
the identity lock. It releases the lock before writing the object graph, which can read borrowed
attachments or invoke application code. If you add a persistent field to `Email`, include it in
`writeMessageState` and check [field coverage](../../modules/simple-java-mail/src/test/java/org/simplejavamail/email/internal/EmailSerializationFieldCoverageTest.java).
The lock protects one Email, so a stream containing several Emails has no common snapshot time.

A [held place](03-executor-admission.md) has no email, send control, observer attempt or SMTP identity. `AdmissionGrant.sendMail` rejoins `MailerImpl.sendMailAsynchronously` with that place. `begin` keeps the lifecycle alive while `schedule` attempts the transfer. Rejection before execution follows the same once-only observer and completion path. Once transferred, the place is charged to that turn. If the operation retires it for the completion worker, [executor exit and report pickup](03-executor-admission.md#race-reporting-and-removal-finish-in-either-order) can arrive in either order. The second acknowledgement frees the place. A follow-up retry requests a fresh place for the same operation.

## States and transitions

The seven states belong to one logical operation. The operation and its stop control share a decision monitor. A `Turn` identifies one handoff, and a `Ticket` identifies one retry wait. Returning to the same state does not reinstate an old task. [ADR 0047](../adr/0047-predictable-mail-execution.md) describes the ownership rules.

Suppose cancellation arrives while a thread factory is still creating the first worker. The operation stays in `ADMITTING`. Cancellation records the request, but cannot yet tell who will finish the send. If the executor returns with the turn still current, the caller publishes `PENDING_TURN` and rechecks the stop. A worker can already have taken the wrapper at that point. Only a logical claim under the control monitor lets it enter `RUNNING`.

A retry already owns a logical operation. It enters `PENDING_TURN` **before** calling the executor. The turn records whether it is resuming so a failure can preserve the earlier refusal. Once a path claims the result, `COMPLETING` covers reporting and completion. The [physical executor place](03-executor-admission.md#who-returns-one-physical-place) can still have a different owner.

```mermaid
stateDiagram-v2
    [*] --> CREATED: construction
    CREATED --> ADMITTING: schedule publishes work
    CREATED --> RUNNING: executeSync
    ADMITTING --> PENDING_TURN: execute returns with the turn still current
    ADMITTING --> RUNNING: worker claims the turn before pending publication
    ADMITTING --> COMPLETING: caller rejects or a stranded turn is retired
    PENDING_TURN --> RUNNING: worker claims the matching turn
    PENDING_TURN --> COMPLETING: stop or handoff failure wins
    RUNNING --> WAITING_FOR_RETRY: safely refused, resources released, ticket reserved
    WAITING_FOR_RETRY --> PENDING_TURN: place returned, delay elapsed, matching ticket claimed
    WAITING_FOR_RETRY --> COMPLETING: stop or timer failure
    RUNNING --> COMPLETING: work returns or throws
    COMPLETING --> FINISHED: notification, future completion and owner accounting return
    FINISHED --> [*]
    note right of COMPLETING
        Reporting may be queued.
        Cleanup and callbacks can still be running.
    end note
```

| Event / method | Guard and transition | Acting thread |
| --- | --- | --- |
| `schedule(action, place, attempt)` | Writes `work`, sets `ADMITTING`, checks stop and calls the executor through ordinary admission or a reserved transfer. Only a winning refusal can set the initial admission reason on the attempt. | Submitting caller, possibly waiting for admission |
| Executor enters `runTurn()` | Only the current `Turn` can move from `ADMITTING` or `PENDING_TURN` to `RUNNING` and execute work. | Executor thread; a caller-owned direct executor may use the submitting thread. |
| Executor returns with the turn still current | Move the current turn from `ADMITTING` to `PENDING_TURN` and recheck cancellation. | Submitting caller. |
| Admission throws | Check turn identity and freeze the failure under the control monitor. Only the current `ADMITTING` turn can take responsibility for reporting. | Submitting caller. |
| An accepted task loses its worker | `workerUnavailable` can claim a matching turn even before `execute` returns. A late return or throw must leave the result intact. | The thread retiring the task claims the result. The completion worker reports it. |
| `executeSync(action)` | Directly sets `RUNNING`; these internal entry points are not a reusable concurrent API. | Calling thread. |
| Preparation fails | Running work takes the ordinary exceptional completion path; no message submission has begun. | Executing thread. |
| Cancellation/deadline signal | `retireQueuedOperation` claims a pending turn or a waiting retry; running work unwinds on its owning execution. | Cancellation caller, deadline watcher, or caller observing expiry. |
| A turn parks a retry | Return its ticket. The built-in executor gives back the admission place before activating the remaining delay. | Send worker |
| Running work finishes or throws | `finishRunningTurn` moves the operation to `COMPLETING` so that execution owns terminal reporting. | Executing thread. |
| Retire unstarted work | Claim `COMPLETING`, drop the action, withdraw the retry timer and attempt queue removal. Freeze any resumption failure here. | Stop caller, retry dispatcher or thread that removed a [stranded turn](03-executor-admission.md#when-a-worker-cannot-start) |
| Report unstarted work | Acknowledge reporting on the retired turn, then release the retry permit before notifying the caller. | Private completion worker |

The report belongs to the operation even if the first reporting thread fails to start.
[Follow the pending result](03-executor-admission.md#when-the-first-completion-worker-cannot-start)
through a second launch attempt, another cancellation and shutdown.

A stop during `CREATED` or `ADMITTING` is retained by the [control](04-stop-and-deadline-control.md). It does not race the scheduler into two completions. A worker checks the control before entering the supplied action; the submitting caller checks it again after publishing `PENDING_TURN`.

For an individual async send, publish the terminal outcome before completing the operation. Inline observers run or an executor handoff is attempted first. The receipt view propagates an operational failure exceptionally. The outcome view returns the failure and any captured receipt together, even if a reporting executor rejected the handoff. Failure to create the observation ID precedes the attempt and fails both views. A simple batch has one completion and separate observations for each reached email.

The [publication model](../../tools/mail-execution/TerminalPublication.tla) keeps the submission evidence separate from optional timings, progress and histories. From ID assignment onward, enrichment can lose a detail but cannot turn an acceptance into an error or replace a cleanup failure. `TerminalPublicationTest` checks that the result observer and detached outcome agree, including when a foreign exception carries another email's receipt.

## Who protects what

| State | Protection / owner | Important boundary |
| --- | --- | --- |
| `state`, `current` | The control monitor orders execution, withdrawal and failure decisions against stop requests. | The reporter and executor exchange the pending place through `Turn.holdPlaceUntilReporting` without taking each other's locks. |
| `work` | Published to the executor, then either consumed by the winning worker or cleared at queued retirement. | Started once by callers; a retry continuation may resubmit the same operation through a fenced internal handoff. |
| `retryingWork` | The operation publishes one volatile reference to the continuation. Its connection identifies the participating Mailers. | A close check during handoff consults those live scopes through cleanup. The operation drops the reference before notifying the caller. |
| `completion` | `CompletableFuture` synchronization. | Calling `complete` may execute already-attached non-async continuations on the completing thread. |
| Attempt notification | `MailSendAttempt.completed.compareAndSet(false, true)`. | Prevents a second outcome if batch failure handling encounters an already-reported email. It does not make all attempt fields independently thread-safe. |
| Attempt timing/email fields | Admission-ready publication followed by the single executing/finishing path; preparation belongs to execution. | They are not a mutable public concurrent model. |
| Cancellation/deadline resources | `MailSendControl` and each [registration](05-stop-registration.md). | `control.close()` may wait for an already-running resource action; it runs before notifying the application. |
| Current-operation context | `CURRENT_OPERATION` holds a same-thread stack of participating owners. | Marks initial and retry handoff, execution, delegation and terminal reporting. Restores the previous context in `finally`. |

`finish()` itself does not acquire the owner monitor while waiting for registrations or invoking observers. It enters `owner.finished()` only after future completion returns. The lock relationships inside control closure are documented separately.

## Race: execution starts before scheduling returns

`MailSendOperations.Participants` supplies the current self-wait check for a logical operation or a retained route. The initiating Mailer remains protected through completion. For delegates, the [live scopes](02-mailer-lifecycle.md) used for shutdown also answer the close check, including when a cluster selects a peer outside the configured chain.

`MailSendOperations.schedule` marks the submitting thread as executing within the Mailer until that operation has finished or the executor call returns. This covers ordinary sends, reserved transfers and retry resumptions. A thread factory or rejection handler that calls blocking `close()` would be waiting for this same call to return. The [lifecycle guard](02-mailer-lifecycle.md) refuses that wait. Admission and the right to execute are still separate decisions.

```mermaid
sequenceDiagram
    participant C as Submitting caller
    participant E as Executor
    participant W as Send worker
    C->>C: Write work, set ADMITTING
    C->>E: execute(turn)
    E-->>W: Publish this turn to worker
    W->>W: Claim the turn, enter RUNNING
    W->>W: Check stop, execute supplied work
    E-->>C: execute returns
    C->>C: The turn has already started, leave its state alone
    Note over C,W: Caller must not overwrite RUNNING or COMPLETING
    W->>W: finish result or failure
```

The same worker can finish, or even park a retry, before the first `execute()` returns. A late exception from that call cannot claim a different turn.
[MailSendInitialHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendInitialHandoffTest.java)
checks both a stop during the first handoff and a completed retry followed by an exception from the initial executor call.

Now pause the worker one step earlier. `Turn.readOperation` has read a live reference. The original factory throws and
`finishRejectedAdmission` wins the control monitor. It clears `current` and reports the failure on the caller.
When the worker enters `runTurn`, the identity check fails even though the reference it read was valid.
The [started wrapper](03-executor-admission.md#who-returns-one-physical-place) still has to leave the executor.
On a [resumed turn](11-mail-send-retries.md#when-a-worker-has-read-the-retry), cancellation or a deadline can win that same interval.

## Race: cancelling work that has not started

```mermaid
sequenceDiagram
    participant S as Stop signal thread
    participant O as Operation
    participant Q as Owned queue
    participant C as Control-completion worker
    participant W as Send worker
    S->>O: retireQueuedOperation
    O->>O: Claim COMPLETING, detach turn and discard action
    O->>Q: remove(turn)
    O-->>C: Executor handoff of terminal reporting
    S->>S: Return from signal action
    W->>O: run if concurrently dequeued
    O-->>W: Cannot claim retired work
    C->>O: Acknowledge reporting on the retired turn
    Note over Q,C: The second of physical exit and reporting returns the place
    C->>C: control.close fences registrations
    Note over C: May wait for the signal action above to return
    C->>C: Invoke observer or hand it off
    C->>C: Complete result, run inline continuations
    C->>C: owner.finished
```

A retry turn is already `PENDING_TURN` while its wrapper is on the way to the executor. If cancellation removes nothing, `submitAdmitted` checks again after the handoff and removes only that wrapper. The [retry sequence](11-mail-send-retries.md#one-async-retry-turn) shows the ownership transfer.

A caller-owned executor may retain a task after cancellation. The task loses its operation reference when the worker or cancellation wins. If the worker takes the turn first, cancellation follows the running [pool and transport](06-pool-claims-and-leases.md) boundaries. Reinvoking an old task can never claim a more recent turn.

## Terminal order and application code

For an ordinary send that reaches execution, the terminal path follows this order.

1. Supplied work exits, including transport or lease cleanup for the attempt.
2. Claim `COMPLETING`, release any retry ticket and discard `work`. Close retry work and its retained scopes before closing the control's registrations.
3. Notify success/failure through the per-email attempt.
4. Complete the private future. Each public handle clears its cancellation action before publishing its own result to continuations.
5. Call `owner.finished()`; restore the prior `ThreadLocal` marker when the surrounding helper returns.

Observer behavior is deliberately separate from result ownership:

| Configuration | What must finish before result completion / drain bookkeeping |
| --- | --- |
| No observer | No notification work. |
| Inline observer | Callback returns; its `RuntimeException` is logged and ignored. |
| Application executor | `execute(notification)` returns; the callback may not have started. Runtime handoff rejection is logged; there is no inline fallback or second send failure. |
| Direct executor such as `Runnable::run` | Actually runs inline, despite using the executor overload. |

The outcome's completion timestamp is captured **before** notification. On an ordinary send's normal cleanup path, a healthy pooled lease has been returned for reuse, invalidated disposal has settled, or a directly owned transport has been closed; healthy release is not physical disposal. For a batch, each email notifies while its shared transport remains in scope; its ongoing control pauses the deadline around inline callback / handoff time. Those per-email notifications precede the batch operation's eventual `finish()`. Do not apply the ordinary-send resource-retirement ordering to shared scopes. See [pool cleanup boundaries](06-pool-claims-and-leases.md) for exceptional release paths.

Cancellation is a request, not a final state or proof of non-delivery. This machine does not classify SMTP acceptance or retry safety. A late stop can coexist with an accepted receipt; classification belongs to the [cross-machine result contract](08-cross-machine-contracts.md). [Retry coordination](11-mail-send-retries.md) adds bounded waiting, timer handoff and terminal cleanup without changing that distinction.

## Actual-send measurements

[ADR 0026](../adr/0026-actual-send-diagnostics.md) adds an attempt-owned recorder passed explicitly through the existing paths.
For an async send, the caller records the request and readiness for admission. Execution starts before destination selection and preparation.
The operation publishes those facts to the executing or retiring completion path. The immutable report is frozen before observer dispatch, alongside the existing completion timestamp.
Preparation, async scheduling, acquisition, MIME, submission and cleanup measurements use monotonic time and need not sum to total orchestration time.

Ordinary acquisition obtains a connected lease or opens a direct transport. If requested, SOCKS negotiation takes place while the physical connection opens. Cleanup releases the healthy lease or disposes of the owned connection.
Shared setup and teardown remain outside per-email batch/open-connection outcomes. A produced receipt is retained before cleanup, so a later generic cleanup
exception cannot erase acceptance from the observer or the individual async handle. Suppressed cleanup failures cannot replace the earlier observed failure location.

An individual send freezes its outcome before completing the operation. `MailSubmission.getOutcome()` and `getCompletion()` create detached futures from that one completion. Compose previously obtained views with `thenCombine` if both are needed. An inline callback that blocks on its sibling can prevent the completing thread from reaching it.

The shared infographic's resource layers and ownership remain accurate; #750 adds terminal data, not another execution layer or lifecycle event stream.

## Tests and limits of their evidence

[ExecutionHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionHandoffTest.java) asks a real second caller for a place at each reporting boundary. Compare `execution-removal`, where the reporter is busy, with `execution-finished-before-pickup`, where the caller already knows that the send was cancelled. In both cases the last place stays occupied until the executor and the reporter have each acknowledged the turn. `execution-removal-pickup` lets the worker take the wrapper while removal is in progress. A competing message reaches its own observer on that worker before removal returns.

The [execution schedules](../../tools/mail-execution/execution_cases.py) also cover a borrowed worker, rejected notification and a one-email batch. For the batch the observation concerns the worker and completion handle. The individual receipt still comes from the per-email result.

| Test source / method | What the assertions establish |
| --- | --- |
| [MailSendOperationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java) — `queuedCancellationReclaimsCapacityBeforeInvokingItsObserver` | Holds the only worker, cancels queued work, checks empty owned queue inside the observer, checks completion-worker identity, admits replacement work, and proves the cancelled action did not run. |
| Same — `callerExecutorWrapperNeverRunsAfterCancellationEvenWhenItCannotBeRemoved` | Leaves cancelled work in an application executor, drains SJM bookkeeping without shutting that executor down, then proves later dequeue does not run the action. |
| Same — `admissionUsesTheRemainingDeadlineAndReportsOnTheSubmittingThread` | Saturates direct handoff, expires the send budget, checks timeout and caller-thread notification, and asserts the action never executes. |
| [MailSendObserverDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendObserverDispatchTest.java) — `outcomeIsHandedOffBeforeCompletionWithoutWaitingForItsApplicationExecutor` | Collects rather than executes notifications, completes and closes the Mailer, then invokes the saved callback and checks the exact receipt. |
| Same — `rejectedHandoffDoesNotReplaceSuccessfulOrFailedSends`, `directExecutorRunsInlineAndCallbackRuntimeExceptionsRemainIsolated` | Checks rejected handoff and callback runtime failures do not replace send outcomes; verifies direct invocation across repeated sends. |
| [MailSendTest](../../modules/core-module/src/test/java/org/simplejavamail/api/mailer/MailSendTest.java) — `completionViewsCannotCompleteOrCancelTheOperation`, `cancellationIsAOneShotRequestAndDoesNotResolveTheResult` | Mutating a detached view leaves real work/result untouched; requesting cancellation does not itself settle completion. |

These tests cover controlled examples. An executor that silently discards a task or an application callback that never returns can still prevent completion. [MailSendRetrySchedulingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetrySchedulingTest.java) replays an earlier task during the next handoff. The current retry must still receive its own decision.


## Local preparation and provider entry

[ProviderEvidenceTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProviderEvidenceTest.java) distinguishes failed reacquisition, a failed adapter lookup and an invocation that throws without producing a receipt. Only the last of these has crossed the new submission boundary. [Read the evidence table](../../tools/mail-execution/README.md#reading-a-provider-result) before changing receipt retention. The caller can still see an exception from another send without that send’s receipt becoming this operation’s outcome.

The submission timer starts before adapter discovery, which can run application code. After selection and compatibility checks, `TransportRunner.enterSubmission` checks the control again and commits the allowance. For an adapter or direct Jakarta Mail submission, `MailSendAttempt` then records provider entry. A custom callback uses the same stop and allowance checks. Its failure can describe a nested send, so the outer outcome keeps its own Message-ID and leaves the receipt absent.

The attempt owns its [submission evidence](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SubmissionEvidence.java). It records entry and captures the receipt before forwarding those events to optional diagnostics. An exception thrown during discovery can belong to another send. Preserve the failure for the caller and use only this attempt's evidence for the outcome. A checked compatibility failure can still produce SJM's own result. If an earlier invocation already received a refusal, [keep that receipt through discovery](11-mail-send-retries.md#intermediate-versus-terminal-failure).

Acquiring a connection does not mean provider submission has begun. Local MIME/envelope preparation can still reject a mismatch between final recipient occurrences and typed recipient policies. Under [ADR 0011](../adr/0011-transport-neutral-submission-outcomes.md#local-preparation-before-provider-entry-accepted-23-october-2026), that boundary reports PREPARATION without a receipt consistently through ordinary/retry completion and terminal observation. Genuine provider compatibility results and submission/cleanup receipts retain their separate facts.

This refines classification inside the existing operation and resource owners; it adds no admission, cancellation or lifecycle state. Preserve formerly healthy local-compatibility lease reuse only with evidence that the failure originated before provider entry. A provider/application exception after entry cannot qualify merely by carrying a preparation kind or compatibility cause. [#865](https://github.com/bbottema/simple-java-mail/issues/865) owns the correction.
