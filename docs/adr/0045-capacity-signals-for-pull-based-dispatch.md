# ADR 0045: Capacity signals and admission reservations for pull-based mail dispatch

- Status: Accepted
- Decision date: 2026-12-12
- Amended: 2026-12-16 by [ADR 0047](0047-predictable-mail-execution.md). One callback per registration, no single-job advisory invitations, stronger retirement.
- Implementation: Implemented for 10.0.0, including the 16 December amendment.
- Target: 10.0.0
- Tracking: [#989](https://github.com/bbottema/simple-java-mail/issues/989)

## Context

An invoice dispatcher can prepare the next PDF while its SMTP connections are busy. A dispatcher that also sends password resets may prefer to leave jobs in the database longer, so it can choose the most urgent one when a connection becomes available. Both applications decide when to fetch work. They need different information to make that decision.

An interactive reporting service faces a similar decision for a single request. Before it renders a large PDF, it can reserve a place to send the report or tell the user to try again later. This use case needs only the public Mailer API. Document capacity checks, direct reservations and general notifications alongside ordinary asynchronous sending, with a separate walkthrough for dispatchers that pull jobs.

SJM already manages asynchronous admission and SMTP connections independently. Each Mailer using its built-in executor has its own workers and admission queue. With pooling enabled, each Mailer registers a pool for its Session. Mailers with the same cluster key can send through the cluster's member pools. [Execution views and pooling](0015-execution-views-and-transport-pooling.md) · [Bounded async admission](0016-bounded-async-admission-and-shutdown.md)

## Decision

### Expose capacity through a view on the running Mailer

Accepted on 13 December 2026. A dispatcher that already has a Mailer can call `mailer.capacity()` to find out when to take work. It gets the same `Mailer.Capacity` view each time. The view reads live availability and creates a fresh listener builder on each call to `listener()`. Obtaining the view starts no worker, opens no connection and creates no registration. The Mailer owns its resources and shutdown. [Shared Mailer views](0015-execution-views-and-transport-pooling.md)

Keep direct reservations on `mailer.async().sendReservation()` because they secure a place for one asynchronous send. Keep `mailer.getAsyncQueueSnapshot()` for diagnostics. A dispatcher can use the capacity view with an application queue, and a reporting service can use it without a queue or a configured factory at hand. The [Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html#section-when-to-claim) shows how the application combines these decisions with its worker.

### Observing capacity

Expose two independent signals. To follow both, create two registrations on the same Mailer. Applications can also check the conditions through `mailer.capacity().hasAsyncCapacity()` and `mailer.capacity().hasPoolCapacity()` before taking work.

| What the application learns | How it might use the signal |
| --- | --- |
| The initiating Mailer has capacity to admit another asynchronous send. | Start preparing the next invoice while earlier emails are using the SMTP connections. |
| At least one eligible pool in the current SMTP cluster can reuse an idle connection or begin opening one within its configured limit. | Choose the next job closer to submission, taking account of urgent mail that has arrived in the meantime. |

When an application subscribes to pool capacity and the pool already has room, issue an initial pool-capacity notification. This includes a pool that keeps zero connections warm and has room to open its first connection. The pool can determine this from its local state. A subsequent send that needs a new connection may still spend time connecting, negotiating TLS or authenticating, and setup can fail.

Use the same registration identity and current recovery permissions for checks, selection and reconsideration between batch emails. A busy member can give another eligible member in the same cluster a turn. Ordinary sends and initial acquisitions wait within their budgets when the cluster is full. A [batch returning to its preferred relay](0029-smtp-submission-failover.md#recovery-between-batch-emails) keeps its working connection if it finds no room at selection or loses the race to borrow. Only an eligible connection failure can move work to another stage. A strict policy must see a failure it cannot bypass, even if a different member has room. [Routing and ownership](0029-smtp-submission-failover.md#failure-modes-not-capacity-expansion)

A check never advances load balancing, claims a lease or takes a recovery turn. Follow configured destinations throughout the subscription so a failed inspection during a route change cannot strand work. Membership changes and recovery can wake a waiting caller. The application still owns claims, priority and settlement. [Optional modules](0006-optional-modules.md) · [Queue ownership](0044-durable-mail-queue-handoff.md)

### Admission follows the configured async queue

A result waiting behind a slow callback can still occupy a place after the executor removes a cancelled task. Use `getPendingCompletionCount()` to explain this pressure. [ADR 0016](0016-bounded-async-admission-and-shutdown.md#when-a-stopped-send-gives-back-its-place) defines when ordinary sends, direct reservations and automatic pulls can use that place again.

The built-in executor uses the same capacity for ordinary asynchronous sends, admission notifications, rechecks and reservations. With the unbounded default (`-1`), the Mailer can admit more waiting work while admission is open, even when every worker is busy. A capacity of `0` requires direct handoff to a worker. A positive capacity sets how many tasks can wait in addition to those already running.

With zero waiting places, admission requires worker capacity. A reservation can hold that capacity while the application prepares a job, even if an idle worker expires. The executor can start a new worker when needed. [Admission and worker availability](../concurrency/03-executor-admission.md)

### Automatic pulling requires a finite built-in queue

The Mailer can keep offering grants while jobs are available. With an unbounded queue, even one producer could move an entire outbox into memory. Both grant callbacks therefore require the built-in send executor with a finite queue. Validate this before activation at `register()` or `registerPaused()`. Explain that `withQueueCapacity(0)` permits direct handoff and a positive capacity bounds waiting sends.

General notifications through `onAsyncCapacity` and `onPoolCapacity`, capacity checks and directly acquired reservations remain available with an unbounded built-in queue. The application controls how many sends it starts in those cases. An application-supplied send executor owns its own admission policy as described in the [support matrix](#which-capacity-can-the-mailer-report).

### When to invite the next job

A newsletter dispatcher can use a general notification to decide how much to take. For one invoice at a time, request a grant before claiming a job. Choose the timing according to how much work can usefully overlap SMTP.

| Timing | General notification (`Runnable`) | One admission place (`Function<AdmissionGrant, PullResult>`) |
| --- | --- | --- |
| Prepare ahead while connections are busy | `onAsyncCapacity` signals room at the Mailer. | `onAdmissionGranted` lets Billing render one invoice with a place secured. |
| Choose closer to submission | `onPoolCapacity` signals room in an eligible pool, independently of admission. | `onAdmissionGrantedWhenPoolHasRoom` secures admission and rechecks the pool before the help desk claims a reply. |

The pool condition on grants was accepted on 14 December 2026. Reconsider both resources when either becomes available. A grant holds only admission. A destination's sending allowance still depends on the selected Mailer and the prepared envelope.

[ADR 0047](0047-predictable-mail-execution.md#4-offer-a-signal-or-a-place) removes the two earlier advisory invitations for single jobs. A dispatcher could repeatedly lose the last place after receiving an invitation. General notifications still support producers that want to prepare work without holding a place.

### First come, first served for admission

On the same Mailer, ordinary async sends waiting for admission and callers waiting to reserve a place share one FIFO order. As a place opens, the Mailer grants it to the earliest request it registered that is still waiting. A new send or reservation must respect earlier waiters even if it asks for an immediate answer. A capacity check or notification leaves the caller outside that order.

If two places return while one caller waits, that caller gets the first. Once its turn is recorded, announce any remaining capacity to listeners. They need a signal even if no further send completes.

Using a valid reservation admits its one send without a second wait for admission. FIFO governs the allocation of executor places. A caller may still be preparing its reserved email when another admitted send acquires a connection, submits or finishes first.

A listener gets a fair chance to offer work. Even a grant conditioned on pool capacity reserves only executor admission. Several senders can compete for the same connection and another sender can win successive openings. See [the pool progress rule](0047-predictable-mail-execution.md#progress-when-borrowing-a-connection).

Every operation scheduled on the built-in send executor respects places already granted, including simple batches, connection tests, probes and returning retries. During retry backoff the admitted send releases its worker and occupies a place in the existing bounded retry collection. When due, it competes for execution capacity under the executor's usual policy. The send keeps its original deadline, cancellation, receipt and shutdown obligations. If resumption fails, preserve the genuine refusal and the reason retrying stopped. [Retry ownership](0030-safe-bounded-mail-send-retries.md#keep-one-logical-operation-and-a-bounded-waiting-collection)

### Registering and waking the application dispatcher

`mailer.capacity().listener()` creates a fresh `CapacityListenerBuilder`. Choose exactly one callback and configure its parallelism, executor and optional grant expiry. Register each additional callback separately, even when they share an application executor. Each `register()` validates the complete choice before activation and returns its own `AutoCloseable` handle, a `CapacityRegistration`. [Public builder conventions](0031-public-api-and-internal-construction.md#use-builders-instead-of-telescoping-constructors)

Each registration has independent lifecycle controls.

| Method | When to use it |
| --- | --- |
| `wakeUp()` | An invoice arrived in a previously empty outbox. Ask SJM to check capacity and offer work to the listener again. |
| `pause()` | Billing is going offline for maintenance. Suspend new callbacks even if jobs and capacity are available. |
| `resume()` | Maintenance is complete. Allow callbacks again, subject to work availability and capacity. |
| `close()` | A campaign has ended. Stop new callbacks immediately and let active handlers finish. |
| `closeAsync()` | A tenant is changing credentials. Wait for entered handlers to finish and all unused grants to return. |

An explicit pause takes precedence over a queue wake-up, a capacity notification and a callback result. Only the application can lift that pause with `resume()`. Other registrations continue independently. Closing the Mailer retires them all.

Use `registerPaused()` when a callback needs its own handle or the application wants to publish a replacement before the first claim. Validate the same settings as `register()` and make the paused state visible from the first inspection. An event during setup can call `wakeUp()` without starting a callback. The first `resume()` checks current capacity and demand even if the outbox sent no events.

```java
var replies = customerMailer.capacity().listener()
    .onAdmissionGrantedWhenPoolHasRoom(desk::sendNextReply)
    .registerPaused();
var arrivals = outbox.onReplySaved(replies::wakeUp);
replies.resume();
```

If setup fails, close the paused registration. With immediate `register()`, the first callback can run before the application subscribes to outbox events. Call `wakeUp()` once after subscribing or publishing a replacement to cover a commit between the first empty read and publication. The application still owns atomic claims and recovery.

### Choosing how to pull work

General notifications can coalesce. Two registrations can see the same opening, and the dispatcher decides how many jobs to take. Returning an unused manual reservation is itself a capacity signal, even to the callback that requested it. Suppressing that signal could hide a real opening. Use a grant and return `WAIT_FOR_WORK` when an empty source should remain idle.

For a grant, SJM delivers one single-use reservation from the Mailer's FIFO admission order. SMTP connections remain available while the application prepares its email.

SJM owns a grant delivered to a callback. Only the thread running that callback may submit through it, and only during that invocation. SJM releases any still-unused place when the callback returns or throws, even when expiry is disabled. Using a saved grant later or using it from another thread fails before admission. A send that already consumed the grant continues under its `MailSubmission` handle, even if the callback subsequently throws.

### Reporting work availability

Each grant callback returns a `PullResult` describing what the handler learned on this turn.

| Result | What SJM does next |
| --- | --- |
| `CONTINUE` | Offer another turn when capacity and the registration's parallelism limit permit. The handler can return this after taking a job without querying the queue for a second one. |
| `WAIT_FOR_WORK` | Stop offering new turns to this handler until the application calls `wakeUp()`. Capacity returning alone cannot restart a handler that found its queue empty. |

For example, the invoice handler returns `WAIT_FOR_WORK` if it finds the outbox empty. If it submits an invoice and returns `CONTINUE`, the next turn can begin while SMTP is still processing the first invoice. The send handle carries that invoice's outcome. [Submission outcomes](0011-transport-neutral-submission-outcomes.md)

### When parallel callbacks disagree

For concurrent calls to the same grant handler, `WAIT_FOR_WORK` takes precedence over `CONTINUE` within one wake generation. Suppose four callbacks compete for three invoices. The fourth finds the outbox empty and returns `WAIT_FOR_WORK`. The other three can finish their invoices. Their `CONTINUE` results cannot restart pulling, even if they return last.

A newer `wakeUp()` takes precedence over results from callbacks that began before it. If an invoice arrives after a callback reads an empty outbox but before it returns `WAIT_FOR_WORK`, SJM acts on the wake-up when capacity permits. Only `resume()` can lift an administrative pause, and closure is permanent.

### Sharing turns between registrations

Offer one turn at a time in round-robin order across eligible registrations. Resume with the next registration when another opening arrives. A ready registration can take further turns up to its own parallelism limit. Skip paused, closed and dormant registrations. General notifications can still tell several listeners about the same opening.

Suppose Orders finds the only place occupied. If the place returns before the inspector reaches Billing, Orders keeps the next chance to use it. A visit with no room spends no turn. A paused or empty source can pass, and pool-only notifications continue independently. This gives Orders no reservation or priority over a sender already waiting for admission.

If the listener ahead of Orders retires while the Mailer is full, Orders keeps its turn. A replacement joins at the
back. When several registrations rely on a recovery deadline, a new inspection must preserve a refresh that has
already fallen due. A targeted resume alone cannot wake a sibling that found its outbox empty.

Suppose Billing hands an invoice task to an executor that takes a minute to start it. Orders can take a turn immediately. Billing joins the FIFO for a place when its task starts, alongside any waiting sends and reservations. [Fairness](0047-predictable-mail-execution.md#7-rotate-offers-and-allocate-places-in-arrival-order) covers offers while opportunities recur and workers progress. It gives no ordering guarantee for callback execution, job claims, SMTP calls or their completion.

#### When one outbox checks the pool and another can prepare ahead

**Accepted 24 December 2026.** Orders waits for room in an eligible SMTP pool. Bulk can start with an admission
place alone. If every shared inspection runs while Bulk is sending, Orders can miss every opening, even when both
resources return between sends.

After a completed inspection finds the eligible pools busy, a new pool signal lets the dispatcher check their
published room on Orders’ turn. A signal alone cannot qualify Orders. The callback task joins the usual FIFO
when it runs. It must still check the current route after receiving a place, before the application can take a job.
If another sender has taken the opening, return the place and keep demand active.

This makes it possible to give Orders a turn without waiting for another shared lookup. Bulk can continue during
a stalled inspection. Neither queue owns a future connection or a particular share of the mail stream.
[Offer and admission rules](0047-predictable-mail-execution.md#7-rotate-offers-and-allocate-places-in-arrival-order)

### Where callbacks run

The Mailer shares a bounded set of callback workers. Keep handoff and callback execution outside admission and pool locks. An application can supply a separate executor that stays available, runs accepted tasks and throws on rejection. A direct executor occupies a callback worker until it returns. A silent discard or an application-created circular wait can prevent progress. [Borrowed executors](0047-predictable-mail-execution.md#8-support-borrowed-executors-under-explicit-conditions)

Keep the built-in send executor separate from these callbacks. A grant task could otherwise wait for the worker it occupies. Reject that executor at registration, or retire the registration if a wrapper conceals it until execution. The application owns its executors. [Dispatch and isolation](../concurrency/15-capacity-listeners.md#sharing-turns-across-registrations)

### Callback parallelism within a registration

Default to one callback at a time. An application preparing expensive invoices can opt into `withParallelism(4)` if it can safely claim four jobs at once. Count handed-off and running tasks together. A pause withdraws queued tasks from entry. Until they run or are rejected they still count against the limit if the listener resumes. Permanent closure can detach them because the registration cannot resume. An admitted send can continue independently when the callback returns.

Offer one job per available admission place within the registration, accounting for outstanding requests. A pool opening can qualify several turns because the application takes no lease during preparation. A slow or failed shared pool lookup leaves admission-only handlers eligible. [Invocation lifetime](../concurrency/15-capacity-listeners.md#one-owner-for-grants-and-entry)

### What permits another grant

| What happened | What permits another turn |
| --- | --- |
| The executor rejected a handoff. | A relevant capacity signal, a resume after a pause or an application wake. |
| A pool check failed before the outbox was read. | A pool change, a resume after a pause or an application wake. Returning an admission place alone cannot restart it. |
| The outbox was empty, the grant handler threw, or its grant expired before entry with room available. | An application wake. A sibling returning `CONTINUE` cannot restart it. |

Resuming rechecks this registration alone. It does not announce a change to the pool or to other registrations. The strongest outstanding reason to wait wins, regardless of completion order. Preserve a newer wake during a check or callback. Release unused places and retire failed offers before reporting errors. An admitted send keeps its own result even if the handler subsequently throws. [Demand transitions](../concurrency/15-capacity-listeners.md#what-can-wake-a-handler)

### When a callback gets its grant

The callback task joins FIFO when it runs. Assign the place to that specific invocation in the same decision that grants it. A concurrent close can then withdraw a pending request or return an unused place before entry. For `onAdmissionGrantedWhenPoolHasRoom`, recheck the pool before entering the handler. If the pool filled up, release the place and keep demand active, even if expiry occurred during the check. Otherwise an expired grant skips the handler and requires an application wake. This prevents a short expiry from spinning on its own capacity signal.

### Reserving admission

Any application caller can obtain a `SendReservationBuilder` through `mailer.async().sendReservation()`, independently of listener registration. Call `reserveIfAvailable()` to acquire a place immediately or `waitUpTo(Duration)` to allow a bounded wait. Both return an `Optional<SendReservation>`. An empty result means capacity was unavailable within the requested wait. A successful result already holds one admission place. Checking `mailer.capacity().hasAsyncCapacity()` alone leaves that place available to other callers.

For a job runner that already schedules its own turns, `reserveIfPoolHasRoom()` makes the same immediate admission request conditional on an eligible SMTP pool having room. Check the pool before requesting a place and again after obtaining it. Return an empty result if capacity is unavailable or the place expires during the check. Release any unused place on a failed check. This works with a bounded or unbounded built-in queue and requires pooled SMTP. It starts no listener, claims no connection and consumes no sending allowance.

The caller owns a directly acquired `SendReservation`, which extends `AdmissionGrant` and `AutoCloseable`. Both kinds of grant expose `sendMail(Email)` and return the same [individual submission handle](0012-terminal-send-observation.md) as an ordinary asynchronous send. The direct caller can use try-with-resources to release an unused place if there is nothing to send or preparation fails.

The reservation leaves SMTP connections and [sending allowance](0027-factory-scoped-sending-limits.md) available during preparation. A dispatcher that discovers the route during composition can still reserve before signing or archiving, as in [Polar Meridian](../../simplejavamail.org/src/case-studies/polar-meridian.md#leave-most-of-the-queue-in-the-database).

### Which capacity can the Mailer report?

Ownership of the **send executor** determines who controls async admission. The optional batch module determines whether an SMTP pool exists. This table describes the available resources. For automatic pulls, also apply the [finite queue requirement](#automatic-pulling-requires-a-finite-built-in-queue).

| Send executor and transport | Async admission signal, recheck and FIFO reservation | SMTP pool signal and recheck | Automatic pulls |
| --- | --- | --- | --- |
| Built-in executor, direct SMTP | Supported | Unavailable | Admission grant with a finite queue |
| Built-in executor, pooled SMTP | Supported | Supported | Either grant with a finite queue |
| Application-supplied executor, direct SMTP | Application controls admission | Unavailable | Unavailable |
| Application-supplied executor, pooled SMTP | Application controls admission | Supported | Unavailable |

A supplied `ExecutorService` can accept work from other clients and apply its own rejection policy. When a caller asks SJM for admission support in that configuration, make the limitation explicit before the caller claims a job. The application can use the built-in executor for reservations or manage admission through its executor and submit prepared emails through the ordinary async API. On a temporarily full built-in executor, a waiting caller can proceed when capacity returns. [Executor ownership](0016-bounded-async-admission-and-shutdown.md#decision) · [Transport ownership](0015-execution-views-and-transport-pooling.md#decision)

### How callers distinguish failures

Reject incompatible registration settings with `IllegalArgumentException` and explain which setting would make the registration usable. Use `IllegalStateException` for registering after closure, requesting a capacity check the Mailer cannot provide, using a reservation twice, or using a callback grant from another thread or outside its scope.

An ordinary shortage of places during a direct reservation request yields an empty result. If the Mailer closes while a caller is waiting, the caller receives a `MailSendRejectedException` directly. Attempting to send through an expired grant or a reservation revoked by shutdown produces a `MailSendRejectedException` through the usual async completion and observer path, with distinct reasons for expiry and shutdown. Rejection precedes SMTP work. [Admission and shutdown](0016-bounded-async-admission-and-shutdown.md#decision)

### Expiry of an unused reservation

Automatic expiry is off by default. A direct caller can bound the wait for a place with `waitUpTo(...)`. Once SJM grants the place, any configured `withExpiry(...)` or `withGrantExpiry(...)` limits how long the application can hold it unused, including time spent rendering a PDF. Capacity checks and notifications start neither clock.

An individual send first generates its observation ID and creates any per-send handlers. Expiry still applies during these hooks. The send deadline starts after them, before admission. Consumption ends the expiry clock. Whichever transition wins returns or transfers the place once. Null input fails immediately without spending the place. [Timing](../concurrency/04-stop-and-deadline-control.md#time-before-a-send)

### Closing one listener registration

Both close methods prevent new entry immediately. Withdraw pending requests and release their grants. A running handler may still use its grant subject to expiry and Mailer shutdown. A handler can request closure but cannot wait for itself.

[Completed retirement](0047-predictable-mail-execution.md#9-make-completed-retirement-meaningful) means every entered callback has returned or thrown and the registration holds no unused place. This includes a place acquired before the handler could enter. A task left in an application executor cannot enter or hold a place, and `closeAsync()` need not wait for it to run. The returned future is detached. Cancelling it cannot affect another caller or reopen the registration. Sends that consumed their grants have their own completion handles.

A dispatcher can retire the registration, drain the Mailer, then finish writing results before closing storage. That last step belongs to the application. [Queue ownership](0044-durable-mail-queue-handoff.md) · [Retirement](../concurrency/15-capacity-listeners.md#retiring-one-registration)

### Closing the Mailer

When graceful shutdown begins through `close()` or `closeAsync()`, the Mailer closes admission, revokes every unused reservation and wakes dispatchers waiting for a place. A dispatcher waiting at that point, requesting a place after closure, or trying to use a revoked reservation learns that the Mailer has closed admission. It can distinguish closure from a temporary shortage of capacity or an expired wait.

An ordinary asynchronous send still waiting for its first admission place is rejected along with waiting reservations. A parked retry already belongs to an admitted send and retains its right to resume during draining.

If a dispatcher uses its reservation just as shutdown starts, exactly one outcome applies. If the Mailer admits the send first, shutdown drains it through the ordinary send lifecycle, even if it is still queued. If closure wins, the attempt stops before submission and the dispatcher retains responsibility for any job it claimed. Outstanding reservations are revoked even when expiry is disabled, so a dispatcher still reading its queue cannot hold shutdown open. [Bounded admission and graceful shutdown](0016-bounded-async-admission-and-shutdown.md)

## Alternatives considered

**Put the checks and listener builder directly on Mailer.** Direct calls save one step. Grouping them gives occasional senders one entry point and lets dispatcher authors discover the checks and listener together.

**Group everything under pooling or integration.** A pool view would hide admission checks from applications sending directly over SMTP. The factory's `mail.integration()` binds producers and workers, including conversions that use factory settings. Capacity depends on a particular running Mailer. Requiring the factory as well would complicate use in applications that only receive a Mailer. [Queue hand-off](0044-durable-mail-queue-handoff.md)

**Require both resources for every automatic pull.** Suppose a connection will free up in five seconds and rendering an invoice takes three. An application with room at the Mailer can prepare now and have the email ready when the connection returns. A dispatcher prioritizing password resets can instead wait for both resources and choose the most urgent job then. A single combined rule would take away the first choice. Neither capacity signal starts a send deadline.

**Reserve manually after a pool notification.** This remains useful for callers that manage their own reservations. A dispatcher that always needs a place would have to handle losing it between the notification and the reservation, recheck the pool and release the place on every exit. The combined grant lets the Mailer handle those races while the dispatcher decides which job to take.

**One listener interface with optional methods.** Empty defaults let an application implement a subset of callbacks, but a separate switch for admission grants could request a reservation while the grant method still does nothing. Supplying the handler directly makes the request and its recipient explicit in one call.

**Registration overloads.** Separate methods for each callback style are easy to find, but each style can also need an executor, a parallelism limit or other options. A fluent builder names the choices at the call site and lets the API grow without multiplying overloads.

**Using the registration for every empty queue.** A handler could call `pause()` when it runs out of work, but then a new invoice and the end of maintenance would both need to lift the same pause. Keeping those decisions separate lets the application suspend processing safely while jobs continue to arrive.

**Returning a Boolean.** A reader would have to look up what `return false` means after an attempt to claim a job. `PullResult.WAIT_FOR_WORK` expresses that outcome at the return site. The enum represents the result of a single invocation. The registration exposes each lifecycle action as a directly discoverable method.

**Registering listeners while building the Mailer.** The Mailer builder could assign an identifier or accept one from the application, and the application could later wake the listener by that identifier. Runtime registration lets each dispatcher attach when it starts and detach when it stops, even if the Mailer has been running for some time. The returned handle identifies the registration and gives its owner direct control over that lifetime.

## Consequences

Requiring a finite queue for automatic pulls bounds the number of tasks waiting in the Mailer's executor. Even one callback at a time can schedule sends faster than the relay accepts them. A pool can still appear available while earlier sends are waiting for a worker or for sending allowance, before they claim a connection. Applications choose the size of each job and how much work they take in a general notification. [Sending limits and acquisition](../concurrency/09-sending-limits.md)

Receiving either signal leaves capacity available to other senders. A newsletter producer can act on the notification alone. If preparing a signed invoice is expensive, its dispatcher can obtain a reservation first. A slow dispatcher then occupies one admission place for as long as it holds the reservation.

Two long-lived Mailers are an existing alternative when workloads need dedicated capacity. Bulk mail and login codes can have separate executors and separate cluster keys so bulk work cannot occupy the login-code workers or borrow their connections. Spare capacity in one pool may then sit idle while the other is busy. When both use the same relay, their combined pool sizes still need to fit its connection limit. Producers sharing one Mailer can reserve a place for an individual job while using the same workers and connections. [Workload field guide: login codes behind a newsletter](../../simplejavamail.org/src/guides/email-workloads.md#login-codes-behind-a-newsletter)
