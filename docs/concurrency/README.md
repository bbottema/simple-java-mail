# Concurrency and state-machine catalogue

This is a developer's map of the cooperating state machines behind mail sending. Start here when a cancellation request, blocked worker, callback, or shutdown behaves differently from what you expected. The diagrams explain who owns each transition, which locks protect it, and what has to finish before the next step can happen.

The catalogue follows the send path on `codex/10.0.0` from the first admission decision through cleanup and reporting. It describes implementation behavior, not a released-version guarantee or a proof that every possible interleaving is safe. Read it alongside the [architecture decisions and topic index](../adr/README.md), [coding guide](../CODING_STYLE_GUIDE.md), and [SMTP robustness tracking issue](https://github.com/bbottema/simple-java-mail/issues/722).

[ADR 0047](../adr/0047-predictable-mail-execution.md#why-these-boundaries) explains why the logical operation coordinates execution, admission manages shared capacity and routing selects a destination on request. The [handoff rules](../adr/0047-predictable-mail-execution.md#handoffs-between-owners) describe how those owners cooperate. The [TLA+ models and Java replay guide](../../tools/mail-execution/README.md) show how to check those decisions against the implementation.

## Start with the overview

For a producer choosing when to claim a job, see [capacity listeners](15-capacity-listeners.md) and [admission reservations](03-executor-admission.md). For live dashboards, see [live send progress](12-live-send-progress.md). Its dispatcher is separate from the terminal-result and send-draining contracts.

[![Inside a mail send: five implementation layers and the outcome-reporting path.](assets/inside-a-mail-send.png)](assets/inside-a-mail-send.png)

The infographic shows the pooled asynchronous path with configured connection failover and managed Angus transport. It maps responsibilities, not monitor nesting or every possible send path. Outcome reporting follows the email across those layers; it is not another transport layer. Open the image for the full-size view, then use the pages below for transitions and locking rules.

The [failover architecture guide](../failover/architecture.md) maps routing, recovery, destination-specific preparation and connection ownership onto these layers. The [failover documentation index](../failover/README.md) connects that guide with configuration, design and verification records.

The [infographic source and maintenance notes](inside-a-mail-send.md) record its scope, the shared asset, and the review checkpoint for each remaining improvement phase.

Recipient DSN policies and automatic ORCPT use the same layers and ownership. The adapter prepares immutable per-attempt command options; the managed transport reads them under its existing send monitor and clears them in `finally`. No new lock or state machine is introduced. Pre-MAIL capability failures return a healthy lease; SMTP failures keep the existing invalidation path. The overview infographic remains accurate.

## Start with the question you have

| Question | Page |
| --- | --- |
| Is this a decision for one send or for everybody using the same resource? | [Execution hierarchy](#execution-hierarchy) and [resource ownership graph](#resource-ownership-graph) |
| Who holds the last place when the executor looks idle? | [03 — FIFO and held places](03-executor-admission.md#requests-and-reserved-places) |
| Can the oldest waiter reclaim a grant while the timer is busy? | [03 — Expiry race](03-executor-admission.md#race-a-reservation-expires-while-the-timer-is-busy) |
| Can another listener keep working during a slow pool check? | [15 — Shared pool checks](15-capacity-listeners.md#sharing-a-pool-check) |
| Did the handler find an empty queue, or did the pool check fail before it could ask? | [15 — What can wake a handler](15-capacity-listeners.md#what-can-wake-a-handler) |
| Who finishes a queued send if no worker starts? | [03 — Failed worker startup](03-executor-admission.md#when-a-worker-cannot-start) |
| Can a saved probe run after an executor throws? | [03 — Connection check pickup](03-executor-admission.md#who-can-start-a-connection-check) |
| Can a probe contact the next relay after interruption? | [10 — Inspecting routes](10-connection-failover.md#inspecting-routes) |
| How many places does a recipient group cost? | [09 — Counting SMTP recipients](09-sending-limits.md#counting-smtp-recipients) |
| Can the factory fail after a worker has read the task? | [03 — Physical ownership](03-executor-admission.md#who-returns-one-physical-place) and [11 — A disputed retry](11-mail-send-retries.md#when-a-worker-has-read-the-retry) |
| Can another daemon client observe the same command after the first client disconnects? | [16 — Command admission and replies](16-cli-daemon.md#who-can-submit-a-command) |
| Why is the daemon still holding the instance lock when its Mailer cache is empty? | [16 — Shutdown](16-cli-daemon.md#when-the-daemon-releases-the-instance-lock) |
| Can a participant close while a batch rechecks its primary? | [10 — Retained scopes](10-connection-failover.md#retained-scopes-and-shutdown) |
| Can I connect the outbox before the first claim? | [15 — Capacity listeners](15-capacity-listeners.md) covers paused registration. [08 — From a queue signal to one send](08-cross-machine-contracts.md#from-a-queue-signal-to-one-send) follows the handoff. |
| Whose permission applies when two failover stages share a cluster? | [10 — A repeated cluster](10-connection-failover.md#when-two-stages-share-a-cluster) |
| Did this job get refused before it ran, or did something else fail? | [08 — From a queue signal to one send](08-cross-machine-contracts.md#from-a-queue-signal-to-one-send) |
| What wakes an empty outbox? Can the last callback still submit after close? | [15 — Capacity listeners](15-capacity-listeners.md) |
| Which pools can wake a producer without advancing the balancer? | [06 — Cluster capacity](06-pool-claims-and-leases.md#before-a-claim) |
| How can a late progress report arrive after completion? | [12 — Live progress](12-live-send-progress.md) |
| Where does a telemetry span begin and end? | [13 — Telemetry](13-mail-send-telemetry.md) |
| Can a queued send start after cancellation? Who completes its result? | [01 — Send operation](01-send-operation.md) |
| Can an observer close another Mailer on the same executor? | [02 — Shared workers and blocking close](02-mailer-lifecycle.md#closing-another-mailer-from-an-observer) |
| Why can’t a pool callback wait for another Mailer to close? | [02 — Shutdown and pool callbacks](02-mailer-lifecycle.md#closing-from-a-pool-callback) |
| Can a Session callback join shutdown? | [02 — Shutdown ownership](02-mailer-lifecycle.md#who-starts-shutdown) and [copying Session settings](02-mailer-lifecycle.md#copying-session-settings-during-shutdown) |
| What does shutdown wait for? Why is `withinOperation` needed? | [02 — Mailer lifecycle](02-mailer-lifecycle.md) |
| How do standalone batch shutdown futures and callback self-close behave? | [02 — Standalone batch lifecycle](02-mailer-lifecycle.md#standalone-batch-executor-lifecycle) |
| Who waits when the executor is full? What if the last worker expires? | [03 — Executor admission](03-executor-admission.md) |
| What wins between cancellation, a deadline, and an earlier failure? What pauses the clock? | [04 — Stop and deadline control](04-stop-and-deadline-control.md) |
| How do we know an old cancellation callback cannot touch a reused connection? | [05 — Stop registration](05-stop-registration.md) |
| Who owns a connection while waiting for a pool claim, using it, and returning it? | [06 — Pool claims and leases](06-pool-claims-and-leases.md) |
| Can the server accept an email while the connection becomes unusable? | [06 — A late deadline on a pinned email](06-pool-claims-and-leases.md#a-late-deadline-on-a-pinned-email) |
| How can cancellation unblock Angus without waiting for its SMTP lock? What if SMTP already accepted the email? | [07 — Angus transport abort](07-angus-transport-abort.md) |
| Who owns an authenticated SOCKS socket during setup, cancellation and pooled reuse? | [14 — Authenticated SOCKS sockets](14-authenticated-socks-bridge.md) |
| How do the machines fit together, including observers, batches, and future completion? | [08 — Cross-machine contracts](08-cross-machine-contracts.md) |
| Why select a destination before borrowing? Who charges or releases sending allowance? | [09 — Sending limits](09-sending-limits.md) |
| Who may recheck a failed primary? Why doesn't a full pool trigger failover? | [10 — Connection failover](10-connection-failover.md) |
| Who owns a parked retry, its replay bytes and resumed execution? | [11 — Mail-send retries](11-mail-send-retries.md) |

## Entry points and adjacent mechanisms

Incoming delivery-status interpretation is conversion work, not another send lifecycle. A converted Email retains an immutable source snapshot;
it adds no observer, dispatcher, connection, shared state or background mail retrieval. Application jobs/brokers/workflows own any later transitions.
The shared infographic's resource layers remain unchanged. See [ADR 0008](../adr/0008-minimal-mime-structures-and-protection-order.md).

Optional [mail-send telemetry](13-mail-send-telemetry.md) follows the existing operation and provider invocation boundaries. Context scopes belong
to execution turns, not suspended retries; SDK/exporter ownership remains with the application. It adds no send state machine or executor.

`Mailer.sync()` and `Mailer.async()` are cached immutable views of one Mailer. They add no workers, pools, locks, or shutdown ownership. Single-email sends return a receipt or a `MailSubmission`. The latter extends `MailSend<MailSubmissionReceipt>` with a second view that keeps any receipt and failure together. Simple batches return void or `MailSend<Void>` and stop at the first failure without reading ahead. Async execution selects and prepares its destination before the owned scope acquires the transport. CLI send/connect commands use the synchronous view. The daemon owns request concurrency. [ADR 0015](../adr/0015-execution-views-and-transport-pooling.md) records the API decision.

Async destination selection and Email preparation also run during executor execution. Connection failover adds finite route traversal and short factory-local recovery bookkeeping, not another admission queue. Selected members own ordinary templates; the initiating operation owns cancellation and observation. See [connection failover](10-connection-failover.md) for recheck fencing, participant lifecycle scopes and the upstream background-allocation gate.

Connection tests and probes have separate helper paths. Each probe opens a dedicated connection with its own
socket state. A recipient probe can take delivery addresses from an Email without uploading the message. Neither
probe consumes a pool lease or creates a send outcome or total send deadline. The initiating Mailer runs async
checks on its executor. Each destination [serializes physical checks through cleanup](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running).
Scheduling rejections produce exceptional futures. An executor `Error` reaches the caller even if the check started.
An all-route inspection can finish interrupted even when every
relay succeeded. Check the [two releases](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running)
separately when changing the overall result.
See [ADR 0020](../adr/0020-dedicated-smtp-connection-diagnostics.md) for authentication, provider limitations and future cancellation.

Authenticated SOCKS uses the physical connection's captured upstream socket, described in [ADR 0043](../adr/0043-direct-authenticated-socks-sockets.md) and the [socket ownership guide](14-authenticated-socks-bridge.md). There is no local listener, setup executor, forwarding thread or proxy request counter. Setup and established I/O retain the transport's ordinary release/disposal boundary.

The [CLI daemon](16-cli-daemon.md) owns command admission, reply channels and cached Mailer leases under
[ADR 0019](../adr/0019-local-cli-daemon.md). Follow [one command into a synchronous send](08-cross-machine-contracts.md#from-a-daemon-command-to-a-mailer)
to distinguish a duplicate client from another SMTP attempt. The overview's asynchronous worker handoff takes
place within the existing execution and control layer. Daemon command handling sits outside that picture.

## The cooperating machines

[ADR 0047](../adr/0047-predictable-mail-execution.md#why-these-boundaries) asks two different questions. Follow the execution hierarchy to find who decides how a send continues. Follow the resource ownership graph to find who can grant a place, publish a recovery or return a lease. Neither diagram describes [nested locks](08-cross-machine-contracts.md#cross-machine-lock-and-handoff-rules).

### Execution hierarchy

For an ordinary SMTP send, start at [MailerImpl.executeEmailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java). The [logical operation](01-send-operation.md) runs that work under one cancellation and deadline control. Arrows below show delegation within one send. Siblings can run at different times.

```mermaid
flowchart TD
    Op["MailSendOperation<br/>One logical send"] --> Control["MailSendControl<br/>Stop and deadline"]
    Op --> Work["MailerImpl.executeEmailSend"]
    Op --> Finish["Finish once<br/>Report and complete"]
    Work --> Route["MailConnectionRoute<br/>Find a usable destination"]
    Route --> Prep["Prepare for this destination<br/>Reserve allowance"]
    Route --> Acquire["Acquire or clean up<br/>before continuing"]
    Acquire --> Handoff["Limited send loses the last place<br/>Yield, wait for room and regain allowance"]
    Work --> Submit["ReadyMailSend<br/>Use the selected destination"]
    Submit --> Single["SendMailClosure<br/>One submission"]
    Submit --> Retry["MailSendRetryingSubmission<br/>Pinned retries"]
    Single --> Provider["AcquiredMailTransport<br/>and TransportRunner"]
    Retry --> Provider
```

[Routing](10-connection-failover.md) can try another destination during setup. It returns a prepared scope before submission starts. An eligible [submission retry](11-mail-send-retries.md) can reacquire a connection to that destination. It cannot restart route selection. `MailSendAttempt` owns the reached email's evidence and observation. It can span several provider invocations.

A simple batch has one operation and several reached emails. A retained batch can request another traversal **between** emails. An open-connection callback has an outer lifetime scope, an opening operation and a separate operation for each send on the pinned connection. See the [three send shapes](08-cross-machine-contracts.md#the-three-send-shapes-have-different-scopes).

### Resource ownership graph

Now consider two asynchronous sends on the same built-in executor, using the same SMTP configuration and pool. Each arrow points from a user of a resource to the authority that decides its use. The drawing shows possible dependencies over time. No send needs to hold all these resources at once.

```mermaid
flowchart TD
    Producer["Reservation or grant"] --> Gate["MailSendAdmission<br/>One FIFO per built-in executor"]
    A["Send A"] --> Gate
    B["Send B"] --> Gate
    A --> RouteA["A’s route"]
    B --> RouteB["B’s route"]
    RouteA --> Recovery["ConnectionRecovery<br/>One configuration in its factory"]
    RouteB --> Recovery
    RouteA --> Pool["SMTP pool<br/>Connection leases"]
    RouteB --> Pool
    Background["Pool replenishment"] --> Recovery
```

A reservation can exist before either send. A parked async retry releases its executor place while keeping a separate retry permit. A shared connection can outlive an individual email. These lifetimes explain why putting every decision on the send would leave some callers with no owner. Two Mailers may share an executor while keeping different shutdown and reporting responsibilities.

A single runtime machine could represent all of this. A global decision lock would also order unrelated queues. Splitting decisions by resource lets unrelated callers proceed independently. A supervisor that forwards releases would add a handoff before the next caller could observe room. The [turn that joins executor exit and reporting](08-cross-machine-contracts.md#one-turn-two-acknowledgements) already identifies exactly which place is owed.

### Capacity and execution handoffs

The arrows here trace notifications and transfers. A listener, its outstanding invocations and the sends already admitted through those invocations have different lifetimes.

```mermaid
flowchart TD
    App["Application dispatcher"] --> View["mailer.capacity()"]
    View --> Dispatch["CapacityDispatcher<br/>Rotate registrations"]
    Dispatch --> Listener["CapacityRegistrationImpl"]
    Listener --> Demand["CapacityHandler<br/>Mode and demand"]
    Listener --> Invocation["CapacityInvocation<br/>Handoff and entry"]
    Dispatch --> Watch["PoolCapacityWatch"]
    Watch --> Capacity["PoolCapacity<br/>Inspect eligible members"]
    Watch -. "fresh answer or change" .-> Dispatch
    View -. "pool check" .-> Capacity
    Invocation -. "final pool check" .-> Capacity
    Invocation -->|grant request| Gate["MailSendAdmission"]
    View -. "check admission" .-> Gate
    Gate -. "opening" .-> Dispatch
    Gate -. "earliest expiry" .-> Waiter["First live waiter"]
    Waiter -. "retire due places" .-> Gate
    Invocation -. "application submits" .-> Send["MailerImpl<br/>Ordinary send entry"]
```

[Dispatch](15-capacity-listeners.md) chooses the next offer. [Admission](03-executor-admission.md) orders actual requests for places, including direct reservations. The listener and grant share the same decision lock on a built-in executor. Checking [pool capacity](06-pool-claims-and-leases.md#before-a-claim) leaves the connection and the right to recheck a failed destination available to other callers.

The [cross-machine contracts](08-cross-machine-contracts.md) follow the remaining transfers. For resource release see [stop registrations](05-stop-registration.md), [sending allowance](09-sending-limits.md), [pool claims and disposal](06-pool-claims-and-leases.md) and [transport abort](07-angus-transport-abort.md). For result publication see [observer handoff](08-cross-machine-contracts.md#observer-handoff-changes-one-completion-boundary) and [Mailer drain](02-mailer-lifecycle.md).

## Reading the diagrams

- **Stored states** use the actual enum constants or field names. A diagram may add a useful conceptual state such as “result completed”; its page identifies it as derived, not another enum value.
- A state arrow means `event [guard] / effect` where useful. CAS means an atomic compare-and-set: only the contender that changes the expected state owns that transition.
- Sequence participants identify threads or objects explicitly. A synchronous call does not create a thread. In particular, `withinOperation` records context on the current thread and calls the supplied code there.
- Lock-sensitive sequences explicitly label monitor acquisition and release. An activation bar or Mermaid `critical` region is not evidence that Java holds a monitor.
- `wait()` releases the monitor on the object being waited on and reacquires it before returning. It does not release unrelated monitors. `notifyAll()` wakes contenders but does not itself release the notifier's monitor.
- A **nested-lock edge** means “acquire B while still holding A.” Taking A, releasing A, then taking B is not such an edge. Pages distinguish nesting from callback handoff and sequential locking.
- Cancellation, deadline expiry, and shutdown are functional signals. They do not all mean `Thread.interrupt()`, do not all stop active work, and do not establish what SMTP accepted.

Do not collapse the following events into one “done” state:

| Event | What it establishes | What it does not establish |
| --- | --- | --- |
| Capacity reported | A check found room. | A place is still free or an SMTP connection is ready. |
| Place granted | One admission is protected until use or retirement. | An email has started or sending allowance has been charged. |
| Worker starts a wrapper | The worker owns physical exit. | It has claimed the logical turn or may enter the provider. |
| Outcome has an admission rejection reason | The Mailer refused this send before it started. | The job still belongs to this application worker. |
| Submission timing started | Work to submit the message has begun. | A provider has taken responsibility for a new receipt. |
| Registration closed | No more callbacks may enter. | Handlers already inside have returned. |
| Registration’s `closeAsync()` completed | Entered handlers finished and returned unused grants. | Admitted sends or storage writes have drained. |
| Stopped wrapper left the executor | Its action cannot run. | Its place is free if the terminal report is still waiting. |
| Stop reason recorded | The first cancellation or timeout reason won. | The worker, callback, or socket has finished. |
| Control marked `finished` | No new stop reason/alarm should be admitted by that control. | Every previously running registration has passed its close fence. |
| Operation reaches `COMPLETING` | It has moved to its terminal path. | Its observer, future completion, or owner accounting is finished. |
| Outcome gets `completedAt` | The per-email terminal snapshot was constructed. | Its observer body has run or the completion view is ready. |
| SMTP acceptance observed | The server accepted responsibility for the message. | Delivery to a recipient's inbox. |
| Mail-send completion published | The result can be observed through a completion view. | All dependent application continuations have returned. |
| Mailer operations drained | Tracked operations and open scopes have retired. | Application-owned observer work or every executor thread has terminated. |
| Daemon entry removed from lookup | A new lease cannot acquire that entry. | Its Mailer has finished closing or the daemon can release its instance lock. |

## Scope and evidence

The [Angus transport page](07-angus-transport-abort.md#write-timeout-resource-ownership) also covers Session-owned write-timeout workers,
physical-connection references, failed-acquisition cleanup and the last-disposal/reconnect race. Those resources remain in the infographic's
transport layer; there is no additional send executor or public execution mode.

Each mechanism page contains the relevant state, transitions, synchronization rules, at least one important interleaving, and links to implementation and regression tests. Test descriptions say what is actually controlled or asserted. A happy-path test, a bounded stress test, and a test that deliberately holds a particular thread are different kinds of evidence.

The [admission ledger](03-executor-admission.md#tests-and-the-interleavings-they-establish) predicts the available places after a generated sequence of operations. The [listener model](15-capacity-listeners.md#regression-evidence) predicts which outboxes get a turn. Both compare observations after each step and use repeatable seeds. Exhaustive bounded checks cover grant retirement, sibling demand, pool changes and listener replacement. These checks complement the loopback tests that exercise real worker handoffs. [Run these models](../TESTING.md#replay-capacity-scenarios) alongside the tests that suspend real workers at transition boundaries.

The coverage notes are not a newly approved implementation backlog. “Not deterministically forced by a dedicated test” does not mean “known broken,” and a state diagram does not prove freedom from deadlocks. Application callbacks, custom executors, and upstream providers can introduce dependencies outside the library's own locks.

Module-loading caches and upstream pool internals appear here only where they participate in sending. The
[daemon page](16-cli-daemon.md) covers command admission, Mailer ownership and shutdown. Its
[operations guide](../../modules/cli-module/DAEMON.md) covers running an instance.

## Maintaining the collection

Factory-scoped [configuration locks](../adr/0025-factory-scoped-locked-configuration.md) add no monitor, wait, executor or mutable coordinator.
Each attempt checks the selected Session's retained configuration and applies message locks before recipient-rate reservation. Shared batch/open scopes
keep their existing resource ownership. The shared infographic's layers and cancellation/cleanup transitions remain unchanged by #740; the image does
not need another measurement or policy layer. See `LockedConfigurationSendingTest` for concurrent archive-envelope and batch/open-scope regressions.

Keep Mermaid source in these Markdown files so code review shows the diagram changes next to the implementation changes. GitHub can [render fenced Mermaid diagrams](https://docs.github.com/en/get-started/writing-on-github/working-with-advanced-formatting/creating-diagrams). Use the [state-diagram](https://mermaid.js.org/syntax/stateDiagram.html) and [sequence-diagram](https://mermaid.js.org/syntax/sequenceDiagram.html) documentation for syntax; the [Mermaid editor](https://mermaid.live/) is useful for a quick layout check. Prefer the established syntax used here over renderer-specific extensions.

Start with the [changed production Java paths and declarations](../DEVELOPMENT.md#reviewing-production-java-changes).
Follow new callers and helpers into this catalogue. A missing entry can mean the ownership map needs extending.

When changing one of these mechanisms:

1. Review the [shared architecture infographic](inside-a-mail-send.md#phase-completion-check). Update it when a class name, responsibility, connection path, stop boundary or observer route shown in it changes. Explain the decision in the change review.
2. Update the state/transition table and the relevant diagram together. Name the method, event, guard, and winning thread rather than merely drawing a new arrow.
3. Check its neighbors in the dependency map. A local change to cancellation, cleanup, or observer dispatch often changes another machine's completion boundary.
4. Recheck monitor nesting, waits, callback execution outside locks, and resource handoff. Include the losing race path and late-signal behavior.
5. Link the exact regression-test methods that support the contract. Distinguish source reasoning, controlled interleavings, and untested boundaries; do not turn an inference into a reproduction claim.
6. For upstream behavior, pin links to the dependency version/tag being used. A sibling checkout or current default branch is not necessarily the installed library.
7. Render changed diagrams and check relative links. Rendering validates syntax/layout, not runtime concurrency behavior. Run the relevant Java tests separately when code changes.

A new page should start with why the mechanism exists and its ownership boundary, then show states, transitions/threads, locks, a revealing race sequence, invariants, and source/test evidence. Add it to this index and the dependency map only where there is a real connection. Do not force independent fields into a giant enum merely to simplify the picture.

The [direct authenticated SOCKS decision](../adr/0043-direct-authenticated-socks-sockets.md) supersedes the historical bridge: [transport abort](07-angus-transport-abort.md#direct-authenticated-socks) explains direct socket ownership, and [pool claims](06-pool-claims-and-leases.md) records foreground-only authenticated setup.
