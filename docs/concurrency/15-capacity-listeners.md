# Capacity listeners and pull-based dispatch

An invoice worker can leave a job in the outbox until it has permission to prepare one email. The application still claims the job and decides how to settle it. [ADR 0045](../adr/0045-capacity-signals-for-pull-based-dispatch.md) defines the contract. The [admission gate](03-executor-admission.md#requests-and-reserved-places) grants a place. The [connection pool](06-pool-claims-and-leases.md#where-this-fits) separately grants a lease if the send needs one.

## Follow one callback

A [job preparer](../../modules/core-module/src/main/java/org/simplejavamail/api/integration/MailJobPreparer.java) runs on the thread that calls `prepare(job)`. In a grant callback, `grant.sendMail(preparer.prepare(job))` consumes the place only after preparation succeeds. If preparation throws, the callback still returns its unused place on exit. The application owns the claimed job in both cases. Calling a synchronous worker here would start a separate send and leave the grant unused.

The [capacity view](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/Mailer.java) is safe to keep. Each call to `mailer.capacity().hasAsyncCapacity()` reads the Mailer's admission state. Each call to `hasPoolCapacity()` inspects the eligible route at that moment. Calling `listener()` creates a fresh builder. Choose `register()` for an immediate check or `registerPaused()` to connect the outbox before the first check.

| Owner | Responsibility |
| --- | --- |
| [MailerImpl.CapacityView](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) | Shares the Mailer's admission and pool state. A direct request for a place goes through `mailer.async().sendReservation()`. |
| [CapacityDispatcher](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityDispatcher.java) | Rotates offers and shares a bounded set of workers. A worker hands off to the callback executor or invokes the task itself. |
| [CapacityRegistrationImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityRegistrationImpl.java) | One listener’s lifetime, coalesced signals, demand, parallelism and outstanding invocations. |
| [CapacityInvocation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityInvocation.java) | One scheduled task, its wait and grant, entry into the handler, withdrawal and release. The capacity decision lock protects entry and ownership of the grant. |
| [CapacityHandler](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityHandler.java) | Callback type, required resources and demand. A relevant signal or a resume can revive a rejected handoff. Only a queue wake-up revives an empty outbox. |
| [PoolCapacityWatch](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/PoolCapacityWatch.java) | Follow membership and recovery changes for interested registrations. The dispatcher detaches the watch when the last pool listener leaves. A send waiting for selection owns a separate, temporary watch. |
| [PoolCapacity](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/PoolCapacity.java) | Inspect member eligibility without advancing the balancer, opening a connection or taking recheck ownership. |
| [SendReservationBuilderImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendReservationBuilderImpl.java) | Direct reservations belong to their caller. Handler grants are confined to the current callback thread and invocation. |

## One owner for grants and entry

A listener receives either a coalesced notification or one admission grant at a time per available callback slot. A general notification can describe the Mailer or the pool independently. A grant always needs built-in admission. It can also require the pool to have room. Neither holds a connection.

Each registration takes one of the four callback modes in `CapacityHandler.Mode`. It keeps its mode when it drops the callback, so closing the last pool listener can still detach the pool watch.

| Callback | Requires admission room | Checks pool room | Holds one place on entry |
| --- | --- | --- | --- |
| `onAsyncCapacity` | Yes | No | No |
| `onPoolCapacity` | No | Yes | No |
| `onAdmissionGranted` | Yes | No | Yes |
| `onAdmissionGrantedWhenPoolHasRoom` | Yes | Before the offer and again after the grant | Yes |

The dispatcher chooses its decision lock once. With the built-in executor, the admission gate protects every registration, its offers and its places. A task waiting on an application executor counts toward the listener’s parallelism limit without joining FIFO. When a grant task starts, it joins FIFO. The gate can then grant a place and identify the owning invocation in one decision. [ADR 0047](../adr/0047-predictable-mail-execution.md#handoffs-between-owners) explains why there can be no separate acknowledgement. With a borrowed send executor, only pool notifications are available and the dispatcher uses its own lock.

```mermaid
stateDiagram-v2
    [*] --> ACTIVE: register
    [*] --> PAUSED: registerPaused
    ACTIVE --> PAUSED: pause and withdraw pending calls
    PAUSED --> ACTIVE: resume and recheck
    ACTIVE --> CLOSED: registration or Mailer closes
    PAUSED --> CLOSED: registration or Mailer closes
    CLOSED --> [*]: last entered handler and grant cleanup finished
```

```mermaid
stateDiagram-v2
    [*] --> SCHEDULED: demand, room and parallelism
    SCHEDULED --> WAITING_FOR_PLACE: grant task runs and joins FIFO
    SCHEDULED --> CHECKING: notification task runs
    WAITING_FOR_PLACE --> CHECKING: assign place and owner together
    CHECKING --> RUNNING: eligible at entry
    SCHEDULED --> WITHDRAWN: pause or empty sibling
    WAITING_FOR_PLACE --> WITHDRAWN: withdraw request
    CHECKING --> WITHDRAWN: release unused place
    WITHDRAWN --> FINISHED: detached or drained
    SCHEDULED --> FINISHED: rejected or closed
    WAITING_FOR_PLACE --> FINISHED: interrupted or closed
    CHECKING --> FINISHED: pool full, lookup failed, expired or closed
    RUNNING --> FINISHED: callback returns or throws
    FINISHED --> [*]
```

The registration owns its handler under the decision lock. An invocation captures the handler after checking that its turn can start. Closing the registration detaches unstarted turns and drops the registration's reference. An entered invocation can finish with the handler it already captured.

An application executor may run a task inline and throw afterward. Only a rejection before the task starts can retire its offer. After entry the handler owns its turn until it exits. Its grant can still expire or be revoked by Mailer shutdown. A successful `grant.sendMail` transfers the place to a send.

## What can wake a handler

```mermaid
stateDiagram-v2
    [*] --> READY
    READY --> WAITING_FOR_SIGNAL: notification offered or task rejected
    READY --> WAITING_FOR_POOL: final lookup failed
    WAITING_FOR_SIGNAL --> WAITING_FOR_POOL: sibling final lookup failed
    READY --> WAITING_FOR_WORK: empty read, handler failure or expired grant
    WAITING_FOR_SIGNAL --> READY: capacity change, resume or wake
    WAITING_FOR_POOL --> READY: pool change, resume or wake
    WAITING_FOR_POOL --> WAITING_FOR_WORK: sibling found no work
    WAITING_FOR_SIGNAL --> WAITING_FOR_WORK: sibling found no work
    WAITING_FOR_WORK --> READY: application wake
```

The event table in `CapacityHandler.Demand.after` owns demand under the capacity decision lock. Apply only relevant resource changes. The table shows which waiting reason survives when events overlap.

| Current demand | Admission opens | Pool changes or listener resumes | Task rejected | Final pool check fails |
| --- | --- | --- | --- | --- |
| Ready | Ready | Ready | Signal | Pool |
| Signal | Ready | Ready | Signal | Pool |
| Pool | Pool | Ready | Pool | Pool |
| Work | Work | Work | Work | Work |

Resuming a paused registration rechecks its resources. It leaves the application wake generation alone, so an entered sibling can still report an empty outbox. An application wake always sets ready. An empty read, a throwing grant handler or expiry with room available requires a new wake unless one already arrived. A successful continuation leaves demand alone.

General notifications consume a signal. Returning a manual reservation inside `onAsyncCapacity` can wake that same handler. An outbox reader can instead return `WAIT_FOR_WORK` before giving a grant back. Only `wakeUp()` after committing a job clears that wait.

A pool lookup can fail **before** the reader sees the outbox. `CapacityRegistrationImpl.settle` applies the callback result, withdraws unstarted siblings when needed, returns any unused grant and releases the callback slot under one lock. For a failed pool read it compares both the invocation's wake generation and the last pool change seen by the inspector. A newer signal still earns a turn. Otherwise the handler waits for a pool change, a resume after pause or an application wake. Returning its own admission place cannot spin on the same error. A sibling that actually found no work keeps its stronger wait. `CapacityInvocation.run` issues the warning after returning the grant and retiring the invocation, so even a synchronous log appender sees the released place.

The inspector subtracts outstanding grant tasks that still need a place from the openings it can offer that source. As soon as a task wins admission, its place counts only in the gate. If two places are free and Billing gets one, the inspector can see the other immediately.

For `onAdmissionGrantedWhenPoolHasRoom` the second pool check runs after the grant, outside the decision lock. The callback may own the last admission place itself. If the pool filled up, keep demand active even if the grant expired while the check was running. If the pool still has room and the grant expired, park until a new wake. Returning that expired place must not start a loop.

| Event | Guard and winner | Acting thread |
| --- | --- | --- |
| Registration or application wake | Advance demand generation, clear empty results and request a recheck. A pause stays in force. | Application |
| Capacity changes | Record the change and rotate through ready registrations. A pool lookup can proceed while another worker continues offering turns. | Producer signals, dispatcher inspects |
| Pool filled while a grant waited | Release the place without reading the outbox. The pool check takes no lease and advances no selection strategy. | Callback worker or borrowed executor |
| Final check threw before entry | The failed check can replace a sibling’s rejection wait, but never an empty read or a newer wake. Return any grant and retire this invocation before logging. Another registration can continue. | Callback worker or borrowed executor |
| Invocation enters | Transition from checking to running under the capacity decision lock. Withdrawal or a visible Mailer shutdown prevents entry, even for notifications waiting on application executors. | Callback worker or borrowed executor |
| Grant expired before entry with pool condition met or absent | Skip the callback. Report the expiry once and park its handler until a newer wake. A capacity signal from expiry cannot create a busy loop. | Callback worker or borrowed executor |
| Handler reports empty or throws | Retire access to the grant and latch the wait before returning any unused place. Withdraw pending siblings. Running siblings can finish. Release the callback slot before logging a failure so a synchronous appender can close the registration. | Callback thread |
| Older continuation returns | Release its parallelism count. It cannot clear a newer wait. | Callback thread |
| Registration closes | Retire pending tasks and subscriptions. Already entered callbacks may finish with their grants. | Any thread, including the callback |
| Mailer closes | Revoke all unused grants, wake waiters and retire registrations. Drain admitted sends separately. | Mailer shutdown initiator |

## Sharing turns across registrations

Each Mailer starts callback workers on demand, reuses up to ten at a time and lets idle workers expire. The pool has room for one pending inspection. A capacity signal records a change and posts that inspection only when nobody already owns it. An opening advances `MailSendAdmission.openingSequence()` under the admission lock. The signal that schedules an inspection can arrive later. Each registration combines new openings with its own pool and callback signals. No producer walks the listener list while holding admission. The first registration subscribes to admission openings and the last removal detaches that subscription. Ordinary sends then leave idle callback workers free to retire.

The inspector counts workers occupied by pool checks, executor handoffs and callbacks. Before posting the next inspection it allows one more worker than that count, up to ten. A fixed core size of ten would let `ThreadPoolExecutor` start another worker for each serial check even with idle workers available. One quiet reader can now share two workers with its inspector.

One inspector rotates the next registration and decides whether to offer a turn under the same short lock. It releases that lock between registrations. It checks up to one round of registrations for a ready handler, skipping paused, closed and empty demand. A successful offer passes inspection to the next worker before it invokes the callback or calls the application's executor. Demand stays in the registrations while every worker is occupied.

The dispatcher keeps admission order separate from the scan through all listeners. Each visit to an admission listener
consults the next entry in that order. When there is room it moves that entry to the back, even if the source passes.
While the gate is full the order stays put. The scan can keep delivering independent pool notifications.

Suppose Billing holds the only place. A temporary listener and then Orders are next. The inspector passes both while
the gate is full. If the temporary listener leaves, Orders is still first for the next opening. Its replacement joins
at the back. This gives Orders the next chance to request a place. A waiting sender already in the admission FIFO
keeps its priority.

[DispatchAdmissionJoin](../../tools/mail-execution/DispatchAdmissionJoin.tla) checks recurring offers and actual admissions under fair scheduling. `DispatchAdmissionJoinTest` returns the place before, between and after visits. The finite replays check which source gets the next offer. They do not prove eventual service.

Suppose Billing wakes just after the inspector checks Billing and Orders. The inspector still looks busy, so Billing leaves the request with it. If the inspector went idle unconditionally, that invoice could wait forever. A single atomic state decides who must schedule the next pass.

| State | What happens next |
| --- | --- |
| `IDLE` | The first request changes the state to `REQUESTED` and posts one inspection. |
| `REQUESTED` | A pass is owed. Further requests share it. The worker changes the state to `INSPECTING` before reading the registrations. |
| `INSPECTING` | A request changes the state back to `REQUESTED`. An empty pass can return to `IDLE` only if the state is still `INSPECTING`. Otherwise the inspector schedules another pass. A useful offer always hands off another pass while the dispatcher is open. |

The [inspection model](../../tools/mail-execution/Inspection.tla) checks this handoff separately from callback execution. [InspectionHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/InspectionHandoffTest.java) counts queued inspections and records the actual callback for wakes before a pass, just after the last read and after it goes idle.

A registration can use spare parallelism on its next turn. Work handed to an application executor still counts against that registration. An executor that runs the callback inline occupies the SJM worker until it returns. Round robin applies to offers. The order of job claims and SMTP submissions depends on execution and admission.

```mermaid
sequenceDiagram
    participant D as Dispatcher
    participant B as Billing executor
    participant O as Orders
    participant A as Admission
    D->>B: Offer one invoice task
    Note over B: Task waits to start
    D->>O: Offer one confirmation task
    O->>A: Request a place
    A-->>O: Grant the available place
    B->>A: Join FIFO when the task runs
    Note over B,A: Wait for an opening in arrival order
```

## Sharing a pool check

Billing needs an SMTP pool opening. Orders only needs a place on the Mailer. A pool snapshot can take time during a membership change, so the dispatcher passes the next turn to a worker **before** reading the route. Otherwise one slow lookup could stop orders and every other outbox on the same Mailer.

```mermaid
sequenceDiagram
    participant B as Billing
    participant D as Dispatcher
    participant P as Pool check
    participant O as Orders
    B->>D: Request pool capacity
    D->>P: Start one shared check
    par Pool worker
        P->>P: Inspect route and follow changes
    and Another callback worker
        D->>O: Offer admission without waiting for pool
    end
    P-->>D: Publish answer if still subscribed
    D-->>B: Recheck demand before offering a turn
```

Only a handler with demand and the necessary admission room can request a check. A general pool notification needs no admission place. Registrations can share a pending check. Once it starts, another registration can request a fresh check. A failed or unavailable lookup leaves independent admission work eligible.

The shared lookup occupies a dispatcher worker. The final recheck runs in the offered task and counts against its registration’s parallelism limit. With one slot, a blocked final check delays further turns for that source. Separate registrations have independent limits. A supplied executor must run accepted tasks or throw on rejection. Silently dropping a task leaves its slot occupied until the registration closes.

Suppose another invoice arrives during every pool lookup. A registration remembers a wake or pool change during its check. After a busy answer, a pool signal can qualify a grant using published room. Otherwise a newer signal earns a fresh check. If the answer is positive, the inspector can offer a turn immediately, even while invoices keep arriving. A pool notification leaves the recheck to the caller. A pool grant checks again after it acquires a place. Pausing or closing discards the registration's pending answer.

The capacity decision lock protects the watch identity, pending and running checks, and registration deque. The lookup runs after unlocking. Its worker publishes the result and releases the inspection slot before logging any problem. A retiring watch loses authority to publish before it detaches. If every worker is blocked in external code, further offers still need a worker to return.

### When the pool returns before the next inspection

Orders wants to take a job only when the SMTP pool also has room. Bulk prepares ahead. On a Mailer with one
worker and one connection, Bulk can start sending before every shared inspection. Even if every inspection
finishes, Orders could keep seeing a busy pool.

While a pool-conditioned grant listener exists, the watch remembers the eligible registrations of the busy
route. The inspection worker looks up each member by its original Session and checks its registration identity.
This takes no lease and leaves the balancing strategy untouched. A later positive inspection by a notification
listener keeps matching registrations available until the Mailer has room too.

When a pool change reaches Orders, the dispatcher checks the capacity published by those registrations on
Orders’ turn. A full pool, an unrelated signal alone or an application wake alone cannot supply that evidence.
The check uses no registry or recovery lock under admission. If the observation cannot qualify the offer, the
dispatcher requests another inspection and independent listeners can still take turns.

The offer holds no place. The task joins FIFO when it runs, then checks the live route with the place in hand.
After a lost opening the task returns its place without reading the outbox. Recovery changes, a failed lookup
and the last grant listener leaving invalidate the shared evidence. An inspection already in flight cannot
restore the previous generation. General notifications and one-off capacity queries still use their ordinary
checks. See [ADR 0047](../adr/0047-predictable-mail-execution.md#published-room-on-a-listeners-turn).

[MixedListeners](../../tools/mail-execution/MixedListeners.tla) checks recurring turns, a permanently busy pool,
and a stalled shared inspection. [MixedListenerReplayTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MixedListenerReplayTest.java)
replays publication on either side of connection return and loss of eligibility before entry.
[MixedListenerProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MixedListenerProgressTest.java)
drives repeated SMTP sends. [PublishedPoolRoomTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PublishedPoolRoomTest.java)
covers sibling inspections, a replacement, failure, pause, recovery and a stalled read.

### When another listener replaces a due alarm

Billing and Orders share one watch. Billing finds the primary temporarily unavailable. When Orders resumes, the
deadline has passed but the timer worker has yet to run. The new lookup can already see room. Cancelling the old
alarm without telling Billing would leave Billing asleep indefinitely.

The timer and its replacement compete to publish the refresh once. If replacement wins, the watch checks the
original deadline on the recovery clock and publishes any due refresh. A later deadline keeps its own alarm.
Retiring the watch invalidates outstanding work. Only a real change or an elapsed deadline can wake other pool
listeners in this example. An empty outbox still waits for the application.

[ListenerContinuityTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ListenerContinuityTest.java)
replays both orders of timer delivery and resume, and active and paused replacement.
[ListenerProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ListenerProgressTest.java)
also checks an independent pool notification during saturation, delayed alarms, and the empty outbox. [ListenerAlarm](../../tools/mail-execution/ListenerAlarm.tla) checks the due refresh.
[ListenerRotation](../../tools/mail-execution/ListenerRotation.tla) checks recurring turns while membership changes.

## Retiring one registration

The watch takes both route snapshots outside its monitor. The second snapshot closes the gap between looking for room and subscribing to changes. Closing the last pool registration detaches the shared subscriptions and cancels the alarm. The inspector checks for closure again before using the snapshot or scheduling another alarm.

Before its first snapshot, the watch subscribes to the configured clusters and recovery owners using their stable identities. Keep those subscriptions until the last pool listener leaves. Suppose the primary was healthy and now fails. Even if the first read of the other cluster fails, its next opening can wake the dispatcher. Keep the primary’s observed eligibility alarm too. Additional member subscriptions follow the current route and detach when absent. A waiting selector uses its own recovery watch because upstream selection already follows room and membership.

Both close methods prevent new entry under the capacity decision lock. Pending tasks detach their owners, including tasks on an application executor that may never run. Withdraw requests still waiting in FIFO and release places held during pool checks. Withdrawing a task that won admission also gives back its place, even while the worker is still scheduling the expiry alarm. A late alarm is cancelled after its owner checks that same place.

Keep the `RUNNING` invocations until their runners finish. An executor throwing after starting a task has no authority to retire that runner. Each runner releases any unused grant before it leaves the set. The last exit completes the private retirement future outside the monitor. Each `closeAsync()` caller gets a fresh view, even after an earlier `close()`.

A handler may close its registration but must return before its own retirement can complete. Never wait while holding a lock that a handler needs. [Mailer shutdown](02-mailer-lifecycle.md#retiring-an-outbox-before-closing-the-mailer) still revokes unused places and drains admitted operations independently. Database writes belong to the application.

## Race: the outbox changes during an empty read

A separate race can occur at startup. The first empty read can finish before the application has connected its queue to the listener. With `registerPaused()`, the inspector sees a paused registration from publication onward. Connect the subscription and call `resume()` once. That initial check covers existing work and any wakes received during setup. With immediate `register()`, subscribe to committed work and then call `registration.wakeUp()` once.

The same ordering matters inside the Mailer. An inspector for a retired listener can still be active when the first new registration arrives. Install the admission opening callback before adding that registration to the rotation. An opening before subscription is covered by the initial check. Every later opening advances the generation seen by inspectors.

Remove any subscription that still targets a retired handle. A stable application route can instead forward wakes to its current registration. After an ambiguous database commit, RelayDesk can wake an existing `READY` row for that tenant without creating a new attempt. A separate recovery wake lets the route check again after a database outage. Only the guarded claim query changes a job to `SENDING`.

```mermaid
sequenceDiagram
    participant A as Callback A
    participant R as Registration
    participant B as Callback B
    participant Q as Outbox
    R->>A: Start generation 7
    R->>B: Start generation 7
    A->>Q: Read empty queue
    Q->>R: New invoice calls wakeUp
    R->>R: Advance to generation 8
    A-->>R: WAIT_FOR_WORK for generation 7
    B-->>R: CONTINUE for generation 7
    R->>R: Keep generation 8 ready
```

Without the newer wake, A's empty result stops new offers even if B returns later. The application can pause independently of an empty queue. A handler that continually returns `CONTINUE` without doing work can continuously invite itself. Return `WAIT_FOR_WORK` when polling would find nothing.

## Lock and lifetime boundaries

- A capacity signal only schedules inspection. An upstream change can arrive during release, allocation, shutdown or recovery publication. No queue read or application executor handoff occurs inside those bookkeeping locks.
- Use the Mailer's construction-time provider loader on callback and deadline workers. They skip inheriting application thread-local values. Supply job-specific context explicitly.
- The built-in gate publishes closure and revokes unused places. A borrowed executor uses the lifecycle owner's closing marker. Recheck closure at scheduling and entry. No listener acquires a lifecycle monitor while holding the capacity decision lock.
- The same lock protects registration lifetime, demand, callback slots, wake generation, grant assignment and withdrawal. After unlocking, `publishChanges` cancels detached alarms and passes coalesced openings to the dispatcher. Complete retirement futures and invoke executors, loggers and handlers only after committing the change.
- If an executor wrapper routes a callback to this Mailer's own send worker, close the registration before starting its task. Waiting for the occupied worker would block its own release. Direct executors invoked on a separate callback worker remain supported.
- A rejected handoff takes no grant. A delayed task checks its retirement marker before entering application code. Dropping its references prevents an executor queue from retaining the handler and Mailer after registration close.
- The application owns supplied executors and all job leases. Callback results do not acknowledge jobs. Only a submitted email has an observer, receipt, cancellation handle or send deadline.

## Regression evidence

[ListenerPublicationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ListenerPublicationTest.java) distinguishes an outstanding offer from a callback that already entered. Pause and resume cannot revive an earlier offer, even while the old task is waiting for admission, installing its alarm or checking the pool. [WatchLifetimeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WatchLifetimeTest.java) delays a read across retirement and replacement. [DispatchProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DispatchProgressTest.java) verifies that an independent listener still makes progress when another inspection or warning blocks.

A listener and a blocked selector can each subscribe to the same recovery. Closing one watch must leave the other subscription and its timer intact. [SelectorRecoveryJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SelectorRecoveryJoinTest.java) delivers the clock alarm and recovery signal in separate runs so one cannot hide loss of the other.

[PoolRecheckTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolRecheckTest.java) holds the final check open through grant expiry. All eleven schedules give the expired place to a successor. Only an application wake can keep an expired grant with a positive pool reply from parking its source. A full pool leaves demand active. A failed check needs a pool change or application wake. The shared lookup exposes only availability to the registration. See the [signal and reply matrix](../../tools/mail-execution/README.md#dispatch-and-pool-replies).

[CallbackOverlapTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CallbackOverlapTest.java) keeps two application reads active on opposite sides of a wake. It tests both exit orders, including an old empty result after the fresh read returned. It then completes a new inspection after each signal and checks whether any callback actually entered.

Run [the listener replays](../../tools/mail-execution/README.md#replay-a-scenario-in-java) when changing grant ownership. `listener-granted-close` checks that an unused place is free when retirement completes. `listener-transfer` holds the provider reply and checks that an admitted send remains outstanding after the listener retires. `listener-return-race` checks both orders of returning the unused grant and starting closure.

The [executable specifications](../../tools/mail-execution/README.md) check both fair offers and what happens after a turn reaches FIFO. `CapacityDispatchTest.billingGetsTheNextPlaceOnceItsTaskJoinsBehindOrders` delays Billing on a borrowed executor, lets Orders enter first, then makes Billing join the line. `retirementAccountsForAnAcquiredGrantBeforeCallbackEntry` pauses the setup of an expiry alarm. An independent caller can take the place immediately after retirement while the old worker is still suspended.

[CapacityListenerModelTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CapacityListenerModelTest.java) checks four-event demand sequences, the two orders of paired grant outcomes and the next eligible turn. Its seeded model drives three outboxes with independent callback limits and competing reservations. The source can wake, pause, close or report an empty read. The driver also delays a failing final lookup until recovery and tests an older empty result after a newer wake.

`reportingAFailedOfferCannotDelayTheNextOne` blocks a synchronous log appender during shared inspection failure and pre-entry expiry. A fresh offer must still reach a worker. `heldGrantCountsOnceWhenAnotherPlaceBecomesFree` checks spare capacity while another handler is busy.

`CapacityDispatchTest` signals during every successful pool lookup and exercises startup with and without a wake while paused. `failedHandlerLosesItsGrantAndWithdrawsItsSiblingBeforeLogging` and `aFailedFinalCheckReturnsTheGrantBeforeWarningTheApplication` use a synchronous appender to inspect the grant and capacity during failure reporting. Its sparse workload keeps six Mailers open for four serial empty reads each and checks their live callback worker counts. The separate saturation case exercises all ten workers on one Mailer.

[PoolReservationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolReservationTest.java) covers a scheduled job runner that checks both resources without registering a listener. [PoolReservationHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolReservationHandoffTest.java) takes away an opening during the second pool check and verifies that a spent or released reservation drops its references.

[CapacityDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CapacityDispatchTest.java) covers 500 competing registrations, round-robin offers, shutdown with running and unstarted handlers, executor failure after entry, simultaneous admission returns, empty outbox wake-ups, a grant expiring while the pool is full or available, competing requests while grant tasks wait, empty reads racing sibling rejection, withdrawn tasks on a borrowed executor and a wrapper that would wait on its own worker.

[MailJobWorkerSmtpTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/integration/MailJobWorkerSmtpTest.java) sends two jobs from one preparer, first through a reservation and then through an open connection.

[MailSendQueueTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendQueueTest.java) exercises `singleJobDemandSurvivesAWakeDuringAnEmptyRead`, `emptyResultFromParallelPullStopsEarlierContinuations`, `queuedGrantDoesNotReserveUntilTheCallbackThreadStartsAndCloseFencesIt`, `registrationCloseAllowsAnActiveGrantToFinish`, `rejectedCallbackAndThrowingHandlerRecoverOnlyOnWake` and `closingWithoutAPlaceWakesReservationWaitersAndDoesNotInterruptHandlers`.

[FailoverPoolContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverPoolContractTest.java) checks the resource intersection in `aColdPoolCanSignalRoomWhileItsGrantWaitsForAdmission` and borrowed-executor behavior in `aBorrowedExecutorStillAllowsPoolObservationAndNeverGivesAdmissionGrants`. The library cannot detect an executor silently dropping accepted work or a broker handing the same job to two readers.

The same suite holds a callback on a supplied executor while another sender occupies the last connection. It checks that `onAdmissionGrantedWhenPoolHasRoom` skips the claim and resumes on connection return. With a zero-length queue it also verifies that a competing send cannot take the granted worker and no connection opens during preparation.

The late task loop in `closingRepeatedRegistrationsFencesLateTasksAndLeavesCapacityAvailable` checks repeated teardown. `independentListenersCanOverlapAndCloseFromTheirOwnHandler` gates one callback while another closes itself. `returningAPoolPlaceWakesTheDispatcherWithoutAProbe` uses the real pool with the server greeting held. It verifies a return notification without opening a second connection.

For the other execution path, [NoBatchWorkerConfigurationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/NoBatchWorkerConfigurationTest.java) checks a direct reservation without a pooled transport.
