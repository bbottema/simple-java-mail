# Stop and deadline control

This control lets queue, pool and transport code react to the same cancellation request or time budget without making the timer thread finish the email send.

[Catalogue](README.md) · [Send operation](01-send-operation.md) · [Stop registrations](05-stop-registration.md)

A stop can retire a queued retry while an executor is still returning from the handoff. Its [participant checks](02-mailer-lifecycle.md) follow live scopes during cleanup. Closing a released delegate no longer waits for that handoff, even if another frame still protects the initiator. A retained batch continues to own its scopes when a single email stops.

## Time before a send

A direct caller can bound the wait for a place. A separate optional expiry starts on grant. The timer and an elapsed-time check on consumption use the same monotonic duration. Neither budget starts the email's deadline. For a single email, `sendMail` first captures the Message-ID, generates the observation ID and initializes per-send handlers. Expiry continues through those calls. `MailSendOperations.begin` starts the send budget after setup and before admission consumes the place. A slow handler factory can therefore cause `RESERVATION_EXPIRED` inside the call. A batch already has its own control when each reached email initializes its handlers. A pending listener task has no expiry alarm until its grant succeeds. A callback still signing after expiry cannot reclaim that place.

The deadline scheduler also wakes [capacity listeners](15-capacity-listeners.md) when a recovery interval ends. It never connects or runs the application callback. Cancellation of a real send reaches a cluster selection wait before a lease exists and a claim wait afterward.

## Where it sits

[MailSendControl](../../modules/core-module/src/main/java/org/simplejavamail/internal/util/concurrent/MailSendControl.java) owns the stop reason, remaining send budget and resource registrations. [MailSendOperations.begin](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java) constructs it before preparation or queue admission, using the Mailer's single deadline scheduler. The owner counts the operation, releases the lifecycle monitor and constructs the control. A timed control publishes a `Deadline` with one monotonic expiry before calling the scheduler. If an alarm fires before `schedule` returns, a late future can attach only to its own still-active deadline.

A control is not the result of a send. Requesting a stop does not complete a future, invoke an observer, establish an SMTP outcome or interrupt a Java thread. It invokes short internal actions that retire queued work, cancel a pool claim or abort a transport. The [send operation](01-send-operation.md) completes only after its execution and cleanup path finishes.

The scope depends on the entry point:

| Entry point | Budget scope |
|---|---|
| Ordinary synchronous or asynchronous send | One control starts before preparation and covers admission, execution and cleanup until `MailSendOperation.finish` closes it. |
| Simple batch | One control covers the whole batch, including lazy iteration and preparation. Observer notification between emails temporarily pauses its deadline. |
| `withOpenConnection` | Connection opening has its own control; each email has a fresh control. Application gaps and final scope cleanup have no send deadline. |

Sources: [MailSendOperations.beginEmail](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java), [MailerImpl.executeEmailSend / sendSimpleBatch](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java), [ReadyMailSend.prepare](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java), [FailoverSharedSends](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/FailoverSharedSends.java), [SendMailsInSimpleBatchClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsInSimpleBatchClosure.java), [SendMailsWithOpenConnectionClosure.openSmtpTransport / sendMail](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsWithOpenConnectionClosure.java).

