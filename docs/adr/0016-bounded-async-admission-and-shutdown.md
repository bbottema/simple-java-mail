# ADR 0016: Bound asynchronous admission and drain accepted Mailer work

- Status: Accepted, recorded retrospectively
- Decision recorded: 2026-09-16; not the original decision date
- Applies to: `codex/10.0.0`
- Implementation status: The existing 10.0.0 behavior is implemented and unreleased. The 29 December 2026 amendments on [shutdown ownership](#one-owner-for-mailer-shutdown) and [connection check pickup](#who-may-start-a-connection-check) are accepted and implemented for 10.0.0.
- Standalone batch shutdown clarification: Accepted, 2026-10-22; implemented and reviewed for unreleased 10.0.0 under [#826](https://github.com/bbottema/simple-java-mail/issues/826) and [#827](https://github.com/bbottema/simple-java-mail/issues/827).
- Amendment: [ADR 0047](0047-predictable-mail-execution.md) (2026-12-16) defines ownership during grants, executor handoff and retirement.
- [Starting the completion worker after cancellation](#starting-the-completion-worker-after-cancellation) accepted 2026-12-31.

## Context

A worker limit controls concurrent work, not pending work. If an SMTP server stalls, an unbounded executor queue can retain prepared emails faster than workers send them. Connection-pool limits cannot bound that queue. Applications also need shutdown to finish work the Mailer has accepted before closing the resources it still needs, including synchronous sends and sends scheduled on application-owned executors.

## Unstarted standalone work after scheduling Error (accepted 2 November 2026)

Standalone batch scheduling retires unstarted work when executor admission throws an Error, then propagates the same Error. Graceful shutdown must not retain phantom accepted work. Ordinary rejection, already accepted operations and borrowed executor ownership retain their meaning. #956 tracks this released 9.3.9 defect; ADR 0015 owns the standalone orchestration boundary.

## Decision

### Independent offline preparation (accepted 2 November 2026)

Rehearsal and validation retain their synchronous, no-SMTP behavior during and after closing. They take no send place. A live settings reader can delay Session retirement only until it has a private copy. ADR 0014 owns their independent preparation configuration; releasing the sending Session's converter and ownership token must not retire or replace the old Mailer's preview policy. Existing send, connection-check, callback and close self-wait rules retain their scope. #709 tracks the correction.

This independence adds no rehearsal admission or drain. Work an application deliberately runs inside an accepted send or on the Mailer's owned executor keeps that enclosing lifetime, including the existing blocking-close self-wait guard. Once it has its private settings, a standalone rehearsal on an application thread can initiate or await sending cleanup without waiting for itself. Metadata-capture failure cannot skip initiating owned cleanup or silently reuse another Mailer's configuration.

Offer an opt-in waiting-capacity policy on the Mailer's owned executor. Capacity `-1` retains the unbounded default, `0` uses direct handoff, and positive capacities provide a bounded FIFO queue. `REJECT` reports a typed rejection immediately. `WAIT_FOR_CAPACITY` waits on the submitting thread for a bounded admission interval; it does not run SMTP work on that thread as a fallback. A total send budget can further shorten the wait.

Keep this queue policy independent of worker and SMTP connection counts. As refined for [#755](https://github.com/bbottema/simple-java-mail/issues/755), ordinary async destination selection, template application and validation follow admission, inside executor execution. Preparation errors complete the handle exceptionally; basic argument errors remain immediate. A simple batch occupies one executor operation and does not open its iterable during admission. The queue bounds pending operations, not retained bytes or the number of messages in a lazy batch. MIME conversion, attachment reads and protection are separate later work, not shallow governance checks.

Preserve caller-executor policy and ownership. A caller-supplied executor cannot be combined with non-default built-in queue settings; the application configures its own capacity and overflow behavior. SJM does not insert a second capacity-permit system around shared caller executors. Queue diagnostics are available for the owned executor and are detached, content-free estimates with rejection counters, not a coherent snapshot on which to base correctness.

Track accepted Mailer operations separately from executor termination. Starting shutdown closes send admission, drains accepted operations and observer handoffs, then closes the pool registration. Repeated shutdown calls join the same cleanup operation. Synchronous sends and external-executor sends participate in this tracking; application executors are never shut down or awaited as a whole. An open-connection scope remains active across application gaps until its transport and proxy cleanup finish.

Expose that lifetime through blocking `close()` and non-blocking `closeAsync()`, whether or not pooling is present. The latter returns a detached
`CompletableFuture<Void>` for composition: completing or cancelling a caller's view cannot alter resource cleanup or another caller's completion view.
The historical `shutdownConnectionPool()` name is removed because it misleadingly names one resource instead of the Mailer being closed.

Accepted public exception refinement, 20 October 2026: `Mailer.close()` declares only `ExecutionException` and `InterruptedException`, matching its
existing implementation's wait on the cleanup future. An execution failure retains the original cleanup cause. Interrupting the caller's wait does
not cancel shutdown or establish that draining/cleanup finished; callers can observe the same operation through `closeAsync()`. Self-worker
rejection, borrowed executors, observer boundaries and send results remain unchanged. The JVM descriptor stays `()V`, but a source implementation
that overrides the released broader `throws Exception` contract may need to narrow its declaration when recompiled. No new lifecycle operation or
shutdown exception type is added.

Use a dedicated daemon cleanup thread to wait outside the Mailer monitor. Reject blocking `close()` from the Mailer's own operation or owned worker to prevent a direct self-wait. Graceful shutdown does not request cancellation. Inline observer work is part of draining; accepted offloaded observer callbacks are application-owned after handoff and are not joined.

When Mailers share a built-in executor, [ADR 0047](0047-predictable-mail-execution.md#coordinate-blocking-close-on-the-shared-executor) governs blocking waits between borrowers. A borrower can finish its own work while the owner still owes worker termination. Only the owner shuts down the executor. A refusal to wait leaves existing shutdown and admitted work intact.

### One owner for Mailer shutdown

Copying a caller's Session settings or creating a cleanup thread can invoke application code. If that
code calls `closeAsync()` again, it needs a view of the same shutdown. A synchronized method alone
allows the original thread to enter twice. Waiting for a cleanup worker to start before recording who
owns shutdown also lets a callback wait for the worker it has yet to launch.

Claim one shutdown attempt, seal admission and publish its private completion before calling out.
Only that attempt's owner initiates cleanup. A concurrent or reentrant `closeAsync()` returns a
detached view without waiting for the initiator. Refuse a blocking `close()` that would wait for
its own launch, cleanup worker, live settings copy or Session properties lock with
`IllegalStateException`. Keep the existing rules for independent Mailers, borrowed executors
and admitted work.

The initiator [freezes the preparation settings](0014-send-time-rehearsal.md#session-settings-during-shutdown)
outside the Mailer and preparation monitors. A capture failure must still allow cleanup to start.
If the worker cannot start, fail the views of that attempt and let a later close retry the launch
with admission still closed. A failure from cleanup that actually ran remains the outcome of that
cleanup. The [standalone executor](#standalone-batch-shutdown-accepted-22-october-2026) shares the
launch rule and retains its own forced-shutdown behavior.

### Shutdown from pool callbacks (accepted 22 December 2026)

Inside [physical pool work](0015-execution-views-and-transport-pooling.md#ownership-of-physical-pool-work-accepted-22-december-2026),
request shutdown with `Mailer.closeAsync()` or `BatchTransportExecutor.shutdown()` and return. Observe the result from
independent code. A blocking `close()` on either type throws `IllegalStateException` before it can start or join
unfinished shutdown, even for a different target. A refusal leaves open admission open and any existing drain running.
If cleanup has already finished, return its actual outcome, including a failure. A failed launch with cleanup still owed
is different from completed cleanup.

The restriction begins when the pool publishes a registration, including calls to a key or class loader under the
registration lock. Independent inspection of a disconnected provider stays outside that interval.
The same restriction applies to nested calls in the scope. Ordinary application code continues to use
try-with-resources. The [reason for restricting independent waits](0047-predictable-mail-execution.md#shutdown-inside-physical-pool-work)
is that another operation can require the same pool worker after the wait begins.

### CLI shutdown

The standalone CLI daemon separately owns the process deadline recorded in
[ADR 0019](0019-local-cli-daemon.md#bounded-standalone-process-shutdown-accepted-30-october-2026) under #488. Its bounded stop and final process
termination do not change this graceful Mailer contract or add a Mailer cancellation operation.

### Ownership of a place during handoff (accepted 16 December 2026)

The built-in executor has one authority for admission. It assigns a place and its owner in a single decision. For a callback this identifies the registration and invocation before the handler can enter. The same authority decides whether consumption, withdrawal, expiry or shutdown wins. Consumption transfers the place to exactly one execution turn. Executor acceptance is a separate step. A rejected or obsolete handoff can settle only the turn it owns.

A waiting grant task joins the same FIFO as ordinary admission and direct reservations when the task runs. [Listener retirement](0047-predictable-mail-execution.md#9-make-completed-retirement-meaningful) withdraws its waiting requests and accounts for unused grants even if the application executor never runs a queued callback. Admitted sends remain in the Mailer's drain.

Commit these decisions before waking waiters, handing work to an executor, starting cleanup or completing futures. An [application executor](0047-predictable-mail-execution.md#8-support-borrowed-executors-under-explicit-conditions) can run work inline or reject it. A progress guarantee assumes it runs accepted work and signals rejection. Silent discard can prevent the send from finishing.

### Who may start a connection check

A borrowed executor may queue a check, fail to create a worker and run the queued task when unrelated
work arrives. A late task must never request credentials or open a connection after the scheduling
failure retired it. This extends the [standalone scheduling rule](#unstarted-standalone-work-after-scheduling-error-accepted-2-november-2026)
to asynchronous `testConnection()` and [both kinds of probe](0020-dedicated-smtp-connection-diagnostics.md#checking-recipients-before-upload),
including inspections across routes.

Worker pickup and failure to schedule compete for one pending action. Only the winner can take it.
If scheduling fails first, retire the action immediately, even if the executor never runs it.
Preserve the existing rejection translation and exceptional completion for other runtime failures.
If the worker has already taken the action, it owns the result and cleanup. An ordinary executor
exception after pickup cannot replace that result.

Propagate the original `Error` on the submitting thread in either order. Retire any still-unclaimed
action before propagation. When pickup won, the caller can see the error even though work has begun.
The error alone gives no permission to repeat the operation.

### Connection checks while holding a pooled connection

**Accepted 29 December 2026.** A failover-enabled `withOpenConnection` callback can hold the
only connection in a pool. Calling `testConnection()` from that callback would ask for a
connection that only the callback can return. A dedicated probe can encounter the same wait
indirectly through a concurrent health check.

Reject a synchronous Mailer health check, connection probe or recipient probe with
`IllegalStateException` when the executing thread already holds a pooled SMTP connection.
Check before waiting for a diagnostic lock or capturing routes. Apply the rule across Mailers,
including all-route requests and nested calls, even if a pool currently has spare capacity.
Leave the current operation, its connection and the Mailer's admission state intact.
The caller can check before borrowing or after returning the connection.

Apply the same refusal while the thread is doing physical work for a pool. For example, an
access token supplier can run while the pool is opening a connection. A competing health
check can already need the reserved place or the allocator's turn. The supplier must be
able to return before that check finishes. This applies to foreground and background
work, including connection validation and disposal, even before anyone has borrowed a
connection. Keep the two scopes separate because their lifetimes and shutdown rules differ.

An application executor that runs the check inline exposes the same refusal through the future.
Another worker can run its own check. The application must let the borrower return instead of
waiting on a future that might need its connection. Dedicated connections and offline previews
remain independent. See [the diagnostic contract](0020-dedicated-smtp-connection-diagnostics.md#checking-from-a-pool-borrower)
and [the dependency rule](0047-predictable-mail-execution.md#when-a-check-needs-the-callers-connection).

### Checks during route capture

**Amended 30 December 2026.** An invoice preview can block a connection check even though
the preview never opens a connection. A supplied settings getter can hold the properties
monitor while a concurrent check owns the diagnostic lock and needs those properties.
Starting a check inside the getter would leave each thread waiting for the other.

Refuse a health check, connection probe or recipient probe executing on the same thread
while SJM reads route settings or [copies live preparation settings](0014-send-time-rehearsal.md#session-settings-during-shutdown).
This includes offline delivery previews, rehearsal, validation and the copy made during shutdown.
Apply the rule across Mailers. A different Mailer can lead back to the first through its cluster
or failover path. Discovering that overlap later could already have contacted another relay.

Refuse the whole nested check with `IllegalStateException` before collecting destinations,
waiting for a diagnostic lock or contacting a relay. An inline executor reports the refusal
through its future. A separate worker can proceed under the usual rules. The settings callback
must return before waiting for work that needs its settings.

Allow the preview itself. Settings access gives the reader no send admission and no extra
claim on shutdown. Restore the prior restriction on every exit, including a failed nested
copy. Release the outer restriction as soon as the settings work finishes, before the
inspection starts its own visits. Later validation and rendering have no restriction
from the copy. Existing restrictions on the enclosing operation still apply.

### When a stopped send gives back its place

A finite built-in queue bounds admitted work even when reporting falls behind. Otherwise a blocked result observer could let a dispatcher keep taking jobs, cancelling them and moving the backlog to the reporting worker. All asynchronous callers share this budget, including [reservations and callback grants](0045-capacity-signals-for-pull-based-dispatch.md).

Each admitted executor turn has exactly one owner for returning its place. The worker takes responsibility at entry. Withdrawal can win before that, including after the wrapper leaves the queue. An exception on the submitting thread after worker entry must leave the worker’s place occupied. [Handoff ownership](../concurrency/03-executor-admission.md#who-returns-one-physical-place)

Remove a stopped task promptly and drop its captured work. Its place becomes reusable once the executor has released that turn and the completion worker has taken the result. Either can happen first. Give the place back once, before the result's own observer when removal has finished. Signal cancellation and deadlines independently of slow reporting.

A returning retry can pass admission and then lose its worker before the executor even queues the task. The operation must still report the earlier SMTP refusal. Hold its admission place under the same two conditions as a queued retry that loses its worker. A retry refused at admission never acquired that place. Its retry permit still bounds the work waiting to report.

`AsyncQueueSnapshot.getPendingCompletionCount()` counts places held solely because reporting has yet to start. Existing active, queued and reserved counts retain their meanings. An observer already running, an initial rejection and a parked retry with only a retry permit contribute nothing to this count. The retry owner [bounds parked work separately](0030-safe-bounded-mail-send-retries.md#keep-one-logical-operation-and-a-bounded-waiting-collection).

#### Starting the completion worker after cancellation

**Accepted 31 December 2026.** A cancelled invoice may be the last job in the queue. Its old task can
no longer send it, but the caller still needs the cancellation result. Put that result in the Mailer's
private queue exactly once before trying to start its lazy completion worker. If startup throws, try
to start the worker once more. Never resubmit the email or queue a second report.

If both attempts fail, retain the result. A later report can start the same worker. Shutdown can
also start it, whether shutdown was already waiting or begins later. A completely idle Mailer
can leave the result pending until one of those opportunities arises. This assumes a worker can
eventually start and the application's callbacks return.

Keep the [separation between signalling and reporting](0017-deadlines-and-physical-cancellation.md#decision).
Only the completion worker takes the report. The cancellation caller, deadline worker and shutdown
worker never run its observers. A deadline worker has no role in restarting the reporter. This keeps
ordinary sends free of an eager reporting thread and avoids an additional dependency on a timer.
[Reporting and removal](../concurrency/03-executor-admission.md#when-the-first-completion-worker-cannot-start)
describe how the Mailer drains retained results.

### Standalone batch shutdown (accepted 22 October 2026)

Apply the same separation between owned cleanup and caller observation to `BatchTransportExecutor`. Its `shutdown()` and `shutdownNow()`
return a fresh detached `CompletableFuture<Void>` on every call, observing one private cleanup operation. Completing, failing, cancelling or
timing out a returned view cannot finish cleanup, alter another view or change what `close()` waits for. A forced call can still escalate an
existing graceful shutdown. Actual cleanup failures retain their original cause, and caller-supplied executors remain application-owned.

This intentionally replaces the shared future identity documented in the released 9.3.6 API. Shared operation identity does not require shared
mutable observation. Applications observe completion instead of comparing returned futures or attempting to control cleanup by completing them.

Reject blocking `close()` with `IllegalStateException` before starting shutdown when called from this facade's own operation or worker.
The boundary includes synchronous callbacks, submitted callbacks, inline continuations and a supplied executor's handoff
while the operation still owes work. A completed inline operation drops its handoff obligation before the executor returns.
Nested execution retains every participating facade owner; leaving an operation restores the prior context, including when a callback fails.
An application can handle this rejection and later close normally from its owning thread.

Callbacks may initiate `shutdown()` or `shutdownNow()` without waiting for them. Waiting for cleanup within work that cleanup must drain remains
unsupported. This is a local self-wait guard, not a detector for arbitrary dependencies between threads or application executors. It changes a
direct indefinite wait into an explanatory failure without changing lease handling, ordinary external close or executor ownership.

Inspect the Session's default transport outside the standalone lifecycle decision. Recheck admission before publication.
Shutdown can complete while the inspection is outstanding, in which case registration is refused. The facade records a
cleanup launch before leaving the decision and starts a dedicated thread without inheriting application thread-local
state. During construction, the launcher refuses a blocking close of the same executor. It can still observe the
attempt through `shutdown()` or close an independent executor. Restore the caller's prior ownership before reporting
a launch failure. Existing views receive that failure and the next shutdown call can retry. Admission stays
sealed until cleanup finishes. Forced escalation remains counted until its effects return.
Once the cleanup worker observes the last operation and any earlier cancellation have
finished, a later caller joins cleanup. It cannot start a second round of cancellation.

[ADR 0015](0015-execution-views-and-transport-pooling.md) continues to own standalone resource management. The two tracking issues retain
implementation, verification and delivery evidence; the correction targets the development branch and does not constitute a published release.

## Recorded reasoning

| Evidence | What it establishes |
| --- | --- |
| [#656](https://github.com/bbottema/simple-java-mail/issues/656) | The archived support answer explicitly distinguishes thread count from queue capacity and leaves caller-provided executors under application ownership. Its caller-runs example describes an application policy, not the new built-in policy. |
| [#725](https://github.com/bbottema/simple-java-mail/issues/725), [completion comment](https://github.com/bbottema/simple-java-mail/issues/725#issuecomment-5636196495) | A busy or stalled server motivated opt-in per-Mailer backpressure, explicit rejection or bounded wait, content-free diagnostics and preservation of lazy batches and caller-owned executors. |
| [022dbc18](https://github.com/bbottema/simple-java-mail/commit/022dbc185a41d4e68fc6db75f157d478d713c3c4) | Implements queue controls and graceful owned-executor shutdown. The message specifically identifies lazy resource acquisition and restarting expired workers during direct-handoff admission. |
| [9b4d1118](https://github.com/bbottema/simple-java-mail/commit/9b4d1118b589926baff592d2d1c3d77d2ba6e050) and [lifetime catalogue](../concurrency/02-mailer-lifecycle.md) | Extends the integrated operation lifetime across cancellation/deadlines, resource cleanup and observer dispatch, including sends outside the owned executor. |

[ADR 0045](0045-capacity-signals-for-pull-based-dispatch.md) extends the same gate to direct reservations and callback grants. A waiting request is awakened on closure, stop or capacity return. A send still waiting for its initial place is rejected at shutdown. A granted but unused place is revoked. A consumed place belongs to an admitted operation. The FIFO gate makes the complete admission decision. An executor handoff that misses a worker during turnover can retry that transfer without another admission. Applications needing their own worker policy should supply an executor.

When a held place expires, an eligible waiter can use it even if the timer thread is busy. Preserve FIFO among live requests. A withdrawn, stopped or expired waiter loses its turn immediately, even if its thread has yet to wake. When shutdown revokes a reservation, a returning retry can take that place without waiting for rejected callers to leave the queue. Count a stopped task against capacity until both its executor turn has ended and the completion worker has taken responsibility for its report.

Record a refusal of initial admission on the [individual outcome](0012-terminal-send-observation.md). A Mailer borrowing another Mailer's executor receives that executor's actual refusal reason. A failure after admission, including worker creation or later retry scheduling, cannot retroactively reject the operation.

An accepted task needs a terminal result even when the last worker fails to start. Try to start a replacement for queued work. If that fails, retire only tasks still owned by the queue. Built-in workers use the Mailer’s construction-time provider class loader and skip inheritance of caller thread-local values. Protect the executor handoff itself against a blocking close that would wait for that handoff to return. [Worker-start and admission races](../concurrency/03-executor-admission.md#when-a-worker-cannot-start)

The same terminal-result rule applies if an externally changed thread factory returns `null`: a buffered task may already be accepted even though no worker was created. A direct-handoff caller must also receive a failure instead of waiting indefinitely for a worker that was declined.

## Alternatives and consequences

Keeping only the old custom-executor escape hatch would work for advanced applications, but ordinary users would have to recreate rejection diagnostics, configuration and lifecycle integration. Making queues bounded by default would change existing acceptance behavior; the accepted issue explicitly chose opt-in limits. Caller-runs overflow would apply backpressure but could unexpectedly move SMTP work onto an application thread. These comparisons explain the tradeoffs; only the opt-in direction is stated as the historical choice in #725.

Waiting only for owned executor termination would miss synchronous and caller-executor operations. Conversely, shutting down an external executor could disrupt unrelated work. Separate operation accounting allows the Mailer to drain the work it owns without claiming ownership of the scheduler.

Draining is not instantaneous and has no independent forced-completion guarantee. Slow inline observers, synchronous future continuations, blocked custom code or an external executor that never executes accepted work can delay it. An offloaded callback may still run after shutdown completes. An explicit `closeAsync().get()` inside one's own callback bypasses the `close()` guard; cross-Mailer dependency cycles are not generally detected. Connection-test/probe tasks are separate helper paths and do not automatically acquire the complete send-operation contract.

Serialize connection tests and probes separately from shutdown and admission. A stalled greeting must leave the executor free to reject another check immediately when full. A check acquires a lifetime scope when it starts, including on an application-owned executor. Shutdown can close admission immediately and then wait for the running check to release its scope before retiring the Session. Reject a blocking close from inside that check to avoid waiting for itself. Once shutdown is visible, both checks fail with `IllegalStateException` before scheduling, without increasing the queue counters. A scheduling rejection on an open Mailer instead reports `MailSendRejectedException`. Apply the self-wait guard to the handoff and the check itself. A queued check must recheck shutdown before opening a connection. An unstarted check on a borrowed executor cannot delay cleanup. The [recipient probe decision](0020-dedicated-smtp-connection-diagnostics.md#alternatives-and-consequences) keeps each physical check independent and disallows nested synchronous checks.

## Implementation and regression anchors

[ADR 0030](0030-safe-bounded-mail-send-retries.md) records the retry extension implemented under #756. Suspended retries have
their own bounded per-initiating-Mailer collection: an executor queue cannot bound work waiting outside it. They remain part of the
same admitted operation for cancellation and graceful draining. Each executor turn has its own queue identity. Return the
previous place before allowing the retry to compete again. If cancellation overlaps an executor handoff, recheck after
enqueue and remove that turn alone. Successful removal or worker exit ends physical ownership. A pending report may retain the place as described above.

- [MailSendExecutor](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendExecutor.java), [MailSendOperations](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java), [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java)
- [Executor admission catalogue](../concurrency/03-executor-admission.md), [Mailer lifetime catalogue](../concurrency/02-mailer-lifecycle.md)
- [MailSendExecutorTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendExecutorTest.java), [MailSendQueueTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java), [MailSendOperationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendOperationTest.java)

These links identify existing verification evidence; recording this ADR did not rerun those Java tests.
