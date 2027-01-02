# Safe mail-send retries

An ordinary async send can give back its worker and connection while it waits to retry. The same logical operation keeps the refusal, deadline and selected destination. A batch or open connection keeps its transport and waits on its current thread.

[Catalogue](README.md) · [Send operation](01-send-operation.md) · [Lifecycle](02-mailer-lifecycle.md) · [ADR 0030](../adr/0030-safe-bounded-mail-send-retries.md)

## Settling one submission

A retry starts by looking up its adapter. `SubmissionEvidence.beginLookup` keeps the last refusal available until `TransportRunner` commits the allowance and announces provider entry. An exception during lookup can belong to another email. It cannot authorize another retry. After entry, a failure without a receipt leaves acceptance unknown.

During an ordinary retry, `MailSendOperation.retains` consults the current retry work to protect the participating Mailers. A retained batch iteration or open callback already runs inside its connection's owner scope. Both protections extend through provider calls. `ConnectionFailoverTest.everyProviderInvocationProtectsTheEntireRouteUntilItReturns` checks A, B and C during adapter selection for the first attempt and its retry, then checks that the owners have been released.

`MailSendRetryingSubmission` records acceptance, a terminal failure or a temporary refusal with a proposed delay. An ordinary attempt releases its transport. A batch or callback retains the connection for its enclosing scope. Both close the per-email allowance even if recording or transport release fails. A failed release prevents retrying.

Optional submission history has no vote in that decision. If a step or its delay cannot be recorded, discard that history so a later delay cannot appear against the wrong invocation. A safe refusal may still retry. Acceptance stays successful unless a real operation such as cleanup fails. Keep secondary cleanup failures in release order. The [attempt cleanup model](../../tools/mail-execution/AttemptCleanup.tla), `HistoryDecisionTest` and `MailSendCleanupControlTest` check these cases.

## Owners and boundaries

The selected destination keeps its [approved relay keys](../adr/0048-tls-public-key-pinning.md) throughout a retry.
A replacement connection must pass its own handshake. Sending new work to a replacement Mailer does not change
the policy of an admitted operation while the original Mailer drains.

| Owner | State and responsibility |
| --- | --- |
| `MailSendRetryingSubmission` | Owns the frozen replay and determines whether another attempt is safe. Its connection identifies the participating Mailers. No reselection or second application of templates. |
| [SubmissionEvidence](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SubmissionEvidence.java) | Each email’s `MailSendAttempt` owns the invocation count, current receipt and last refusal. It creates this evidence on demand and clears it after the send, even without observers. |
| `MailSendOperation` | Owns the current turn, the live retry ticket, retry work and terminal decision. It asks the retry work which Mailers it still needs during a handoff. |
| `MailSendRetryCoordinator` | One monitor protects the permit count, ready queue, each ticket’s state and its timer reference. |
| `MailSendReplayBudget` | Short synchronized aggregate-byte accounting. Individual reservations are execution/terminal-path confined. |
| Initiating `MailSendOperations` | Lifetime, executor, shared deadline worker, lazy retry dispatcher, completion worker, replay and waiting bounds. |
| Selected Mailer | Retry schedule from its policy, SMTP configuration, templates, security and sending allowance. |

`MailSendRetryPolicy` groups schedule and resource settings for configuration, not mutable coordination. The initiator uses its own
policy's resource limits, even when a different selected Mailer supplies the retry schedule. Supplied Java choices override captured factory
properties; omitted choices inherit those properties before the built-in fallbacks on `MailerGenericBuilder`. Replacing the policy discards
the previous Java choices. A resource-only policy does not enable retries unless a schedule is inherited from properties.

The policy value retains omission without reading configuration sources. The Mailer validates its complete effective schedule and resource
budgets before creating resources. Attempts and initial delay have no built-in fallback; properties and Java choices can supply either part.
The Mailer builder's `getMailSendRetryPolicy()` returns its supplied choices, so an unfinished Java schedule remains inspectable and editable
through `toBuilder()` without validation or materializing inherited values. Only `OperationalConfig.getMailSendRetryPolicy()` exposes the
resolved operational policy. Inspection does not move validation or lock checking away from construction.
`clearRetrySchedule()` explicitly removes the schedule and its modifiers while retaining resource choices and inheritance.
`clearMailSendRetryPolicy()` also resets resource limits to the published fallbacks. Individual resets explicitly select the corresponding
fallback, and applicable locks reject conflicting choices. Runtime trackers remain attempt/Mailer-owned as above.