When an admission wait runs out, `MailSendAdmission.admitTask` checks the send control after leaving the gate. If the total budget ran out before the alarm fired, the caller records the timeout and wakes the other waiters. Only the queue’s own expiry increments `CAPACITY_WAIT_TIMED_OUT`. [Admission accounting](03-executor-admission.md#race-reporting-and-removal-finish-in-either-order) also covers a queued cancellation whose report must wait.

## State is split deliberately

Only `StopReason` is an enum. Treating everything below as a single enum would hide combinations that really occur—for example, a timed-out control can be paused during failure notification and then closed.

| Independent part | Actual representation | Meaning |
|---|---|---|
| Stop reason | Nullable `StopReason`: `CANCELLED` or `TIMED_OUT` | The first recorded stop request wins. `null` means no stop has been recorded, not necessarily that time remains. |
| Lifetime | `finished` | `close()` has started retiring the control. It does not itself prove that all in-flight actions have finished. |
| Deadline mode | Final `timed` | Whether a total deadline was configured. Untimed sends can still be cancelled. |
| Budget | `deadline`, `pausedBudget`, `deadlinePauses` | The active deadline contains the absolute monotonic expiry. A pause saves the remaining time until the last nested pause ends. |
| Alarm identity | `Deadline` object and its `alarm` | An old scheduler task cannot claim a newer deadline, even when both use the same duration. |
| Failure classification | `failureRecorded`, nullable `stopAtFailure` | Freezes the stop reason at the first `translateFailure` call, including the absence of a stop. |
| Stop ownership | `issuedStops` | Lazily created weak set of exceptions issued by this control. A nested operation can have the same reason and a different receipt. |

The stop-reason machine, while the control remains open:

```mermaid
stateDiagram-v2
    [*] --> NoRecordedStop
    NoRecordedStop --> CANCELLED: requestCancellation wins the monitor
    NoRecordedStop --> TIMED_OUT: valid alarm or overdue boundary wins the monitor
    CANCELLED --> CANCELLED: later stop request has no effect
    TIMED_OUT --> TIMED_OUT: later stop request has no effect
```

Closing disarms the alarm and rejects further stop requests; it does not clear the recorded reason. An already accepted SMTP result can therefore coexist with a late stop recorded during connection cleanup. [AcquiredMailTransport.close](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java) preserves observed acceptance when a subsequent stop causes cleanup to fail. Do not infer a submission status from this diagram.

The following is a **derived budget view**, not another enum. It shows pause accounting for a timed control; stopping or closing prevents further alarms from being scheduled.

```mermaid
stateDiagram-v2
    [*] --> Counting
    Counting --> Paused: first pause saves remaining budget and invalidates alarm
    Paused --> Paused: nested pause increments depth
    Paused --> Paused: inner close decrements depth but depth stays positive
    Paused --> Counting: last pause closes and sets a new resumedAt
```

Pausing does not disable cancellation. If the budget was already exhausted when the outer pause began, `pauseDeadline()` still records a timeout after leaving the monitor. `DeadlinePause.close()` is idempotent for its normal, thread-confined try-with-resources use; the pause object itself is not a cross-thread coordination primitive.

## Transitions and executing threads

All references below are methods of `MailSendControl` unless named otherwise.

| Event / method | Guard and state change | Executing thread and work outside the monitor |
|---|---|---|
| Constructor → `scheduleAlarm` | Publish an identity for a timed operation. | The caller schedules the alarm outside the monitor, then checks whether the same deadline still needs it. |
| `requestCancellation` → `requestStop` | If open and no reason exists: record cancellation, invalidate/cancel alarm and snapshot registrations. | Requesting thread; fires the snapshot after releasing the monitor. |
| `checkStopped` | If elapsed budget is zero, request timeout; throw if any stop is recorded. | Preparation caller, admission caller or send worker. Does not depend on the watcher having run. |
| `expire(expected)` | Check the current identity and stop status. Record a timeout or publish a replacement if the timer ran early. | The deadline worker fires the registration snapshot or schedules the replacement outside the monitor. |
| `freezeFailure` and `translateFailure` | Decide whether cancellation or elapsed timeout won before the first failure. Translation retains the same decision. | The send operation can record the failure while retiring a turn, then prepare the exception with its evidence outside that decision. |
| `pauseDeadline` | Save remaining budget and cancel alarm only at depth zero; increment depth. | Thread entering observer notification/handoff. An already-expired budget requests timeout outside the monitor. |
| `DeadlinePause.close` → `resumeDeadline` | Publish a fresh deadline on leaving the last pause of a live timed send. | The caller arms the new deadline after releasing the monitor. |
| `close` | Set `finished`, invalidate/cancel alarm and snapshot registrations. Repeated calls return immediately. | Finishing thread; closes each registration outside the monitor, waiting for another thread's running action when necessary. |

`remainingNanos()` reads the published deadline once. It returns `Long.MAX_VALUE` while disabled or paused. Otherwise it subtracts `System.nanoTime()` from the monotonic expiry and clamps at zero. Admission can read this budget and the volatile stop reason without acquiring another lock.

The first failure snapshot records the stop reason. When `stopAtFailure` was `null`, a later `translateFailure` can return a contextual wrapper unchanged. If a stop won, `ownsStop` recognizes exceptions issued by this control by identity. The control monitor protects the weak keys. Repeated translation preserves the original instance without keeping earlier exceptions and their causes alive.

An adapter lookup or custom callback can throw a **different send’s** cancellation or timeout. When our stop wins, the foreign failure becomes the cause. The outer exception and outcome use only our own receipt, even if both operations were cancelled. See `MailSendControlTest.onlyStopsIssuedByThisSendCanPassThroughTranslationUnchanged` and [RetryProviderBoundaryContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/RetryProviderBoundaryContractTest.java) (`aCustomMailerCannotPublishTheReceiptOfANestedSend` and `cancellationDuringFailedAdapterLookupUsesOnlyThisEmailsReceipt`).

By default, `translateFailure` gives a new stop exception no receipt. `MailSendAttempt.translateSubmissionFailure` supplies the current receipt separately from the cause. This matters when an address validator, adapter lookup or `CustomMailer` propagates a nested send’s exception. The cause remains intact. The stop exception carries the same evidence as the terminal outcome, including an earlier refusal if the retry never reached its provider.

Use `translateKnownFailure` when the caller already owns the failure and its receipt, for example when a retry cannot resume and its original refusal is still current. Each reached email in a batch releases its evidence before the iterator advances, even with no observers.

A connection failure that routing can remedy is not yet the operation's terminal failure. `MailConnectionRoute` checks for a stop after failed acquisition cleanup without calling `translateFailure` for every failed candidate. If cancellation or timeout has arrived, it creates the stop exception with the caught setup failure as its cause, retaining any suppressed cleanup errors. Otherwise routing may continue; the remedied failure must not freeze the failure classification for later work.

## Why alarm generations matter

Cancelling a scheduled future with `cancel(false)` does not interrupt a callback that has already started. A generation comparison prevents that old callback from consuming a resumed budget.

```mermaid
sequenceDiagram
    participant W as Send worker
    participant C as Control monitor
    participant D as Deadline worker
    W->>C: pauseDeadline acquires monitor
    Note over W,C: Save remaining budget and detach old deadline, depth = 1
    D->>C: Old expire(g1) attempts to acquire monitor
    W->>C: Release monitor
    Note over W: Cancel old alarm, then run observer or hand off notification
    D->>C: Acquire monitor for expire(g1)
    Note over D,C: g1 differs from current generation:<br/>return without recording timeout or firing actions
    D->>C: Release monitor
    W->>C: Last pause close acquires monitor
    Note over W,C: depth = 0, publish fresh deadline with saved budget
    W->>C: Release monitor
```

A resumed send has a new deadline identity. An alarm left over from an earlier pause cannot consume the new budget. A scheduler returning a future after withdrawal cancels it outside the monitor. Elapsed-time checks at send boundaries still enforce the deadline if the scheduler runs late.

The only production pause call site is [MailSendAttempt.complete](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAttempt.java). It surrounds [MailSendObserverNotifier.notifyCompletion](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendObserverNotifier.java): the inline callback, or `Executor.execute` when an application executor is supplied. Work that executor runs later is not awaited. A direct executor executes inside this pause. Ordinary sends have already closed their control before terminal notification; pausing matters especially between emails in a simple batch, whose shared control remains open.

## Lock ownership and dependencies

| Lock / mechanism | Protects | Nesting and restrictions |
|---|---|---|
| `synchronized (MailSendControl.this)` | The first stop and failure decisions, current turn, deadline, pauses, registration membership and closure. | The operation and its control share this monitor. Alarm installation, cancellation, registration actions and waits run outside it. |
| Each `Registration` monitor | That registration's `closed` and `executingThread` | Its monitor is released before the action runs and before `close` acquires the control monitor to remove membership. See [registration fencing](05-stop-registration.md). |
| Final fields | `watcher`, `timed`; each registration's `action` | No mutation after construction. A registration returned after the control finished is marked closed before being shared. |
| `DeadlinePause.closed` | Whether this lexical pause scope has already resumed | Plain field, confined to its owning scope; not protected by a monitor. |

The operation marker in [Mailer lifecycle](02-mailer-lifecycle.md) is separate. A caller can inspect the published deadline and stop reason while holding the admission lock. `MailSendControlTest.capacityChecksDoNotTakeTheDecisionLockAndTimersRunOutsideIt` holds the decision monitor during those reads and checks both scheduler calls.

These are the production consumers of the control's boundary API:

| Consumer | Boundary checks / registered action |
|---|---|
| [MailSendOperation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java) | Checks before admission and execution; translates admission failures; registers queued-task retirement; closes the control before terminal reporting. |
| [MailSendAdmission.awaitTurn](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAdmission.java) | Registers a wake action for admission waiting and caps the wait with the remaining send deadline. |
| [ReadyMailSend.prepare](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java) | Applies selected governance/validation, checks stop before reservation, and closes unused resources on failure. `MailerImpl.executeEmailSend` translates the escaping terminal failure. |
| [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java) | Checks between candidates/retries; retires visit ownership on stop; retains setup/cleanup evidence when a stop prevents continuation. |
| [SendMailClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailClosure.java) | Checks before execution and after conversion in logging/custom-mailer paths; translates ordinary failures. |
| [AcquiredMailTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java) | Checks before acquisition and usable handoff; owns the direct abort registration or pooled lease through cleanup. |
| [TransportRunner.sendMessageOnTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/TransportRunner.java) | Checks before conversion and provider invocation; translates submission failures before transport cleanup. It does not acquire or close the connection. |
| [RoutedMailConnection](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedMailConnection.java) | A batch uses its existing direct or pooled stop registration. In a pinned callback each email gets a fresh registration because the opening control has finished. |
| [SendMailsInSimpleBatchClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsInSimpleBatchClosure.java) | Checks before iterable access, each email's preparation and subsequent send boundaries; freezes failures before shared-transport cleanup. |
| [SendMailsWithOpenConnectionClosure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsWithOpenConnectionClosure.java) | Separate opening and per-email checks, failure translation and abort scopes. |
| [BatchTransportEngine.claim](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchTransportEngine.java) | Registers claim cancellation; caps acquisition timeout by remaining budget; translates runtime claim failures. |
| [LifecycleDelegatingTransportImpl](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/LifecycleDelegatingTransportImpl.java) | Registers cancellation of this lease and fences that action before release/invalidation completes. |

The registrations and their ownership scopes are detailed on the [next page](05-stop-registration.md). Provider support determines whether a stop can abort blocked I/O; see [pool claims and leases](06-pool-claims-and-leases.md) and [Angus transport abort](07-angus-transport-abort.md).

## Invariants and limits

An application-supplied adapter can spend time deciding whether it supports a transport. Check the control again after discovery, even when the Mailer has no rate limit. If a stop wins there, release the unused reservation, leave the provider uncalled and preserve any previous refusal on the stop exception. A stop after provider entry still needs actual acceptance evidence.

- A stop reason is written at most once while open. Expired time and recorded timeout are distinct until a watcher or boundary records the stop.
- Application observers and future completion are not control actions. A slow control action can still delay other actions on the same signalling thread, so registered actions must stay short.
- `finished` means closing started, not that all actions are fenced. The first `close` caller performs the fence outside the monitor; another concurrent `close` returns immediately. Production resource retirement must wait for its owning close path, not poll `finished`.
- The owning operation closes the control before terminal reporting; resource registrations are also retired at their narrower ownership boundaries. This is what prevents a late signal from crossing into a reused lease, not merely cancelling the timer.
- A stop during failed setup cleanup retains that setup failure and its suppressed cleanup errors, and never starts another destination.
- No total deadline can forcibly terminate arbitrary caller code, a non-cooperative data source or every DNS implementation. A stop can be recorded while execution is still blocked; completion honestly waits for the execution/cleanup path.

## Tests that pin down this mechanism

Method names below link to the actual test class, not an assertion that every possible schedule has been tested.

| Test | What is established |
|---|---|
| [MailSendControlTest.anExpiredBoundaryDoesNotDependOnTheWatcherHavingRun](../../modules/core-module/src/test/java/org/simplejavamail/internal/util/concurrent/MailSendControlTest.java) | Deliberately blocks the watcher, lets time expire, then verifies failure translation discovers timeout itself. |
| `MailSendControlTest.aLaterCleanupCancellationCannotReplaceAnEarlierPrimaryFailure` | An initial no-stop failure snapshot survives a later cancellation and contextual wrapper. |
| `MailSendControlTest.firstStopReasonWinsAndLateResourceRegistrationSeesIt` | Repeated cancellation is idempotent and a late registration immediately observes it. This does not force a timeout/cancellation race. |
| `MailSendControlTest.nestedObserverPausesPreserveTheRemainingBudget` | Time longer than the configured timeout passes inside nested pauses without firing; expiry resumes after the outer close. |
| `MailSendControlTest.timeoutMustBePositiveAndRepresentable` | Zero, negative and overflowing durations are rejected; one nanosecond is accepted. |
| [MailSendOperationTest.admissionUsesTheRemainingDeadlineAndReportsOnTheSubmittingThread](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java) | Blocked admission expires using the send budget and reports on the submitting thread. |
| `MailSendOperationTest.slowTerminalObserverCannotBlockOtherDeadlineSignals` | A blocked terminal callback does not occupy the deadline worker, although it can delay subsequent terminal reporting. |
| [MailSendExecutionControlTest.inlineObserversBetweenBatchEmailsDoNotConsumeTheBatchBudget](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendExecutionControlTest.java) | An inline callback longer than the configured timeout does not consume the batch's send budget. |
| `MailSendExecutionControlTest.openConnectionGetsFreshPerEmailBudgetsAndDoesNotTimeApplicationGaps` | The same open connection survives application work longer than a per-email timeout between successful emails. |
| `MailSendExecutionControlTest.simpleBatchSharesOneBudgetAndDoesNotReachUntouchedEmails` | A later email expires within the shared batch budget; untouched emails get no outcome. |
| `MailSendExecutionControlTest.acceptedUnpooledSendSurvivesDeadlineDuringQuitCleanup` | Observed SMTP acceptance survives a deadline firing during unpooled QUIT cleanup. |
| `MailSendExecutionControlTest.nonCooperativeDataSourceDelaysCompletionButCannotSendAfterCancellation` | Cancellation does not pretend blocked caller code has finished; no message is submitted once that code is released. |
| `RetryProviderBoundaryContractTest` and `LateCancellationCleanupFailureTest` | Hold adapter selection across cancellation or deadline expiry. Check provider calls, allowance and the previous refusal with and without a configured limit. |
| [FailoverProviderContractTest.cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverProviderContractTest.java) | Blocks actual provider cleanup, cancels through the public handle, then releases cleanup. With and without an observer or cleanup error, the same completion/outcome failure retains setup evidence, closes once and contacts no alternative. The provider suite also runs with the pool artifacts absent. |

Coverage limit: the dedicated tests do not deterministically park an already-running old alarm at the control monitor and then force pause/resume before releasing it, nor force simultaneous timeout and cancellation contenders. The generation and first-winner rules above are source-derived invariants, not claims that those exact interleavings have a dedicated regression test.

Next: [How a registration prevents a late stop action reaching a new resource owner](05-stop-registration.md).
