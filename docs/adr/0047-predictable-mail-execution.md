# ADR 0047: Predictable execution through explicit ownership and executable specifications

- Status: Accepted
- Decision date: 2026-12-16
- Amendment accepted 2026-12-20: [How execution is partitioned](#why-these-boundaries) and [how owners cooperate](#handoffs-between-owners).
- Amendment accepted 2026-12-22: [Checking dependencies across execution owners](#checking-dependencies-across-execution-owners).
- Amendment accepted 2026-12-23: [Progress when borrowing a connection](#progress-when-borrowing-a-connection). The handoff, grant-time eligibility and [borrowing time](0015-execution-views-and-transport-pooling.md#how-pool-time-counts) rules apply to each borrowing attempt.
- Amendment accepted 2026-12-27: [Carry guarantees across operations](#carry-guarantees-across-operations).
- Amendment accepted 2026-12-29: [Discover changes outside the wait inventory](#discover-changes-outside-the-wait-inventory).
- Amendment accepted 2026-12-29: [Check worker startup together with sends and retries](#check-worker-startup-together-with-sends-and-retries). [WorkerHandoff](../../tools/mail-execution/WorkerHandoff.tla) is composed into the send model.
- Amendment accepted 2026-12-29: [Where the CLI daemon meets the Mailer](#where-the-cli-daemon-meets-the-mailer). [ADR 0019](0019-local-cli-daemon.md#verify-daemon-coordination-separately-from-mail-execution) owns the [daemon checks](../../tools/mail-execution/README.md#cli-daemon-coordination).
- [Reusable Java contracts](#exercise-the-same-promise-through-different-java-operations) accepted 2026-12-29 for [#1001](https://github.com/bbottema/simple-java-mail/issues/1001) and [#1002](https://github.com/bbottema/simple-java-mail/issues/1002). Implemented for 10.0.0.
- Amendment accepted 2026-12-30. [Check promises independently](#check-promises-independently) and challenge the checks with deliberate mistakes.
- Target: 10.0.0
- Implementation: The execution changes, [executable specifications and Java regressions](../../tools/mail-execution/README.md) are implemented for 10.0.0. The [reference harness](../../tools/mail-execution/README.md#reference-coverage) covers selected admission, dispatch, cancellation, retry and routing handoffs. The [domain replays](../../tools/mail-execution/README.md#which-caller-owns-the-next-decision) cover delayed effects and retained owners. The [joined schedules](../../tools/mail-execution/README.md#when-owners-share-a-decision) cover worker loss, recovery wake-ups and retained retries. The state reductions described in [the operation](../concurrency/01-send-operation.md#states-and-transitions), [admission](../concurrency/03-executor-admission.md#requests-and-reserved-places), [dispatch](../concurrency/15-capacity-listeners.md) and [routing guides](../concurrency/10-connection-failover.md) are implemented for 10.0.0.
- Tracking: [#989](https://github.com/bbottema/simple-java-mail/issues/989)

## Context and decision drivers

A dispatcher takes one invoice when the Mailer has room. What can it assume when it stops listening? Suppose admission has set aside the last place for the dispatcher, but the callback has yet to receive it. A listener that counts only running callbacks can report that it has finished while admission still holds the place. Both components can follow their own rules and leave the caller with a broken promise.

The same problem appears when a retry hands work back to an executor while a participating Mailer is closing. A state machine for each component helps explain its own decisions. The contract also needs to say who owns work **in transit**, which event wins a race and what a late response is allowed to do.

One coordinator could order these decisions and delegate their details. Its scope is the hard part. Two Mailers can use the same executor, one operation can retain several Mailers and a connection can serve several emails. The order required by one shared resource can extend beyond a single Mailer, while most decisions about one email concern that email alone.

Keep the ordinary send simple. Allow independent Mailers, SMTP connections and job preparations to run concurrently. Make the rules for the handoffs small enough to check, including executions where every individual step looks legal but a waiting caller never makes progress.

## Decision

### 1. Specify the promises independently of the Java code

Write the observable guarantees in TLA+. Use the TLC model checker to explore all reachable states in each finite configuration. Implement the actual decisions in Java. Use deterministic JUnit scenarios to check that the implementation honors those guarantees. Start each specification with the caller's problem, such as getting a place back after closing a listener. Include only the internal steps needed to expose competing outcomes.

Keep the specification and checker in development and CI. Applications need only the Java library. Provide a way to run the checks and follow a failing example in terms of public operations without first learning TLA+.

### 2. Give each decision one owner

**The logical operation coordinates its own execution.** It requests places from shared admission and delegates destination selection to a subordinate routing state machine. The operation decides whether its work can continue and which result to publish. Shared resources retain authority over competing users.

| Responsibility | Scope | Decisions it owns |
| --- | --- | --- |
| Send execution | One logical operation across its turns and retry waits | Which turn may run, which participants it retains, cancellation, deadline, cleanup and the single terminal decision. |
| Capacity and admission | One built-in executor shared by its callers | Available places, FIFO, grants, expiry and transfers. Listener eligibility, entry and retirement share the grant decision. A Mailer borrowing an executor retains responsibility for its own listeners. |
| Sending allowance | One limiter shared by the senders using that allowance | Order among eligible requests, the preparation turn, and the charge when submission begins. |
| Connection routing | One traversal requested by a send or connection scope | Eligible registrations, failed visits, permission to continue and the chosen destination. The pool applies its selection strategy and allocates leases. |

#### Why these boundaries

Group facts by **which resource they describe, who competes for it and how long it lives**. Keep changes together when a caller could otherwise observe a broken promise between them. Give a subordinate decision its own scope when its caller can finish that decision and use the result independently.

- **A place can exist before an email.** A producer can reserve the last place and return it unused. Ordinary sends, probes, callbacks and retries all compete for that same capacity. Assigning a grant and recording its owner must be one decision so a concurrent close can find it. [Admission and reservations](../concurrency/03-executor-admission.md#requests-and-reserved-places)
- **A send can outlive its place.** An ordinary asynchronous retry gives up its worker and place during backoff. It retains the original refusal, deadline and participating Mailers, then competes for another turn. A synchronous send can finish without ever asking for an executor place. [Send execution](../concurrency/01-send-operation.md#states-and-transitions)
- **A route can finish before the send.** Once selected, the destination governs preparation and sending allowance. A submission retry stays with that destination. A batch can request a new traversal between emails, while several sends through an open connection share the result of one selection. Shared recovery observations still belong to the destination. [Routing and retained scopes](../concurrency/10-connection-failover.md#retained-scopes-and-shutdown)

The [execution hierarchy](../concurrency/README.md#execution-hierarchy) describes what one operation delegates. The [resource ownership graph](../concurrency/README.md#resource-ownership-graph) shows where several operations depend on the same authority. Mailer shutdown, retry permits and destination recovery each keep their own rules. The number of Java classes, locks and smaller state machines follows from those responsibilities.

One state machine could describe the whole system using a collection of active operations, places and routes. It would only need to store the current combination. The reason to partition the decisions is that two sends through different executors can settle their admission independently, while two sends competing for the last place on the same executor must agree on one winner.

#### Handoffs between owners

For each handoff, specify the identity being transferred, what each party still owes, which event settles the transfer and what a competing caller may observe. Keep the coordination with the smallest object that spans those events. Add a separate coordinator only when it owns a decision that the existing participants cannot make locally.

For example, a retry can win admission and then fail to start a worker. Its **execution turn** connects two events. The executor must retire that turn and the reporter must pick up its result. Either may happen first. The first records its part on the turn. The second enables admission to return the place exactly once. Only then can admission give it to the next eligible caller, even while the result callback is running. This works even when another Mailer supplied the executor through a wrapper. [Reporting and removal](../concurrency/03-executor-admission.md#race-reporting-and-removal-finish-in-either-order)

**Batch route handoff, accepted 23 December 2026.** A batch can own C while the routing operation prepares B.
After setup and before transferring ownership, check the earlier stages of the [route proposed for the next email](0029-smtp-submission-failover.md#recovery-between-batch-emails).
Use the same check when keeping C. The routing operation releases a rejected replacement and preserves the refusal
if cleanup also fails. The batch retains responsibility for C. On success the batch takes ownership of B before
retiring C. A later incident cannot undo that decision. A stop or failed retirement still prevents the next read.

**Verifying separate checks, accepted 24 December 2026.** A batch staying on C must check A and then B.
Suppose both would stop on an authentication refusal. If A learns of its own refusal after its check,
the batch may still send this email on C. If B learns of its own refusal at the same instant, B can
still stop this email. [Model each check](../../tools/mail-execution/RetainedPoolJoin.tla) against the evidence
available to that owner. Check the effect of the later refusal at the next email boundary in Java.
A combined snapshot would lose this distinction.

### 3. Finish the decision before acting on it

For a given state and event, the owner decides the next state and any work to perform. Time readings, available capacity, external results and competing requests enter as explicit inputs. Confine a decision to its executing thread where possible. Protect shared decisions with a short local lock or an atomic transition. Commit the decision and release any lock before performing its effects. Never wait for another owner, invoke application or executor code, complete a future, log, do I/O or release resources that can call back while making a decision.

If an effect can fail or arrive late, identify the request, turn or visit it belongs to. Feed success, failure, withdrawal or rejection back to its owner. An executor may run a task inline before `execute` returns. A later exception from that handoff cannot undo the work or reject its successor. A stale completion may still owe cleanup for its own resources. It cannot change a newer decision.

### 4. Offer a signal or a place

Keep the general notifications `onAsyncCapacity` and `onPoolCapacity`. They let a dispatcher choose how much to take. For one job at a time, keep `onAdmissionGranted` and `onAdmissionGrantedWhenPoolHasRoom`. The latter checks the pool again before entry. Both secure one admission place. Neither reserves a connection.

Remove the unreleased `pullOneOnAsyncCapacity` and `pullOneOnPoolCapacity` invitations. With one available worker, two dispatchers can repeatedly receive the same invitation and the same dispatcher can lose every time. A grant gives a producer a place before it takes a job. Producers that prefer to keep all capacity free during preparation can use the general signals. [ADR 0045](0045-capacity-signals-for-pull-based-dispatch.md) defines these choices and direct reservations.

### 5. Register one callback at a time

Each registration has exactly one callback, one demand state, one concurrency limit and one lifetime. A Mailer can have several registrations, including multiple registrations of the same function. A new invoice can wake Billing without restarting an empty Orders queue. An application can share an executor across registrations if it needs a common limit on running work.

### 6. Keep preparation parallelism configurable

Run one callback at a time per registration by default. Allow `withParallelism` for producers that can claim and prepare several jobs safely. Count callbacks handed off and those already running against that registration's limit. Once the callback returns, the send it started continues independently. Applications coordinate their own queues, database claims and shared state.

### 7. Rotate offers and allocate places in arrival order

Offer turns round-robin among eligible registrations. Give places in FIFO order to live requests for admission, including ordinary sends, direct reservations and grant tasks. A grant task joins when it runs. Waiting in an application executor gives it neither a place nor a position in the FIFO. A notification never enters that line.

An eligible registration gets further offers if opportunities keep returning and dispatch makes progress. A live request for executor admission reaches the front if earlier requests progress or leave and places keep becoming available. Neither rule schedules the order of application claims, SMTP commands or completion. Applications own priorities and tenant shares.

The position in a scan and the next chance at admission are separate decisions. A visit during saturation cannot spend an admission turn. A returned place can be visible before its wake-up runs. Use the same gate decision for the available count and its opening sequence. A pending pool check does not reserve a place.

A registration waiting for a pool check must still get a fair opportunity when checks finish and capacity keeps returning. A faster registration cannot take every opening while its peer repeatedly checks the pool. Preserve turns across membership changes and preserve outstanding wake-ups when an alarm changes hands. An inspection that stalls indefinitely must leave independent work free to proceed.

#### Published room on a listener’s turn

**Accepted 24 December 2026.** A completed shared inspection identifies which registrations were eligible on the
current route. When a pool signal arrives after a busy observation, the dispatcher can reconsider a
[pool-conditioned grant](0045-capacity-signals-for-pull-based-dispatch.md#when-one-outbox-checks-the-pool-and-another-can-prepare-ahead)
using those registrations’ published capacity. Preserve a signal that races the inspection. Read only current room
for the original registrations under admission. Keep route discovery, selection, pool and recovery locks, and
application code outside that decision. An unrelated signal while all eligible pools are full earns no grant.

Use the observation only to offer a turn. Membership, recovery and capacity can change before the task runs.
A retired registration cannot stand for a replacement. A failed inspection supplies no eligibility evidence.
Discard obsolete observations with their watch. Check the live route again after FIFO admission. Existing
rules for expiry, withdrawal, unreadable pools and empty outboxes still govern entry and the next wake-up.

This costs a bounded set of registration references for the inspected route. Waiting for the shared read before
letting another listener proceed would block unrelated work. Offering a provisional place on every signal could
occupy the last worker even when every connection is busy.

### 8. Support borrowed executors under explicit conditions

The application must keep its executor available and run accepted tasks or signal rejection. Support inline execution, caller-runs behavior and explicit rejection. Keep callback work off the Mailer's own send workers. A silently discarded task or a circular wait introduced by the application can defeat progress.

SJM must prevent the self-waits it can identify. If a handoff keeps A, B and C active, a blocking close inside that handoff could wait for itself on any of them. Protect every retained participant for the duration of that call, including intermediate Mailers, rejection handling and inline execution. Drop that protection when the dependency ends.

Include dependencies SJM can identify at the call site, such as a private Mailer or a shared worker needed for progress. Preserve blocking close for independent work, with the physical pool exception below. Where another operation could depend on the caller indirectly, initiate shutdown with `closeAsync()` and return from the callback before waiting for completion. Two Mailers with separate executors can still depend on one another through an earlier retry.

#### Shutdown inside physical pool work

**Accepted 22 December 2026.** A provider closing an old connection for B calls `A.close()`. A can still finish
an accepted send on its own relay. If that relay fails, A can also select B and need the very disposal worker now
waiting for A. Both choices were possible when the callback began waiting. Even two idle Mailers can call each other
back during final disposal. A snapshot of current borrowers cannot settle whether the wait is safe.

Require asynchronous shutdown initiation during [physical pool work](0015-execution-views-and-transport-pooling.md#ownership-of-physical-pool-work-accepted-22-december-2026).
This includes publishing a pool and creating its workers, provider creation, token resolution, setup, reuse checks, abort, failed preparation cleanup, invalidation,
expiry and final disposal on the calling thread or a maintenance worker. A foreground allocator can hold the same lock
another borrower needs to return a healthy connection. The rule covers both SJM lifecycle entry points, including
calls between the standalone facade and a Mailer. It trades some previously valid independent waits for one rule
that also works when dependencies change. [ADR 0016](0016-bounded-async-admission-and-shutdown.md#shutdown-from-pool-callbacks-accepted-22-december-2026)
defines refusal and completion.

Limit the restriction to the dynamic extent of that work. Restore the enclosing scope after nested calls and exceptions.
Independent registration inspection, ordinary submission, a batch operation using a healthy lease and observer delivery
retain their usual rules outside that scope. Waiting on a future explicitly inside a callback can still create a cycle.

Check the decision when the request occurs. A later successful shutdown cannot establish that the caller was allowed
to wait at that earlier point. For an overlap such as cancellation before disposal, require a trace that reaches
both events in the claimed order. Check acceptance and lease health independently at the next borrow.

#### Background demand and permission

Accepted on 1 January 2027. [Generic Object Pool checks replenishment demand](0015-execution-views-and-transport-pooling.md#check-demand-before-background-permission-accepted-1-january-2027)
before calling application code. The demand observation, callback return and capacity reservation
are separate steps. A foreground claimant or shutdown can change the answer between them.

Keep application permission outside capacity bookkeeping locks. After it returns, recheck whether
the pool still needs a resource and may reserve it. Preserve the final permission check before
allocation and the obligation to retire an unused reservation. No lack of demand can erase an
already entered callback from shutdown accounting.

The verification must distinguish an idle pool, a due replenishment, demand disappearing during
the callback, permission being withdrawn, and retirement at each handoff. Require legal progress
as well as rejection. Observe actual callback entry, allocation and reservation release so a
test that only inspects the final pool size cannot stand in for these guarantees.

[CoreDemand](../../tools/mail-execution/CoreDemand.tla) separates those steps. The Java replay holds each
callback across shutdown and checks that the Session can be claimed again only after the owner has drained.
[PinRoute](../../tools/mail-execution/PinRoute.tla) keeps the first setup verdict separate from the reported
failure. The route decision must preserve that verdict and wait for cleanup before another relay can start.
See [ADR 0048](0048-tls-public-key-pinning.md#require-compatible-socket-factory-fallback).

Check the observable effect independently of the variable used to permit it. The first permission
call has no reservation. The second holds one. A completed route must name exactly one decision,
and a switch requires completed local cleanup. The peer seeing a socket close cannot prove that
the local close returned. [RouteActivation](../../tools/mail-execution/RouteActivation.tla) separates
the same obligations during construction, registration and rollback.

A custom Session getter can be called by the worker holding the pool's last place. A synchronous
send that needs that place would wait for its own callback. Signal independent work and return.
Call `closeAsync()` to request shutdown there and observe completion elsewhere. The existing
refusals for blocking close and live diagnostics still apply.

#### Keep a callback from losing another owner's work

The thread launching standalone cleanup may run application code during thread creation. Until launch returns,
it is the only thread that can start that cleanup. Reject a blocking close of that executor from the launcher
with `IllegalStateException`. A nonblocking request can still observe the current attempt. Unrelated executors
keep their usual close rules. Restore the enclosing context before reporting a launch failure.

Pool registration must survive a key's equality or hash callback. Reject a nested change before it can modify
membership, rotate selection or create a pool. Looking up an existing member by address must remain safe even
when another thread is removing its cluster. Both maps share one bookkeeping lock per registry so neither
operation can take those locks in reverse order. Independent registries remain available. Once a pool retires,
a retained selection must release any factory it can no longer use.

The pool owns physical disposal. A failure while notifying one independently requested completion view must
leave the other views, later disposals and shutdown able to finish. Callers still own the stages they attach
to a view and must keep inline callbacks nonblocking.

#### Coordinate blocking close on the shared executor

The borrower records its need for a worker when it accepts an asynchronous send or batch, before the executor can see the task. This obligation survives retry delays and inline result processing. It ends when the worker is no longer needed, including a terminal handoff to an independent reporter. A synchronous send on another thread can finish independently.

When a worker calls blocking close on a borrower, decide whether to admit the wait and stop accepting new operations together. Coordinate competing waits on the actual built-in executor. Even two different borrowers can need the same last worker. Permit a safe first wait, refuse a wait that would leave no worker to run the outstanding work and reject a cycle between already running callers even if a spare worker exists. Apply these rules to every caller joining a shutdown. Release the wait on every exit, including interruption and failure.

An inline callback can also run a synchronous send through a second Mailer. That
Mailer may have no asynchronous sends of its own and still hold the first worker.
Include active participants and retained retries using that executor when following
the wait. Count a nested close on the same physical worker only once. An independent
reporter or an operation already handed off can remove a dependency.

Refusal leaves an open target open. A shutdown already in progress continues. Keep the checks local to the executor and the current operation scopes. The application remains responsible for dependencies hidden behind executor wrappers, callbacks, external resources and waits across independent executors.

### 9. Make completed retirement meaningful

Assigning a callback grant and identifying its owner form one admission decision. There is no interval in which the place is held but invisible to retirement. Closing a registration prevents new entry and withdraws pending requests. An entered handler may finish and spend its grant, subject to expiry and Mailer shutdown.

When `registration.closeAsync()` completes, no handler is running or can enter and no unused place belongs to that registration. A task left in an application executor must be harmless even if it never runs. Retirement need not wait for that task. A consumed place belongs to its send, which drains independently. Another caller may already be using a returned place. Closing the Mailer revokes unused places and drains admitted operations under [ADR 0016](0016-bounded-async-admission-and-shutdown.md).

### 10. Freeze membership and reconsider room at each selection

Capture a finite set of registration identities on first selection in a group. When another candidate is needed, ask the pool to select again among the remaining eligible identities using current room, recovery permissions and the configured balancing strategy. Replacing a registration under the same key cannot add it to an existing traversal.

If A fails while B fills up, an available C in the same group can take the next visit. If all eligible peers are busy, ordinary sends and initial acquisitions respect the remaining wait and deadline. Capacity pressure alone cannot justify moving to another failover stage. Once destination-specific preparation starts, pin that visit. Connection failover ends at provider entry. The separate [safe retry decision](0030-safe-bounded-mail-send-retries.md) stays with the selected destination. When a batch [tries to return to its preferred relay](0029-smtp-submission-failover.md#recovery-between-batch-emails), it must be able to finish using the current eligible connection even if another batch holds the preferred one. Neither selection nor borrowing may wait for that other batch to release its connection.

#### Progress when borrowing a connection

Suppose an invoice needs the only connection in a pool. A batch has borrowed it and needs the same account’s sending allowance to finish its last email. The invoice must [yield its unused allowance](0027-factory-scoped-sending-limits.md#when-the-selected-pool-fills-up) before waiting for that connection. Both callers must be able to finish even if no third caller arrives to wake them.

The pool publishes room for each registration. The sender owns the wait and its remaining time. The limiter owns
[the order of preparation turns](0027-factory-scoped-sending-limits.md#when-the-selected-pool-fills-up). When considering
a younger request, it checks whether the older invoice's original registration has room and the invoice still has time to
borrow. That check determines precedence. The invoice keeps its position even if its thread has yet to run. Only the
invoice's own sender can take its turn. A later change in room leaves an existing grant intact.

Use a bounded read of the original registration's published state. Keep pool locks, selection, provider calls and
application callbacks outside the limiter monitor. A notification prompts another check. By the time it arrives the
place may already be gone.

If the limiter defers a younger sender and the invoice loses the opening, wake the deferred sender when the invoice
returns to waiting for room. It must also be able to proceed when the invoice withdraws, expires or loses its registration.
Check stop and the remaining borrowing time before letting the invoice resume its rate wait. An expired request cannot
hold up the queue while waiting to run again.

Borrowers compete for available connections. Wake waiting callers when capacity returns and let them recheck the selected registration. An earlier miss gives no exclusive right to a later opening. A new caller can take a connection before a woken caller runs, even repeatedly under sustained contention. Applications that need workload priorities or isolation choose how to dispatch their jobs and divide their pools.

A live waiter must make progress when its destination stays eligible, capacity remains available, its rate rules permit the send and the participating threads and providers make progress. Preserve cancellation and timeout handling throughout. The [rules for listener offers and executor admission](#7-rotate-offers-and-allocate-places-in-arrival-order) still apply independently.

During these waits, the pool selects a member and lends the connection, the rate limiter grants a preparation turn, and the initiating
send owns its deadline. Keep the [time already spent borrowing](0015-execution-views-and-transport-pooling.md#how-pool-time-counts) with the acquisition through each change of turn.
Check that a missed place cannot renew the timeout and that the overall deadline can end either wait.
Time spent checking provider capabilities during acquisition counts against the borrowing limit. Resume that clock
when the limiter grants the turn, even if the worker runs late. Once a controlled setup has observed interruption,
an observer cannot turn the abandoned setup into a usable lease by consuming the interrupt.

### 11. Check both safety and progress

| Kind of promise | Examples | Evidence required |
| --- | --- | --- |
| Safety, in every reachable state | A held place has one owner. A stopped turn cannot resume. Closing prevents new entry. A newer wake survives an earlier empty read. An operation has at most one terminal decision. Partial or uncertain acceptance prevents replay. | State invariants and transition checks, including late effects, plus Java tests of the observable results. |
| Progress under stated conditions | A waiting request advances. Eligible registrations receive turns. An admitted send reaches its terminal decision. Closing finishes. | Check for cycles as well as dead ends. State which capacity changes, recovery notifications, worker steps and returns from external code must occur. |
| External behavior | The application executes accepted work, makes atomic claims and persists results. A provider eventually returns. | Document the assumption and test what SJM can still guarantee when the environment stalls. |

Exercise publication of room, the wake-up, the next grant and the older sender's return to the limiter as separate
events. Let the first newsletter submit before the invoice thread resumes. Check both sustained room and a lost opening
with a second newsletter waiting. Neither the order of callbacks nor a final count of free connections establishes
which request got the turn.

For pool acquisition, check a return that races the start of a wait. Once capacity stays available, the waiter must progress without another return, timeout or cancellation. Separately exercise repeated overtaking during brief openings. That ordering is permitted for borrowers. A lost wake-up or two callers waiting on each other is a defect. Keep the stronger recurring-opportunity check for listener offers.

Check admission, dispatch, send and retry, and routing separately **and at their handoffs**. Include grant consumption by a send and a parked retry returning to an executor. Never assume the very progress being checked. For example, assume eligible workers run and capacity returns, then check whether Billing gets a turn.

For a returned place between two listener visits, [join inspection with admission](../../tools/mail-execution/DispatchAdmissionJoin.tla). For a timer that fails during withdrawal, [join ticket retirement with reporting](../../tools/mail-execution/RetryStopJoin.tla). For a send with a known receipt, [check terminal publication](../../tools/mail-execution/TerminalPublication.tla) separately from [the earlier cleanup decision](../../tools/mail-execution/AttemptCleanup.tla). These boundaries distinguish an unavailable observation from a failure of the send itself.

Choose the scope of each model by the promise under test. Java keeps the current state of each live participant. TLC explores reachable combinations in a bounded model. Splitting Java classes does nothing by itself to reduce those combinations. Join the participants whose interaction could break the promise and make any assumptions about the others explicit. For example, the [retry and worker model](../../tools/mail-execution/RetryWorkerJoin.tla) holds the reporter busy and lets another caller try to reserve a place. It can start with the destination already decided.

A counterexample should yield a reproducible sequence of events. Replay meaningful sequences against the Java implementation and keep the regression. A bounded check covers the stated model, bounds and assumptions. Real executors, synchronization, memory visibility, provider calls and resource disposal still require implementation tests. A general mathematical proof is outside the release criteria.

#### Check worker startup together with sends and retries

Suppose one caller is still trying to create a thread when another worker starts the queued task.
That worker now owes the executor its place back. It still has to claim the right to send the email.
If thread creation fails in between, the caller can report failure first. The worker must then skip
the send and return its place on exit. A reference it read before the failure gives it no authority
to act afterwards.

Keep the rules for [physical pickup and return](../concurrency/03-executor-admission.md#who-returns-one-physical-place)
in a [supporting TLA+ module](../../tools/mail-execution/WorkerHandoff.tla). Compose them into [SendRetry](../../tools/mail-execution/SendRetry.tla)
for the initial handoff and every retry. Explore the two decisions in the same state space so that
startup failure, cancellation, deadline expiry and shutdown can intervene between them. The executor
still decides who returns the place. The [send operation](../concurrency/01-send-operation.md#states-and-transitions)
still decides which turn may run and which result to publish.

For example, after a temporary SMTP refusal, a cancelled retry can release its waiting permit
while the worker still owes the executor place. Preserve the earlier receipt and report the outcome
once. Check who may transfer or release each resource at the moment it changes hands. A correct
final count can hide an early release. Check that the losing path eventually discharges its own
obligations under the stated progress assumptions. Keep Java regressions for the actual interleavings.

A withdrawn turn can no longer submit its email. It still owes its original result, even if
the first worker launch fails. Check [reporter startup](../../tools/mail-execution/ReporterHandoff.tla)
separately from withdrawal and actual pickup. Model a peer arriving during construction and
shutdown arriving on either side of the failed launch. The [recovery rule](0016-bounded-async-admission-and-shutdown.md#starting-the-completion-worker-after-cancellation)
does not assume that a completely idle caller will receive another request.

#### Checking dependencies across execution owners

Who can end this wait, and what does that participant need in order to do so? For each wait, record the resources the caller keeps, the event that lets it continue, who produces that event and who releases the resources on every exit. Follow each internal dependency to its producer. If two progress arguments rely on each other, check those participants together. State external assumptions explicitly.

Use one shared TLA+ specification to describe how those dependencies fit together across the runtime. Keep the detailed models for each decision. Run bounded configurations of the shared specification that vary who owns or shares an executor, lease, allowance, wake-up or lifetime. Include longer chains wherever the actors can depend on one another. Check progress for each waiting participant even while unrelated work continues. Java retains its existing decision owners.

When TLC finds a sequence that Java appears to exclude, identify the first impossible step. Document the guard, identity rule or ordering guarantee that excludes it. Refine the model and keep a nearby case in which the problem must still be detectable. A failed attempt to reproduce the sequence leaves the question open. A Java sequence the model cannot express also calls for review.

#### When a check needs the caller's connection

**Accepted 29 December 2026.** Include both the pooled connection and the diagnostic turn
in the [dependency analysis](#checking-dependencies-across-execution-owners). A borrower can
wait directly for its own connection, or wait for a diagnostic turn held by another caller
that needs the same connection. A long claim timeout can eventually end either wait.
Require progress without that timeout.

Use the [same decision](0016-bounded-async-admission-and-shutdown.md#connection-checks-while-holding-a-pooled-connection)
for every check while the current thread holds a pooled connection. Separate that fact from
ownership of the Mailer, executor or physical pool work. It starts with a successful borrow
and lasts through handback, including exceptional exits. Overlapping leases during a batch
switch can return in either order. The restriction ends when the last one returns.

Physical callbacks have their own restriction for their entire duration. Before handoff,
the pool can hold its last place or the turn needed to prepare another connection. Either
can block the competing check. A lease count of zero tells us nothing about these waits.
Exercise both with the lease guard intact and only the physical callback guard removed.

The [pooled diagnostic model](../../tools/mail-execution/PooledDiagnostic.tla) exercises both
blocked orders with the guard removed. With the guard enabled, require the borrower to return
and the waiting check to finish. Check a dedicated connection and a separate worker too.
Observe actual relay activity and handback independently of the exception.

#### Carry guarantees across operations

An operation inherits the guarantees of the resources it uses. For example, a diagnostic that keeps one Mailer
active while waiting for another must respect both Mailers' shutdown rules even though it never sends an email.
Identify those guarantees before choosing what to model. A passing check for the original caller transfers only
when the new caller has the same decision owner, ordering, dependencies and assumptions relevant to that guarantee.

Check the rule at the point where it matters. If permission to start can expire during a wait, account for every
supported way it can expire. Check both losing permission before entry and letting admitted work finish afterwards.
An interruption and an owner retiring can invalidate the same decision while requiring different reports.
Extend the existing model where it can express the distinction. Join owners when neither can establish the guarantee
alone. Keep equivalent Java paths under one rule and exercise their observable differences at the real boundary.

Work backwards from the first effect that needs permission. Walk through the Java helpers, including implicit
resource cleanup, and ask where a caller can still block. If an event during that wait changes the permitted
outcome, give it a place in the model and a Java regression. When several waits have the same meaning, they
can share a modeled state provided the Java checks exercise each wait independently.

For example, a [connection check](0020-dedicated-smtp-connection-diagnostics.md#one-diagnostic-connection-per-inspected-route)
can acquire a diagnostic lock and then wait to enter the destination's lifecycle. During either wait a Mailer
on the route can close. After the exchange, returning the same lifecycle scope can delay the result. At that
point a close must let admitted work finish, while an interruption must leave the relay's answers intact.
Test with successful earlier routes so an unrelated failure cannot satisfy the expected unsuccessful outcome.

Apply the same pickup rule to asynchronous connection checks. An executor failure after pickup cannot
replace a result with a rejection. The [probe startup model](../../tools/mail-execution/ProbeStartup.tla)
also distinguishes the interrupt event from the thread flag observed after a credential wait.
Losing that distinction can authorize a second relay after the caller stopped the inspection.
Represent successful local work as a repeatable step too. One callback can return normally
with the flag set and the next can clear it. Check the first connection as well as later
routes. An uninterrupted run must still reach both relays.

Two calls to the same cleanup method can settle different questions. In an all-route probe, returning C's
scope settles C's result. The caller still owes A a separate release for the inspection as a whole. If the
caller is interrupted during that wait, C's result stands and the overall inspection fails. A can finish
draining once its scope returns, before the caller reads the final result. This distinction was accepted
on 29 December 2026. Keep both decisions observable in the [model](../../tools/mail-execution/ProbeHandoff.tla)
and replay them against different Mailers so one wait cannot stand in for the other.

The wait inventory records reviewed dependencies. It cannot discover an omitted participant. Challenge each assumption
by asking whether a supported call back into SJM can prevent the assumed return. If it can, follow that dependency.
If progress requires the application to return without waiting, state that obligation and demonstrate the supported
way to do it. Rejecting additional application behavior is a separate contract decision.

#### Discover changes outside the wait inventory

A helper can start waiting after its caller has checked permission to proceed. The caller, its
compiled call sequence and the model can all stay the same. A reviewer who starts with the
registered methods alone may never see the new wait.

Start each review of production Java changes with a [report of changed paths and declarations](../DEVELOPMENT.md#reviewing-production-java-changes)
across all modules. Include new and removed code, even when no existing contract names it.
Use the report to find changes to who decides, what can happen before the decision takes effect
and who must finish the work. Follow those responsibilities into unchanged callers and helpers.

Require the review and keep the report advisory. Its findings introduce no new build gate.
The existing targeted source, compiled, model and Java checks still apply. When an ordering can
change an observable outcome, apply the [same evidence rules](#carry-guarantees-across-operations)
as for a known handoff. Comparing revisions cannot discover every gap already present in the baseline.

### 12. Keep the scope at mail execution

Apply these rules to admission, listener dispatch, execution, retry and routing. Preserve the existing contracts for [cancellation](0017-deadlines-and-physical-cancellation.md), [terminal evidence](0012-terminal-send-observation.md) and [sending limits](0027-factory-scoped-sending-limits.md). Preserve an SMTP acceptance receipt even if cleanup fails. An ordinary send waiting for allowance holds no connection. Keep message composition, receipt interpretation and application workflow separate. The [Integration Toolbox](0044-durable-mail-queue-handoff.md) lets applications choose when to prepare mail. Job storage, transactional claims, acknowledgement and crash recovery stay with the application.

#### Where the CLI daemon meets the Mailer

The daemon decides whether to execute a command and which cached Mailer it may use.
The Mailer decides whether to admit the send, how to handle a refusal and when its own
work has drained. Losing the CLI reply cannot authorize another submission. Closing a Mailer
does not establish that the daemon has finished replying or can release its instance lock.

Check these handoffs from both sides. Give the [daemon contracts in ADR 0019](0019-local-cli-daemon.md#verify-daemon-coordination-separately-from-mail-execution)
their own bounded models and use the same verification tools, deliberate faults and Java replay approach.
Keep the Mailer rules in force wherever the daemon enters mail execution or depends on its cleanup.
Assess the daemon's private coordination under ADR 0019 without relaxing the
[decision and effect boundary](#3-finish-the-decision-before-acting-on-it) for Mailer code.

### 13. Check observable Java behavior against the accepted specification

Suppose Billing closes its registration while a callback holds the last place. If the callback has already entered, it may still spend the grant. Closing must wait for the callback to return. Once it returns, the registration can finish closing even while the resulting send is still running. A test that checks only the final count of free places would miss premature closure.

Use **observable trace refinement**. At agreed checkpoints, the observations from one Java run must all fit **one legal execution** of the accepted model under the same inputs. When either side of a race can win, keep every explanation consistent with the observations so far. Fail at the first checkpoint that rules out the last one. Require a complete matching history at the end. Java can combine steps or use a different internal representation as long as it preserves the observable guarantees.

Separate what the test controls from what SJM decides. A test may hold a scheduler reply, start shutdown and then reject the timer request. It must observe which failure the caller receives and whether the place was returned. A counterexample supplies the circumstances of a defect. Derive the permitted results from the accepted specification and review them against the public contract. If the contract and model disagree, resolve that difference before using the example as a regression.

Exercise real decision owners, integrated Mailers and public sends against a local SMTP server where the respective guarantees can be observed. Control external effects with clocks, executors, barriers and provider fixtures. Keep any necessary internal seams narrow. Never set private state to force a result. The harness lives entirely in development and test tooling. Applications acquire no dependency, callback or recording overhead.

#### Exercise the same promise through different Java operations

An application executor can keep a task and then fail to start a worker. If the caller wins the
decision to retire that task, running it later must have no effect. A send, a connection test and a
recipient probe owe callers different results. They can still share a test that lets the executor
run the saved task and observes whether any work started.

Express a shared guarantee once as a reusable Java test contract. Each participating operation supplies
its public entry point, a way to reach the decision and the observations that have meaning for that
operation. Vary the Java circumstances independently of the schedules chosen for TLC. For example,
vary when the executor fails separately from how it fails. Pair each forbidden effect with a nearby
case where the effect must occur. A probe that never visits a second relay would pass a test that
only checked for the absence of a connection after interruption.

Keep the decision with the component that owns it. Share production code where ownership and lifetime
agree. Sharing a test does not require the Mailer and the standalone batch executor to share a runtime
coordinator. The initial applications are [shutdown](0016-bounded-async-admission-and-shutdown.md#one-owner-for-mailer-shutdown),
[task pickup](0016-bounded-async-admission-and-shutdown.md#who-may-start-a-connection-check),
[interruption across probe routes](0020-dedicated-smtp-connection-diagnostics.md#remembering-an-interruption-across-routes)
and [mailbox resolution](0014-send-time-rehearsal.md#resolving-a-group-for-delivery).

Use the existing model when it already rules out the wrong outcome. If another participant can change
the decision, represent that interaction in the relevant bounded specification. Check Java exceptions,
provider callbacks and actual relay activity where they occur. For a deterministic transformation such
as group expansion, compare each path with an independently specified ordered list. No scheduler model
is needed for that rule.

#### Measuring what the checks detect

Ask two questions. Can the suite produce the failure on its own? If someone supplies the execution,
can the matcher recognize the violation? The two answers can differ even when the specification
expresses the right rule.

For the first comparison under #1001 and #1002, have an independent reviewer select additional
cases and their valid counterparts. Derive the expected behavior from the caller's contract.
Keep those cases separate from the test authors until both sets of checks are frozen. Compare
the existing and proposed checks on identical inputs before repairing the implementation.

Credit a detection only when the check identifies the broken guarantee. Record a structural warning,
an unrelated failure, an unconfirmed execution and an incorrect rejection of valid behavior separately.
Two drivers that delegate to the same assertion supply one piece of evidence. A selected sample can
expose a blind spot. It cannot establish a detection rate for the whole library.

#### Check promises independently

Start with what a caller can observe. Name the event that authorizes work, what can withdraw
that permission and what each participant still owes in either order. Include a case in
which the work must proceed. For progress, identify the particular caller waiting for
service and state which opportunities and returns the environment must supply.

For example, a Mailer closing during an inspection must let an admitted check finish.
It can prevent the next check from starting. The caller still needs a finding for every
captured destination. These are three separate obligations. Counting only the visits
that ran would let a missing destination disappear from both the implementation and the test.

Keep a [small independent mapping](../../tools/mail-execution/obligations.py) from the
reviewed promises to the assertions enabled in ordinary configurations and to Java evidence.
A deliberately broken variant can still fail its own test after the ordinary configuration
has lost the rule. Where two observations usually agree, include an execution where they differ.

Check that an ordinary configuration still explores the intended participants and orders.
A constraint that demonstrates one overlap can hide other orders if copied into that configuration.
When the argument depends on a thread owning a particular monitor, establish that ownership
at the contested operation. Seeing a method enter the monitor earlier cannot establish that
the thread still holds it. Check the first permitted operation after release as well.

Read the effective inputs with the checker that executes them. Verify the specification, bindings
and limits on exploration along with each assertion. Keep an example that can run only under a
particular ordering separate from the check of all legal orders.

Two waits may give the same final answer. Check where the event actually happened in Java
against the promised order. Observe ownership when it changes and sample the result again
after publication. A later correction can hide an earlier unauthorized effect. A single
schedule can cover several waits only when it actually exercises each of them.

For instance, a pending close future alone cannot show that a Mailer still owns an
active operation. Its cleanup worker might simply have more to do. Hold the command
open and check whether the actual owner's operations have drained. For a resource,
check who attempted disposal and what evidence exists of release. Either fact can
be lost while the other one still looks right.

Check the evidence that distinguishes two controls. For example, two traces can both end with
an unauthorized command. In one the reader missed the interruption. In the other the reader
remembered it and the writer ignored it. Inspect the observation before the write. Different
inputs or control names alone cannot establish that the two mistakes were tested. Derive Java
observations from the actual resource, pending command or owner at the intervention.

Challenge one decision at a time in a disposable copy. Keep the expected result fixed.
Try omitting an obligation before the first step that consumes it, and try refusing legitimate
work. Record the first wrong effect and repeat the legal control after restoring the decision.
Use a bounded joint model when two owners can invalidate each other's assumptions.
For independent discovery, freeze the challenger's additional cases before revealing them.
Keep the original comparison separate from regressions added after disclosure.

Preserve effective properties and small distinguishing regressions in the ordinary harness.
Keep trial variants and logs outside the source tree. No library-wide mutation score or
additional CI gate follows from this work. See the [review procedure](../../tools/mail-execution/README.md#challenge-a-promise).

### 14. Preserve reproducible regression evidence

Keep small, readable, normalized JSON scenarios in source control. Preserve the guarantee, model and bounds, ordered inputs, participant identities, checkpoints, permitted histories and any cycle or stuttering information. Reject ambiguous or unsupported steps. Keep raw TLC output in temporary files or CI artifacts. Ordinary Java tests can replay the reviewed scenarios without running Python or TLC.

Protect each recoverable historical regression alongside examples of permitted behavior. Cover ownership transfers, terminal outcomes and competing events in each meaningful order. For example, a queue wake can arrive before or after a grant expires during a pool check. A pool signal alone has a different meaning. Exercise all reachable transitions where practical in small models and supplement larger models with targeted witnesses and reproducible generated schedules. Identify gaps explicitly. Regenerating coverage must preserve named regressions.

Require three independent checks in CI.

1. TLC checks safety and progress under the stated bounds and assumptions. Deliberately faulty variants must still produce their intended violations.
2. The current accepted models permit the reviewed scenario histories and still cover the intended cases. Compare meaning, allowing TLC to find a different witness. Review changes in the permitted behavior.
3. JUnit runs every applicable scenario against Java and reports the first disagreement, including the preceding events, expected alternatives and actual observation. Missing or empty selections fail verification.

Keep negative tests of the harness itself. Where practical, reintroduce a known faulty decision in an isolated build and require the corresponding Java scenario to fail for the intended reason and pass again with the correction. Keep deliberate faults out of the shipped implementation.

TLC retains responsibility for temporal properties such as eventual service under fair scheduling. Java can replay a finite prefix, repeat a cycle a bounded number of times or withhold an external response. Such checks can expose a dependency on an abandoned task. They cannot establish indefinite progress or turn a test timeout into an application guarantee.

### 15. Establish conformance before simplifying state

Before removing a safeguard, identify the promise it protects, the decision owner and a regression that can distinguish the faulty behavior. If the model cannot express the distinction, extend it first or document why the guarantee needs a JVM or provider test. Keep that evidence through the refactor.

Prefer one authoritative representation for each fact. Derive redundant values, remove obsolete decisions and make invalid combinations unrepresentable where practical. Two states can be merged only if their permitted future behavior also agrees. An empty outbox and a full pool both yield no job now, but only one should restart when a connection becomes available.

## Alternatives considered

| Alternative | Benefit | Cost that led to this decision |
| --- | --- | --- |
| Protect the next pool opening for an earlier claimant | Prevents repeated overtaking at a selected pool | Can leave a connection idle through a rate wait. Allowing a fixed number of newer claims first adds bookkeeping and can still leave the same idle period. |
| One state machine for the entire runtime | Can commit decisions across resources together while still running SMTP work concurrently | A single decision lock would order unrelated callers. Partitioning the lock by resource brings back the need to identify the owner of each transfer. |
| One hierarchy per Mailer or factory | Clear place to follow a send and order local shutdown | A borrowed executor can belong to another Mailer and a failover route can cross factories. Those owners still have to agree on admission and lifetime. |
| A supervisor above the operation, admission and routing | Can delegate local decisions and keep only the state needed for joint decisions | The operation already coordinates one send. For a shared place, the turn connects the parties and admission publishes availability. A supervisor relaying that decision adds a handoff. Giving it the count makes it the admission owner. |
| Fold routing into the send state machine | One place to follow a single email from admission to submission | Batch reselection and pinned open connections need selection independently of any one email. Embedding the search in each send would couple these paths to the individual send lifecycle. |
| Keep adding local states and regression cases | Small changes at each failure site | Two correct local decisions can still lose ownership during their handoff. A passing schedule says little about starvation. |
| Explore everything in Java | One language and familiar tooling | Checking recurring states and fairness would require maintaining a model checker. Reusing the production transitions as the specification can also repeat the same mistake. |
| Generate the runtime from the model | Less risk of translating a rule incorrectly | Binds implementation detail and effect handling to the abstraction used to challenge them. |
| Add a general state-machine framework to the library | Common vocabulary for local states and events | It would add a dependency and still leave the ownership of a grant or handoff for SJM to decide. |
| Give each Mailer an actor or share an event loop | A single ordering for incoming events | Adds scheduling, request queues and shutdown coordination to synchronous calls. A shared loop couples unrelated Mailers. |
| Share one listener budget across different handlers | One handle to pause and close several sources | Requires another scheduler and rules for independent empty queues, wakes and retirement within each registration. |
| Replay raw TLC states as Java implementation steps | Direct comparison of intermediate values | Couples tests to checker output, private state and the very representation a refactor should be free to remove. |
| Record current Java results as the expected outcomes | Easy to capture a large baseline | Preserves existing mistakes and loses the independent check against the agreed contract. |
| Depend exclusively on counterexamples from the model | Reproduces the modeled event orders precisely | A single modeled event can have several Java implementations. A worker startup error and an ordinary rejection can reach different exception handlers. |
| Restrict review to registered files and methods | Keeps the list short | A new caller or a change inside an unlisted helper can introduce a wait without changing any registered code. |
| Block changes to synchronization or cleanup syntax | Draws attention to visible lock and resource changes | Moving a permission check across an existing wait can leave those constructs unchanged. A harmless method extraction can change them. |
| Check worker startup only in a standalone model | Makes the initial ownership race easy to inspect | The separate checks can both pass while missing a stale worker acting on a cancelled retry with an earlier SMTP receipt. |

## Consequences

Different sends can progress independently while competing for the same resources. A maintainer can change the internal representation of a handoff while preserving its observable rules. The cost is having to specify and check both sides, including rejection, late replies and shutdown. A new class or enum earns its place only if it makes a decision clearer or prevents an invalid transition.

The application can still call `mailer.async().sendMail(email)`. A dispatcher can choose a signal or a grant and retire one source without affecting another. More of the coordination work moves into explicit transitions and the checks that accompany a change to a promise. Maintaining two independent descriptions costs effort. Keep a readable mapping from each guarantee to its model property and Java regression so a reviewer can see where they diverge.

The mapping from model events to Java observations becomes part of the test code under review. Trace replay covers the selected schedules. Keep the existing Java concurrency, lifecycle and provider tests for behavior outside those projections.

This decision amends [execution views](0015-execution-views-and-transport-pooling.md), [admission and shutdown](0016-bounded-async-admission-and-shutdown.md), [failover](0029-smtp-submission-failover.md), [retries](0030-safe-bounded-mail-send-retries.md) and [capacity listeners](0045-capacity-signals-for-pull-based-dispatch.md). It clarifies the [queue handoff](0044-durable-mail-queue-handoff.md) and supersedes the earlier invitations and multi-handler registration before their first release.