No bookkeeping monitor covers executor admission, MIME reads, SMTP work, cleanup or application callbacks. Timer actions only mark a bounded ticket ready.
The single dispatcher may block in executor admission or execute inline for caller-runs executors; it never occupies the deadline worker.
There is no per-email timer executor, unbounded deferred task queue, ThreadLocal diagnostic recorder or ambient relay-wide cooldown.

A retry can fail before the provider starts. For example, an adapter may decline a
content requirement while preparing a second submission. Keep the earlier refusal.
Return the retry ticket and replay bytes even if discovery or close exits unexpectedly.
A later email on the same Mailer must be able to use that memory. An exception in
the logging backend cannot turn a refusal into acceptance, cancel a permitted retry
or erase the final receipt.

## One async retry turn

The [operation](01-send-operation.md#states-and-transitions) decides whether to park or finish. The initiating Mailer's retry coordinator decides whether a waiting permit is available. The [executor gate](03-executor-admission.md#requests-and-reserved-places) decides when the next turn gets a place. A permit can stay charged while another send uses the only worker.

```mermaid
sequenceDiagram
    participant W as Built-in<br/>send executor
    participant O as Logical<br/>operation
    participant C as Connection and<br/>replay owner
    participant D as Retry<br/>coordinator
    participant G as Executor<br/>admission
    W->>O: Run the current turn
    O->>C: Try one submission
    C->>C: Record refusal<br/>Release lease and allowance
    C-->>O: Safe to retry after delay
    O->>D: Reserve a waiting permit
    D-->>O: Ticket
    O->>O: Publish<br/>WAITING_FOR_RETRY
    O-->>W: Return ticket for this turn
    W->>G: Return the old place in afterExecute
    W->>D: Activate ticket for remaining delay
    D->>D: Timer marks ready<br/>and wakes dispatcher
    D->>O: Resume the matching ticket
    O->>O: Publish PENDING_TURN
    O->>W: Hand off with<br/>retained participants
    W->>G: Compete for a fresh place
    alt Cancellation won during handoff
        O->>D: Withdraw ticket
        O->>W: Request removal<br/>of this turn
        Note over O,G: Reporting releases the permit. An admitted place also requires executor exit.
    else Execution wins
        W->>O: Claim the turn<br/>and enter RUNNING
        O->>D: Return the waiting permit
        O->>C: Reserve allowance<br/>Reacquire pinned destination<br/>Submit frozen content
    end
```

The delay starts when the operation reserves its ticket. The built-in executor gives back the previous place in
`afterExecute`, then arms the timer for the time remaining on the monotonic clock. Even with one worker and zero
queue capacity, the retry cannot reject itself.

An application executor activates the ticket when the action returns, including inline execution. This prevents
the previous turn from mistaking the next turn's `RUNNING` state for its own successful completion. Once the operation
publishes `WAITING_FOR_RETRY`, the previous turn leaves the replay bytes and receipt evidence alone. Cancellation can
then release them on the completion worker.

Each ticket owns one permit. The coordinator counts owners without keeping a second collection of their identities. Only ready tickets are in the dispatch queue.

```mermaid
stateDiagram-v2
    [*] --> RESERVED: reserve one permit
    RESERVED --> READY: timer fires
    READY --> DISPATCHED: dispatcher takes the head
    RESERVED --> RELEASED: dispatcher startup fails
    RESERVED --> WITHDRAWN: stop or timer refusal
    READY --> WITHDRAWN: remove from queue
    DISPATCHED --> WITHDRAWN: stop or failed handoff
    DISPATCHED --> RELEASED: worker claims the logical turn and returns its ticket
    WITHDRAWN --> RELEASED: reporter takes responsibility
    RELEASED --> [*]
```

An alarm can fire before its installation returns. Only a still-reserved ticket can accept the timer reference. A late installation cancels its own alarm outside the monitor. Withdrawal prevents any further signal. Closing twice cannot free a successor’s permit.

The waiting permit remains held through admission, queueing and [physical wrapper startup](03-executor-admission.md#who-returns-one-physical-place). The worker returns it after claiming the logical turn. If that claim never happens, the completion worker returns it during reporting. Withdrawing a timer removes its ready ticket immediately. A stopped retry waiting only on its retry permit adds nothing to the executor snapshot. A retry already in the executor also follows [ordinary place accounting](03-executor-admission.md#race-reporting-and-removal-finish-in-either-order). A late timer or wrapper cannot start another provider invocation.

A worker returns the retry permit before attaching telemetry and checking for a stop. If cancellation
arrives in that interval, another retry can already take the permit. The original worker still owns its
executor place. It reports the stop with the earlier refusal and skips the next submission.
[MailSendStartupHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendStartupHandoffTest.java)
checks both resources while the callback is running.

Withdrawal makes the timer harmless before asking it to cancel. If cancellation throws, preserve the original stop result and attach the timer error as a suppressed exception. The reporter still owns the next step. [RetryStopJoin](../../tools/mail-execution/RetryStopJoin.tla) and `RetryStopJoinTest` hold that reporter busy, fire a late alarm, then let reporting and shutdown finish. The permit must return once.

Resumption rejection claims `COMPLETING` while checking the stop reason under the control monitor. Preserve a stop that already won. Otherwise keep the exact SMTP refusal and receipt and suppress the rejection. A late cancellation while the reporter is busy cannot reclassify that failure.

`MailSendCleanupControlTest.aFailureRecordingRetryDiagnosticsCannotSkipClosingTheRetainedRoute` checks the failure path. Even if recording the failure throws, the operation still closes its retained route. The caller receives the original refusal with separate recording and cleanup failures attached.

Timer rejection must match the waiting ticket. Executor rejection must match the current resuming turn. If attempt two runs inline, parks attempt three and then the original executor call throws, the earlier rejection cannot retire the new ticket. If an old task runs again during a later handoff, its detached operation reference prevents it from executing any work.

The first pending ticket starts a private dispatcher outside the coordinator monitor. Concurrent callers share the startup result. Activating a retry keeps the operation's participant guard in place while the scheduler installs its alarm. Cancellation can withdraw the ticket before the scheduler answers. In that case the returned alarm is cancelled immediately. `anOldTimerCannotRejectOrStartItsSuccessor` exercises an alarm that fires, lets its turn park a successor and then reports a late failure.

[MailSendRetrySchedulingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetrySchedulingTest.java) holds the reporter busy through a rejection and a later cancellation. It checks the permit, timer withdrawal, receipt identity and original refusal.

## When a worker has read the retry

Suppose the first two attempts each received a different 451. A worker starts the third wrapper and reads
the operation, then pauses before taking the control monitor. The original factory call is still outstanding.

1. Cancellation, the deadline or failed resumption can retire this turn. Whichever wins, the last actual
   submission was attempt two. A stop carries its refusal and receipt. A failed resumption keeps that refusal
   as the primary failure and attaches the resumption error.
2. The completion worker picks up the report and returns the retry permit. The initiating Mailer can drain
   while the supplying executor still counts the started wrapper.
3. The worker resumes, finds that `current` no longer identifies its turn and skips attempt three.
   Its exit returns the executor place. If it exited before report pickup, the gate would instead count a
   [pending completion](08-cross-machine-contracts.md#one-turn-two-acknowledgements) until pickup.

[MailSendRetryHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetryHandoffTest.java)
uses distinct refusal objects and a controlled submission body to check second and third turns. It also lets
cancellation remove a queued retry while the factory is still blocked, or finish reporting before the wrapper
even reaches the queue. The original factory can throw after both resources have returned. The test probes
each resource separately and requires one terminal notification.
[SendRetry](../../tools/mail-execution/SendRetry.tla) checks these ownership decisions with
[WorkerHandoff](../../tools/mail-execution/WorkerHandoff.tla). The Java test controls the volatile read and
checks object identity. The [loopback checks](#verification-anchors) count actual submissions.

## Intermediate versus terminal failure

`MailSendOperation.resume` creates a fresh `Turn` after checking the ticket. `MailSendOperations.schedule` marks the handoff with the operation and its retained scopes. Blocking close from the borrowed executor would deadlock if any intermediate Mailer were omitted. The same guard covers inline work, including calls to a thread factory or rejection handler. Losing a worker or rejecting the handoff calls `rejectTurn` for the affected turn only. [MailSendRetrySchedulingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetrySchedulingTest.java) checks late handoffs, timer withdrawal and once-only completion.

The submission measurement includes adapter selection. Only crossing `TransportRunner.enterSubmission` advances the invocation count and clears the previous refusal. If the next adapter cannot handle the message, keep the actual refusal alongside the compatibility cause. A cancellation during selection similarly retains the refusal. No extra history entry belongs to either event.

For example, the relay refuses the first attempt with 451. During the next lookup, application code throws a 550 exception from a different email. The caller still receives that exception. The outcome keeps the original 451 and its recipients, and the invocation count stays at one. `RetryProviderBoundaryContractTest.adapterDiscoveryCannotAttachAnotherEmailsReceipt` checks both this sequence and a failure before any invocation.

If cancellation won while that lookup was running, the 550 remains the cause of the cancellation exception. The exception itself carries the same 451 receipt as the outcome. On a first lookup both receipts are absent. `cancellationDuringFailedAdapterLookupUsesOnlyThisEmailsReceipt` exercises individual sends and shared batches.

When selection succeeds but the final stop check blocks provider entry, `SubmissionEvidence.retainRefusalOnStop` attaches the earlier refusal as cause and retains its receipt. It also carries over any suppressed cleanup failure. The direct-transport child process in `RetryProviderBoundaryContractTest` exercises both failures together.

`SAFE_TO_RETRY_ALL` alone is insufficient. Eligibility needs a rejected whole envelope, structured temporary evidence and no contradictory
permanent, accepted or uncertain facts. A retryable refusal is not passed through terminal `translateFailure` until the retry owner decides to stop.
Non-retryable failures freeze their control classification before cleanup; suppressed cleanup errors cannot authorize replay or replace that failure.

Every invoked attempt consumes selected sending allowance. Failed capture or acquisition consumes no invocation. Cleanup failure ends retrying.
An accepted receipt is retained if later cleanup fails. Reacquisition stays pinned, supplies connection history rather than a fake submission entry,
and does not restart failover. Cancellation/deadline waits retain the prior genuine refusal receipt. A failed next acquisition or an
interrupted retry wait also retains it on the caller's common `MailException` until another provider invocation begins. The connection
or capacity failure keeps its own kind and cause, and the observer receives that same exception instance.

Another actual provider invocation retires that prior receipt's authority over the final outcome. If an unchecked provider failure then
prevents a new receipt, terminal observation and telemetry leave acceptance unavailable; they cannot reuse the earlier refusal as evidence
that the email remains unsent. Bounded submission history retains the earlier result. See [receipt authority across retries](../adr/0011-transport-neutral-submission-outcomes.md#receipt-authority-across-retries-accepted-29-october-2026).

On resumption, reserve the selected allowance before acquiring the next ordinary connection. Waiting at that rate gate must not hold a pooled lease
or proxy. If another borrower takes the opening, the retry [yields the same unused turn](09-sending-limits.md#when-the-last-connection-is-taken).
The earlier refusal remains available, and the prepared content stays unchanged. No additional attempt or rate charge
occurs until provider invocation. In a retained batch or callback the surrounding scope continues to own the connection.

## Shutdown and retained scopes

Shutdown stops new logical admission, then drains accepted work, including parked retries, before stopping owned execution resources. Otherwise
the executor would reject the very resumptions shutdown is waiting for. Closing a delegated participant also waits for its retained lifetime scope;
execution enters all participating owner contexts to preserve self-close detection.

An ordinary send uses `ReadyMailSend` as its retry connection. Batches and open-connection callbacks share [`RetainedMailSendRetry`](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RetainedMailSendRetry.java) for direct and routed sends. The enclosing scope owns the transport and the appropriate abort registration. Each reached email has its own submission evidence and retries with the same prepared Message-ID. A 421 in the overall reply or in any recipient reply ends retries on that connection. A 450 alone does not say the server closed the connection. An ordinary send can still acquire a new transport when eligible.

An ordinary retry starts a fresh [borrowing budget](06-pool-claims-and-leases.md#borrowing-with-a-sending-limit).
A lost opening during that acquisition keeps the same budget. If the pool times out after a 451, the caller and
observer retain the original refusal receipt. The timeout adds no submission and cannot activate failover.
[PoolAllowanceProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolAllowanceProgressTest.java)
holds the connection while the retry waits, then exercises timeout, cancellation and successful shutdown with a retry still admitted.

A batch can [reconsider its destination](10-connection-failover.md#retained-scopes-and-shutdown) after the current email and observer handoff finish. A retry never advances the iterator. An open-connection callback runs once and stays pinned throughout.

`RetryingWork.awaitRetry` handles synchronous waits in both paths. If the wait itself fails after a 451, a library-owned failure still carries the refusal receipt. A failed history update leaves the wait in place. A cancellation that already won keeps the refusal as its cause. Ordinary async sends use the separate ticket path.

## Verification anchors

[RetryTurns](../../tools/mail-execution/RetryTurns.tla) lets an old timer or executor respond after the next turn exists. The [Java driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryTurnTest.java) controls the timer while a loopback relay returns 451, 451 and 250. It checks the waiting permit before releasing the next turn and compares all three uploads. It also distinguishes a stop requested while parked from one requested after executor rejection was decided but before the observer returned.

[BatchRetryJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BatchRetryJoinTest.java) lets C accept the first email and refuse the second temporarily. The worker keeps B’s lifetime scope through the wait and second result callback. Closing B from that worker fails immediately. An external close drains, and the same worker can close B once the batch has returned. A second executor submission, an extra iterator read or a second SMTP connection fails the test.

Suppose a server refuses a message with 451 and the retry already has a place. Cancellation arrives while the executor is creating the next worker. [ExecutionHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionHandoffTest.java) holds worker creation and the cancellation observer separately. It releases them in either order. The caller must receive the original refusal receipt alongside cancellation, the relay must see only one submission, and another caller can use the place only after both obligations settle. Compare [reporting first](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-retry-reported.json) with [worker exit before the observer returns](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-retry.json).

- `MailSendRetrySchedulingTest` covers cancellation during handoff, bounded waiting, direct execution and zero-queue resumption with and without another contender.
- `MailSendRetrySmtpContractTest`: black-box wire replay, worker/lease release, shutdown drain, selected policy, retained scope and cancellation/deadline receipts.
- `MailSendRetryBoundaryTest`: contradictory facts, bounded delay calculation and aggregate/per-message byte reservations.
- `MailSendRetryDiagnosticsTest`: supplied-data invariants, safe rendering, immutable history and serialization.
- `MailerSendingLimitsTest.resumedRetryReservesAllowanceBeforeBorrowingItsPinnedConnection`: a controlled clock and pool-size-one claim prove that
  rate waiting precedes retry acquisition; advancing the clock permits the second invocation without another content capture.

These are regression contracts, not a proof that arbitrary application executors or callbacks will cooperate. A non-cooperative executor can delay admission,
and long configured delays lengthen graceful shutdown. Replay limits count content bytes, not an exact heap bound or durable queue.

## Admission while a retry is parked

The worker gives back its executor place on exit. The retry ticket still owns its bounded waiting slot. A direct reservation or grant can take the free executor place. At resumption the retry competes for admission with the remaining deadline. A held place stays held even when rejection stops the retry. Preserve the genuine SMTP refusal in that case. If cancellation wins during reacquisition and the stop still lacks a receipt, `SubmissionEvidence.retainRefusalOnStop` uses that refusal as the cause and carries the distinct acquisition failure and cleanup failures as suppressed evidence. `MailSendOperationTest.stoppingDuringRetryPreservesTheNewFailureAndThePreviousReceipt` checks all three identities. Closing initial admission allows an already admitted retry to drain.

[MailSendRetrySmtpContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java)
holds the first SMTP reply until shutdown starts in `oneAdmittedEmailCanRetryTwiceWhileItsOnlyWorkerDrains`.
An ordinary send, a direct reservation and a pool-aware grant each get two temporary refusals and one acceptance.
The test checks three identical uploads, one terminal outcome and no leaked places.
`aReturningRetryCannotTakeAPreviouslyGrantedPlace` covers genuine competition for that same place.
