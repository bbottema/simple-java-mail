# Pool claims and transport leases

This machinery lets one send stop waiting for, or using, a connection without taking that connection away from another send.

[Catalogue](README.md) · [Stop registration](05-stop-registration.md) · [Angus transport abort](07-angus-transport-abort.md)

## Where this fits

A send can win the last [executor place](03-executor-admission.md#requests-and-reserved-places) and still wait for an SMTP connection. Another Mailer can reach the same pool through a different executor. Each executor accounts for its own tasks. Only the pool can give one caller exclusive use of the connection.

For an ordinary pooled send, [`MailConnectionRoute`](10-connection-failover.md#ownership-and-entry-points) first pins a registration without borrowing. That choice tells the send which templates, locks and allowance to use. Once ready, `ReadyMailSend.borrow` uses `PoolAllowanceHandoff` for a limited account. The ordinary unlimited path goes directly through `AcquiredMailTransport` and `BatchTransportEngine.claimSelected`. After acquisition, `AcquiredMailTransport` owns the `LifecycleDelegatingTransportImpl` lease until cleanup returns it healthy or invalidates it.

The [BatchModule contract](../../modules/core-module/src/main/java/org/simplejavamail/internal/modules/BatchModule.java) handles registration, acquisition, and pool closure; it does not schedule async work. [BatchSupport.registerToCluster](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchSupport.java) registers the Session with `SmtpConnectionPoolClustered`, overlaying the matching immutable `simplejavamail.defaults.connectionpool.clusters.*` defaults on the general pool settings. Without the optional module, `AcquiredMailTransport.acquireDirect()` owns the `Session.getTransport()` connection. [ADR 0015](../adr/0015-execution-views-and-transport-pooling.md) explains that separation and the first-configuration boundary for a shared cluster key.

The Mailer also passes its completed optional OAuth token source through that core-owned boundary. Batch registers the supplier, or explicit
ordinary Session authentication, on the exact selected pool registration rather than copying credentials into Session properties. The allocator
captures that generation's choice: fresh connections/reconnections resolve its supplier, connected reuse does not, and an old selection cannot
borrow a replacement registration or invoke its credentials. Supplier failure remains outside physical connection-failure evidence. Preserve
the Session's property entries/defaults and callback ownership. The standalone facade retains its existing canonical/legacy input precedence;
[ADR 0039](../adr/0039-explicit-configuration-resolution.md#current-oauth-credentials-on-a-pool-registration-accepted-5-november-2026) records the distinction.

After the last Session leaves a cluster, its shutdown future also waits for disposal before the bridge forgets the empty cluster and its settings.
The removal check shares the engine's registration monitor: a new participant arriving during disposal keeps the existing cluster alive. Upstream
removal additionally fences a registration that had already captured the retired cluster, so it cannot initialize an orphan pool. Captured selections
remain tied to their original retired registration. No network operation or wait runs inside the empty-cluster removal check. This keeps the cached
batch module bounded by active/retiring clusters rather than every Mailer ever constructed; factory-scoped sending-limit/recovery history is separate.

Before either control is used, `MailerImpl` atomically claims the Session's actual Properties object. One live Mailer owns that Session and its conversion/governance context, even across factories or different Sessions sharing the same Properties. Rejected construction does not change Session settings or register/close another owner's pool. The guard is retired only after successful construction rollback or completed graceful shutdown; unresolved cleanup keeps it reserved. See [Session ownership](#session-ownership-before-registration).

There are two different controls, with a deliberate handoff between them:

| Ownership period | Stop action | What it may affect |
|---|---|---|
| Waiting, connecting or checking an existing connection for reuse | A fresh upstream `ClaimControl.requestCancellation()` | This pending acquisition and any resource still being prepared for it |
| After the pool hands off an exclusive lease | That lease's optional `TransportCancellation.request()` | Only the physical connection owned by this lease generation |
| After healthy release | Neither old control has authority | A subsequent borrower must remain unaffected |

`PoolSettings.toSmtpClusterConfig()` supplies `MailTransportLifecycleResolver::findAbortAction` to the SMTP pool. The allocator can therefore register physical abort **before connecting**, rather than waiting until there is a finished lease. The implementation of that abort is covered on the [Angus page](07-angus-transport-abort.md).

### Source trail and dependency baseline

| Layer | Source to read |
|---|---|
| SJM ownership | [AcquiredMailTransport][acquired]: `acquirePooled()`, `close()`; [BatchTransportEngine][engine]: `claimSelected()`, `claimRegistered()`, `release()`, `invalidate()` |
| Lease completion fence | [LifecycleDelegatingTransportImpl][delegate]: `signalTransportUsed()`, `signalTransportFailed()`, `awaitInvalidatedDisposal()` |
| Capability wiring | [PoolSettings][settings]: `toSmtpClusterConfig()` |
| SMTP pool | [SmtpTransportLease][lease], [TransportAllocator][allocator], [SmtpConnectionPoolClustered][smtp-cluster] |
| Clustered pool | [ResourceClusters][clusters], [ResourcePools][pools], [ResourcePool][resource-pool] |
| Generic pool | [GenericObjectPool][generic], [ClaimAttempt][claim-attempt], [ClaimControl][claim-control], [AllocationContext][allocation-context] |

The worker and retirement rules below use SMTP Connection Pool 5.2.0, Clustered Object Pool 5.2.0 and Generic Object Pool 2.9.0.
Check the [batch-module POM](../../modules/batch-module/pom.xml) and [reviewed versions](../../tools/mail-execution/wait-contracts.json)
against the resolved test classpath whenever a pool dependency changes.

### Who runs physical pool work?

| Owner | Responsibility |
|---|---|
| Generic Object Pool | Start both workers before admitting allocation. A failed start releases the other worker. During shutdown the existing disposal worker waits for the allocator to leave, even during its permission check, and for pending claims, leases and disposal to finish. |
| Clustered Object Pool | Carry the registration’s worker factory to its pool. A registration that finishes initializing after retirement still owes disposal. Combining the standard completion stages requires no extra worker. Cancelling one caller’s view cannot remove cleanup responsibility. |
| SMTP Connection Pool | Close partially prepared transports if a callback fails. Bind abort to the lease generation and forward invalidation even if the abort action throws. |
| SJM batch module | Protect publication on the registering thread, then create workers with its provider class loader and no inherited application state. Mark worker activity and the caller’s claim, release, invalidation and [abort](05-stop-registration.md#where-a-pooled-abort-runs). |
| Mailer and standalone batch executor | [Refuse an unfinished blocking close](02-mailer-lifecycle.md#closing-from-a-pool-callback) inside a physical callback. Preserve a completed result. |

The marker is thread-local and carries no route, application or transport references. A nested call restores
the enclosing scope, even on failure. The claim scope starts after validation of the request and ends before
handing the connection to the application. An ordinary submission outside these scopes can close an independent
Mailer. Selection, allowance waits and unpooled transports acquire no pool marker.

```mermaid
sequenceDiagram
    participant C as Cluster
    participant A as Allocation worker
    participant D as Disposal worker
    participant P as Provider
    C->>A: Start worker behind the startup gate
    C->>D: Start worker behind the same gate
    Note over A,D: Generic pool releases the gate after both starts succeed
    C->>D: Retire registration and stop claims
    par Allocation stops
        A-->>D: Last permission check or allocation returned
    and Existing leases return
        D->>P: Dispose remaining and late returns
        P-->>D: Provider call and acknowledgement finished
    end
    D-->>C: Complete drain after all obligations settle
    C->>C: Forget retired registration
```

Disposal may run while the allocator finishes. The dependency is on both having settled before the final
completion, regardless of which finishes first. [PoolCallbackJoin and PoolRetirement](../../tools/mail-execution/README.md#who-can-finish-a-pool-callback)
exercise the two waits with separate controls.

**What a successful drain means.** The pool has finished its disposal attempts. A provider can fail to close one
connection, completing that connection's disposal future exceptionally, while the pool continues draining and eventually
reports success. The Mailer and standalone batch executor both propagate a failure of the aggregate shutdown future.
A Mailer returning an invalidated lease also waits for that connection's own result and preserves its failure.
After a healthy return, the pool owns any later disposal.

### When an available connection can expire

[PoolSettings][settings] uses `idleAgeMs()` for idle expiry. The interval starts when a connection becomes available.
On a healthy return, the generic pool resets the availability timestamp under the claim lock before another borrower
can claim the connection. A long lease therefore gets the full idle interval on return. A separate creation-age limit
can already have elapsed by then. Zero disables only the idle check.

Maintenance checks the available list under the same lock. Either threshold can retire an available connection, even
at core size. Neither interrupts a borrower or guarantees a particular close time. The allocator tries to replenish
the core size in the background subject to the destination checks below.

### Background setup has its own prerequisites

`PinnedConnection` belongs to one registration. When a destination requires [relay keys](../adr/0048-tls-public-key-pinning.md),
the allocator checks that the Session still has its required verifier and TLS settings inside the existing pool callback scope.
If a caller has changed them, maintenance defers replenishment. A foreground operation explains the conflict.
The [provider checks the key](07-angus-transport-abort.md#checking-the-relay-key) on every new physical connection.
Borrowing a healthy lease reuses that decision. Keep Session settings stable while the Mailer owns them.

[Generic Object Pool owns the demand check](../adr/0015-execution-views-and-transport-pooling.md#check-demand-before-background-permission-accepted-1-january-2027).
A zero core size or enough existing and pending allocations leave the permission callback idle.
The worker releases the claim lock before calling application code. A borrower can fill the gap while the
callback runs. The worker checks demand and shutdown again before reserving, then asks permission once more
and checks shutdown before allocating. It returns an unused reservation even if the callback throws.
Shutdown accounts for a worker inside either callback, including the first one before a reservation exists.
[CoreDemand](../../tools/mail-execution/CoreDemand.tla) covers one maintenance pass and a competing claim.
Its shutdown replays hold each permission callback until the batch module returns the pool’s
pending retirement future. The Mailer can request shutdown before its cleanup thread reaches
the pool, so the Mailer’s pending close alone cannot establish that overlap.

`DestinationConnectionObserver.isBackgroundConnectionAllowed()` combines recovery eligibility with the destination's ability to set up a connection independently. A first refusal prevents reservation. A final refusal gives the reservation back. Neither creates an SMTP failure. A foreground claim remains available and starts its required resources normally.

Authenticated SOCKS keeps foreground-only acquisition, including after removal of the local bridge. A pool's configured core size does not make Mailer construction start proxy authentication or invoke application factories. Healthy pooled connections remain reusable. Anonymous SOCKS and direct SMTP keep normal background allocation, subject to recovery backoff. Logging-only and CustomMailer modes start no background SMTP connections.

The [authenticated SOCKS transport](../adr/0043-direct-authenticated-socks-sockets.md) owns its upstream socket directly. Existing custom-factory, supplied-Session, shutdown and recovery boundaries still apply; no proxy listener counter or forwarding lifetime participates in pool release.

## Session ownership before registration

If A builds private B and C, the attempt reserves their allowances and finishes each Session before
registering any pool. Each node captures its OAuth source without asking for a token.
The batch module resolves pool settings and rules out a second owner of the connections.
For example, B selecting the provider’s own pool cannot start C’s warmup.

Registration still runs C, B, A. An existing cluster may have changed since preparation.
Recheck its members and deadline support at activation. A provider check runs outside the
registry lock, then registration checks membership again. Even a partially published member
can need retirement. If A fails to start, C may already have connected. Retire the attempted
registrations before restoring the original Session and releasing ownership.
[RouteActivation](../../tools/mail-execution/RouteActivation.tla) models the two-node case.

Pool selection returns the selected Session, and `selectedOwner()` reads the Mailer owner from its Properties. If construction could replace that owner, a pooled send through the first Mailer could use the second Mailer's templates and validator. Each live Mailer therefore needs exclusive ownership of the Properties, even when two distinct Sessions share them.

`MailerImpl.claimSessionOwnership()` runs before changing properties, installing the MIME converter, configuring a proxy or registering a pool. The check-and-claim is atomic under the actual Properties monitor. That monitor protects only token claim/removal and converter retirement; configuration, pool callbacks, waits and network work run outside it.

A custom Properties implementation can call the builder again from `put` or `remove`.
A Java monitor allows the same thread to re-enter. During the marker change, an identity
set also protects the exact Properties object across Sessions. Only adding and removing
the identity require the set lock. Application code runs outside that lock. An equal but
independent set of Properties remains available.

When a custom removal deletes the marker and then throws, try to restore it. If the
restoration also throws, the owning class loader keeps a weak reference to the affected
Properties. This also covers a different Session over the same object. Subsequent
claims discard cleared references without invoking the application's equality or hash
methods. No failed Mailer or Session has to stay reachable for this check.

Normal shutdown removes only its own exact ownership token and converter. Failed construction restores any earlier converter entry before
retiring only its token, so context restoration cannot be undone by a second unprime. Rejected construction cannot retire another owner's
context. Graceful shutdown retains ownership while accepted work and connections drain. This makes `selectedOwner()` stable for every
admitted pooled operation without adding another registration-context API.

Failed construction captures its restoration snapshot only after claiming ownership, then retains that claim through resource cleanup and
restoration of planned properties and native debug state. Only successful restoration releases it for a replacement. Cleanup/restoration
failure retains the guard with its cause attached to the original construction failure. A rejected claim never restores another owner's
state. Restoration runs outside the Properties monitor while exclusive ownership still prevents another Mailer from taking over.

The validated application description contains every initial configuration write/removal, callback, proxy route, native debug change and
converter installation. It captures original direct-entry absence/identity before attempting application; restoration uses the same
description rather than another list of keys. It restores only the attempted property prefix and native setters, recording an attempt before
each mutator to cover changes followed by a thrown failure without writing unreached settings during cleanup.
A claimed Session whose captured property/debug baseline changed is rejected before writes,
using String value and borrowed-object identity comparisons without callbacks or another resolution pass.

Before any owned route node is constructed, its factory allowance rules are reserved atomically. One complete primary/private-failover
construction commits those reservations only after final initialization. Failed construction retires its acquired resources before
restoring Sessions and aborting provisional registrations. Existing rules and compatible concurrent successes retain their history;
unresolved retirement keeps dependent reservations and ownership guards. Borrowed Mailers remain outside the construction attempt.

Reuse one Mailer for concurrent sends, or create independent Sessions with independent Properties copied from the original SMTP settings. Successful completed shutdown permits reuse. [MailerSessionOwnershipTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerSessionOwnershipTest.java) covers public sync/async sends, shared Properties, construction interleaving, rollback and draining shutdown. Website migration notes document the changed Session-sharing behavior.

## Publishing a cluster member

A standalone cluster key can run application code when a map compares it. If that
code registers another Session on the same registry, it can change the physical pool
while the outer call still has a private copy of the old membership. A sticky lookup
and the load balancer would then disagree about which Sessions are available.

Refuse a nested change or a new claim through that registry on the comparing thread.
A separate registry remains usable. Compare the caller's key in the facade or engine,
then use the cluster's private token in the standalone physical pool. The Mailer bridge
still uses its configured UUID. Publish the bridge's first registration before emitting
its startup warning, since a logging callback can register a Mailer too.

A registering caller waits for the registry without holding the facade monitor. Once
inside, check admission again. A key callback can therefore request shutdown without
waiting for a registrar that needs the same registry. The normal
[pool callback rules](02-mailer-lifecycle.md#closing-from-a-pool-callback) cover comparisons
under the registry lock. They end before disconnected provider inspection or the
application's operation on a healthy lease.

## Before a claim

A selector carries one budget through lookup, membership inspection and selection. Its strategy and timeout
come from the same registration. An occupied registry can delay inspection, but cancellation, interruption or
expiry can end that wait. The generic pool publishes the last available count with each capacity change so
inspection can proceed while another borrower runs a matching predicate. Actual acquisition rechecks the place.

A key can inspect the registry during equality or hashing. A nested change to the same registry fails before
insertion or retirement can lose track of a worker. The elected initializer takes the factory. Retirement drops
an unused factory so an old selection need not keep unrelated cluster settings alive.

A passive capacity check and a selector consult the same [recovery decision](10-connection-failover.md#reading-capacity-during-recovery). Ordinary sends and initial acquisitions wait for a full pool. A [batch returning to an earlier destination](10-connection-failover.md#retained-scopes-and-shutdown) keeps a working route on contention. Only a permitted failure can justify skipping a live destination. The selected registration must still be current after lifecycle admission, and only the active visit can claim a due recheck.

A selection tied to one Session captures that Session's allowance under the `BatchSupport` monitor before asking the pool to select. The allowance maps stay inside that monitor. `BatchSupport.bindSelection` then checks that the registration is still current and still has the captured allowance when one was present. Retirement between selection and binding raises `BatchTransportException` with kind `CAPACITY`. A new registration for the same Session cannot supply the allowance. This local failure carries no new SMTP receipt and says nothing about the relay’s health.

An idle object or enough room to start one allocation counts as capacity. Pending allocations already consume places. Observe the generic pool under its claim lock and publish changes after unlocking. The cluster subscribes to openings. Callers that need every transition can use the generic change subscription. The optional `ClaimOptions.onCapacityWait` action runs on the claimant after releasing pool locks. SJM starts measuring that wait at this point, even when the last place disappeared between the earlier inspection and selection. An idle connection can still fail validation. No readiness check calls the allocator, authenticates, changes the balancer position or takes an allowance.

[BatchSupport](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchSupport.java) supplies the optional pool bridge. A producer with a listener subscribes, then checks again. The default strategy hook gets the available collection. A custom strategy can consult the full read-only membership to identify its primary.

Passive checks take the immutable `BatchModule.poolMembers` snapshot. They read the registered observer's lifecycle and recovery facts, then ask which live observers have room. Neither the listener nor the direct check needs the application's Session properties. A replacement using the same Session has a different observer, so it cannot inherit another member's eligibility.

Selection runs under a strategy lock shared by the engine's clusters. An application can supply a Session whose `Properties.get` blocks.
Reading that Session under the shared lock could make an unrelated Mailer time out even with a free connection. On each selection turn
`BatchTransportEngine` looks up the member's registered `PoolConnectionObserver`. The Mailer checks that registration's closing flag and
recovery state under the invoking policy. Registration publishes the observer before the pool can become selectable and retirement removes it.
The selected Session still supplies its owner's message settings after selection. The route checks the pinned registration again before
using another member's settings.

Logging-only Mailers can test their own configured endpoint directly. They contribute no SMTP pool. When a member starts closing, its previously admitted work can finish while new delegated work uses the remaining members. A registration that joins during an initial wait can supply that send. Pair the selection with the allowance for that live registration, checking its identity under the same ownership boundary. A reused Session key alone cannot prove identity.

The [routing decision](../adr/0047-predictable-mail-execution.md#10-freeze-membership-and-reconsider-room-at-each-selection) fixes
membership when the first selection returns. Each later visit asks the pool to choose again among unvisited original registrations.
The pool's `cycleAvailable` sees the available subset and advances the shared strategy once for a choice. The private order of
alternatives in its result has no authority over the next visit.

SMTP Connection Pool 5.2.0 also returns a membership list when its predicate excludes every registration. In that case the
strategy has taken no turn. `BatchSupport` retains each Session's most recent predicate answer for this call and returns
`CandidateSelection.chosen` only when the pool actually chose the first registration. An unselected member can depart.
Losing the chosen registration before binding ends this send with `CAPACITY`. A later list entry cannot take its place.

When all eligible pools are full, `ResourcePools` observes a revision, inspects, installs a one-shot latch and cancellation action, then compares the revision again. A return between inspection and subscription is therefore visible. The claimant waits outside the selection and registry locks. Wake-ups spend the same remaining selection budget. A combined claim can repeat selection if an immediate reservation loses a race. A returned selection stays pinned even if its key is retired and reused.

The [routing tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolRoutingCapacityTest.java) close a member while a send is waiting, replace a captured member using its original Session, and let a recheck become due while every other pool is full. They also compare a [repeated cluster](10-connection-failover.md#when-two-stages-share-a-cluster) with live and cached failures. The [immediate-claim tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/ZeroWaitPoolContractTest.java) cover connection setup, reuse, saturation and cancellation with zero wait for room.

SJM selects before preparing a destination's templates and sending allowance. All selections in one group share the cluster's positive wait limit. The batch bridge deducts time spent selecting earlier members. A configured zero permits one immediate inspection on each choice. Each pinned acquisition keeps its own pool limit under the same overall send deadline. The [cluster regression](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverPoolContractTest.java) holds A during the greeting in `saturatedMemberDoesNotBlockAnotherMemberOrChangeItsTemplates`. The two later messages use B's headers and server.

### Borrowing with a sending limit

`tryClaim` records a full pool under the claim lock. An empty result means no place was
available then. Expired preparation time raises `TimeoutException`. Cancellation, retirement and setup failures remain
distinct. A controlled claimant checks again after taking the claim lock and after a matching predicate returns.
A stop during either step leaves unused idle entries alone. The SMTP allocator checks a controlled claim again
after the setup observer returns, before either form of `connect`. A stop there reports one abandoned observation.
A callback can catch an interrupted wait and clear the thread flag. The allocator restores an interruption it
observed before notifying the callback, even when notification throws. The pool can then honor the original stop
at handoff. The allocator closes a newly created transport, and the generic pool disposes a failed reuse.
[ClaimSetup](../../tools/mail-execution/ClaimSetup.tla) covers these boundaries. The legacy claim methods retain
their contracts. The release links below describe the published baseline.

The controlled caller waits for disposal to settle. Another caller can sometimes borrow a different connection
while the first one closes. For example, after an interrupted setup returns a transport to Generic Object Pool
2.9.0, the pool can queue it for disposal and publish room before the close finishes. If cancellation makes
the SMTP allocator close a new transport itself, the reservation can remain occupied through the close.
Neither path permits reuse of the abandoned transport.

After a miss, the sender [yields its preparation turn](09-sending-limits.md#when-the-last-connection-is-taken) and
`ResourcePoolSelection.awaitCapacity` watches the original registration. It reads a change revision, inspects room and
checks the revision again after subscribing. A return during the handoff therefore needs no second signal.
A wake reserves no connection. If another borrower wins, the pre-wait notification wakes any rate waiters that
deferred to the earlier request. A replacement under the same key cannot satisfy the wait.

The batch module creates one `PoolBorrowingBudget` from the selected registration’s cluster settings. It starts before
the first provider check and follows this acquisition through every membership change, setup and missed claim.
It includes the interval between a wake and the sender’s return to the rate queue. Only a successful re-entry pauses
the clock. The limiter resumes it at the grant, even if the sender subsequently stalls before calling the pool again.
For a five-second borrowing limit, two seconds at the pool leave three seconds for another try. Four seconds spent
regaining allowance consume only the overall deadline. An explicit zero skips waiting for another borrower altogether.
See [ADR 0015](../adr/0015-execution-views-and-transport-pooling.md#how-pool-time-counts) and the
[repeated miss replay](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-time-twice.json).

## Acquisition: reserve, prepare, hand off

A late claim still has an owner. The engine first takes responsibility for the upstream lease and checks time outside
its registry lock. The batch bridge checks again after it installs the stop action. Finally, the acquiring caller checks
after reading the handles and before announcing recovery. At each handoff the current owner returns a healthy lease or
waits for invalidated disposal. A cleanup error stays attached to the original failure. A running provider callback or
required disposal can delay the caller’s return past the limit.

A connection-history step counts the acquisition time spent on that destination. Suppose a connection fails after
one second and the provider needs another second to dispose of the partial transport before the claim can return.
Releasing the unused sending allowance then takes seven seconds. The step records two seconds, cleanup records
seven and the total includes both. A later explanation of the failure or lookup of a successful endpoint adds
no acquisition time. The [transport regression](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendDiagnosticsTransportTest.java)
exercises both synchronous and asynchronous sends with a controlled clock.

For a foreground claim, `AcquiredMailTransport.ConnectionObservation` separates the allocator's physical callback from the acquiring thread's decision. Setup progress ends at the physical callback. The failure can still acquire a suppressed disposal error before the pool settles the claim. The acquiring thread uses the settled wrapper when available. It abandons observation for a stopped claim or a capacity wait and reports success only after accepting the lease.

The [recovery owner](10-connection-failover.md#reading-capacity-during-recovery) inspects provider failures before acquiring its monitor. Capacity checks read the recorded facts. A thread examining a Jakarta Mail exception can hold its monitor without blocking unrelated selectors. [PoolCapacityWatchTest.selectionCanSkipAnIncidentWhileAnotherThreadInspectsTheProviderException](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolCapacityWatchTest.java) exercises both selection and the public capacity query while holding that monitor.

These are **derived phases**, not a Java enum. They summarize the controlled-claim route through the three upstream libraries. `ClaimAttempt`/`AllocationContext` carry the actual budget and cancellation checks.

```mermaid
stateDiagram-v2
    [*] --> Selecting
    Selecting --> Waiting: all eligible members full
    Selecting --> Pinned: choose member with room
    Pinned --> WaitingForMember: lost place, yield any rate turn
    WaitingForMember --> Pinned: unlimited sender sees room
    WaitingForMember --> WaitingForMember: another borrower wins, wake rate followers
    WaitingForMember --> RegainingAllowance: room confirmed within both limits
    RegainingAllowance --> Pinned: original rate turn granted again
    RegainingAllowance --> SettledWithoutLease: stop or deadline
    WaitingForMember --> SettledWithoutLease: timeout or stop
    Pinned --> Preparing: reserve existing object or allocation slot
    Waiting --> Selecting: opening, membership or recovery eligibility change
    Selecting --> SettledWithoutLease: zero wait and no eligible opening
    Preparing --> HandedOff: handlers fenced, handoff wins cancellation check
    Selecting --> SettledWithoutLease: stop, timeout or failure
    Waiting --> SettledWithoutLease: stop, timeout or shutdown
    Preparing --> Disposing: stop, timeout or preparation failure
    Disposing --> SettledWithoutLease: required cleanup settles
    HandedOff --> [*]
    SettledWithoutLease --> [*]
```

The preparation-failure path may have no materialized resource to dispose. A newly created partial transport is closed by `TransportAllocator`; a generic-pool object is invalidated and, for controlled claims, its disposal completion is awaited. The diagram does not imply that cleanup always succeeds.

| Event or boundary | Guard and transition | Acting thread |
|---|---|---|
| Enter `BatchTransportEngine.claimRegistered()` through `claimSelected()` | Check `claimsOpen`, cluster membership and sticky Session identity. For a timed send, require abort support for every registered Session in the cluster. | Send worker or synchronous caller |
| Start controlled acquisition | Register the claim stop action. A positive pool timeout caps the remaining send budget. A zero pool timeout allows a single immediate capacity check and preserves cancellation and the send deadline during setup. | Same claimant |
| Pinned member full, ordinary claim | Register the waiter under generic `claimLock`, then release it before waiting on the attempt’s semaphore. | Same claimant |
| Pinned member full, limited send | Yield the rate turn and wait on the registration’s change revision. Recheck room and remaining time before resuming the rate wait. | Same claimant |
| Cancellation or mail-send deadline | SJM's stop registration calls the fresh `ClaimControl`; its cooperative handlers wake the waiter and, during preparation, abort its transport | Cancellation requester or deadline worker; an already-stopped registration fires on the registering thread |
| Resource prepared | Detach/fence acquisition handlers outside generic bookkeeping; under `claimLock`, `ClaimControl.handOffUnlessCancelled()` decides whether ownership can transfer | Claimant |
| Claim returns after engine shutdown began | Recheck `claimsOpen`, invalidate the returned lease and fail instead of publishing it | Claimant |
| Successful claim | Add the lease to `activeLeases`; the SJM acquisition registration is closed before installing the lease-specific registration | Claimant |

If cancellation won during handoff, `MailSendControl.onStop()` immediately invokes the lease action.
`LifecycleDelegatingTransportImpl` captures the Session and transport before installing that action. Even if the
disposal worker clears the pool object before pickup, the borrower can finish the stop check, remove engine
tracking and await disposal. Failure while building the bridge leaves cleanup with the bridge. Failure while
reading an already returned bridge leaves it with `AcquiredMailTransport`. Each exit signals the lease once.

### A late deadline on a pinned email

```mermaid
sequenceDiagram
    participant S as Pinned sender
    participant P as SMTP provider
    participant D as Deadline worker
    participant L as Lease
    S->>L: Bind this email's stop registration
    S->>P: Submit email
    P->>P: Receive final 250
    D->>L: Request abort before the caller resumes
    L->>L: Invalidate this generation
    L->>P: Abort connection and schedule disposal
    P-->>S: Return the accepted result
    S->>L: Retire this registration
    S->>L: End callback and await disposal
    Note over S,L: A new borrower gets a different transport
```

Calling the raw abort action alone could leave the lease reusable. A later borrower would then try to reconnect
an already aborted transport and might record a false outage. The [loopback test](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PinnedConnectionAbortTest.java)
holds the accepted reply through socket closure and checks which server receives the next two messages.

## Lease: only one terminal transition wins

These names **are the actual `SmtpTransportLease.State` enum**. They describe ownership, not SMTP acceptance or physical-disposal completion.

```mermaid
stateDiagram-v2
    [*] --> ACTIVE
    ACTIVE --> RELEASED: release wins CAS
    ACTIVE --> INVALIDATED: invalidate wins CAS
    ACTIVE --> INVALIDATED: abort request wins CAS before touching socket
    RELEASED --> INVALIDATED: underlying healthy release throws
    RELEASED --> RELEASED: later release, invalidate or abort is ignored
    INVALIDATED --> INVALIDATED: later terminal requests are ignored
```

| Event | Guard, side effect and next boundary | Acting thread |
|---|---|---|
| Healthy ordinary send finishes | Fence the SJM stop registration, then call `lease.release()`; only `ACTIVE → RELEASED` returns the resource for reuse | Send worker/caller |
| Stop arrives while the lease is active | `ACTIVE → INVALIDATED` CAS happens **before** the provider abort; then invalidate the generic pool object | Stop-action thread |
| Send fails, except the recognized compatibility-failure route below | Request physical abort when supported, fence the stop registration, invalidate and await disposal; preserve an existing primary failure if cleanup also fails | Send worker/caller |
| The current preparation or submission reports a recognized `MailTransportCompatibilityException` | The unsupported payload leaves an otherwise healthy connection reusable. An earlier failure requiring invalidation still wins at close. | Send worker/caller |
| Release races with a stop already in flight | Fencing waits for the stop action; if the lease is invalidated, release cannot return it healthy and SJM waits for disposal | Send worker/caller |
| Release itself throws | Upstream changes the lease to `INVALIDATED`, requests invalidation and rethrows; SJM waits for disposal before propagating the release failure, suppressing any additional disposal failure | Releasing thread |
| Late handle from an old lease | CAS sees a terminal state; no abort action runs against a new borrower | Any caller retaining that old handle |

`INVALIDATED` is visible before provider abort and disposal have finished. Conversely, `RELEASED` can become visible before `claimedTransport.release()` has finished its work. Do not use the enum as a completion notification. When an application catches several failures inside one callback, see the [retained lease health and handoff rules](10-connection-failover.md#retained-scopes-and-shutdown).

## Lock and signal ownership

| Identity | Exact state or operation protected | Important boundary |
|---|---|---|
| SJM `BatchTransportEngine.lifecycleMonitor` | `clusterSettings`, membership snapshots in `registeredSessions`, `deadlineClusters`, `claimsOpen`, `shutdownStarted` and admission of a returned lease into `activeLeases` | Provider deadline checks and the blocking claim run outside this monitor. Upstream pool registration and shutdown delegation still occur inside it. |
| SJM `activeLeases` concurrent set | Concurrent additions, removals and shutdown snapshots | Removals happen in `finally`. It is bookkeeping, not the exclusive-ownership arbiter. |
| SJM `MailSendControl`/`Registration` monitors | Stop reason and the registration's running-action fence | Stop callbacks run outside the control and registration monitors; closing may wait for an in-flight callback. See [registration](05-stop-registration.md). |
| SMTP lease `AtomicReference<State>` | One lease generation's terminal ownership transition | No lease monitor. Winning abort consumes the generation before any physical side effect. |
| Cluster `RegistryLock` | One lock per `ResourceClusters` instance covers the cluster map and its member maps. | A key can look up an existing member without acquiring the maps in reverse order during removal. Reject reentrant changes before taking the selection or initialization lock. Release the registry before invoking factories or preparing resources. |
| Cluster `selectionLock` | Strategy collection creation/reconciliation and load-balancing callbacks | `cycle()` takes selection then the pool-registry lock for its snapshot; it releases selection before claiming the chosen pool. A custom strategy can still block its own caller. |
| Cluster `ResourcePool.initializationLock` and its object monitor | Single pool-factory invocation; publication/retirement of `pool`, `retired`, `initializing` | Factory execution holds initialization, not registry; `beginInitialization()`/`finishInitialization()` briefly acquire the object monitor. Retirement includes late initialization. |
| Generic `claimLock` | Available/reserved/claimed membership and counts, waiter registration, handoff, release/invalidation bookkeeping | Never held across allocator callbacks, availability waits or the controlled failed-claim disposal join. |
| Generic `waitingClaims` monitor | Registering a waiter and sealing new waits at shutdown | Changes to the list take `claimLock` first. Shutdown sets the flag and wakes registered claimants under the list monitor alone. It never waits for `claimLock` there. |
| Generic `allocatorLock` | Serialized allocate, reuse preparation and deallocate-for-reuse callbacks | Obtained after releasing `claimLock`; provider checks/connect can block here. |
| Generic `deallocateLock` and disposal condition | Disposal queue and wake-up of its deallocator | `queueInvalidated()` holds `claimLock` then `deallocateLock`; provider final close occurs outside these bookkeeping locks. |
| Upstream `ClaimControl` monitor | One-shot `cancellationRequested`, handler list, atomic cancellation-versus-handoff decision | Handoff takes generic `claimLock` then this monitor; cancellation snapshots handlers here but runs them after leaving it. |
| Upstream `ClaimControl.Registration` monitor | Handler active state and the complete cooperative handler invocation | Unlike SJM's registration, upstream runs the handler while holding this registration monitor. Detach fences it before handoff, outside generic bookkeeping. |
| Upstream `AllocationContext.registrations` monitor | Registered handlers and `handlersDetached` | Detach snapshots here, then closes registrations outside it. |
| Per-claim semaphore | Availability/cancellation wake-up permits | Waiting releases generic bookkeeping; signaling is not ownership transfer. The claimant must recheck and compete for a reservation. |

`PoolCallbackScope` marks only the dynamic extent of physical pool work on this thread. Ownership stays with the registration and lease. The socket-factory binding is [transport-specific](07-angus-transport-abort.md).

### Checking while borrowing

The [diagnostic guard](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running)
needs to know when this thread can return a pooled connection. A standalone batch operation,
an attachment read during an ordinary pooled send and the gap between two emails in a retained
batch can all run application code while a connection is on loan.

[PoolLeaseScope](../../modules/core-module/src/main/java/org/simplejavamail/api/internal/batchsupport/PoolLeaseScope.java)
keeps a count on the borrowing thread. `AcquiredMailTransport` increments it after a successful
claim, before inspecting the lease. If the handoff fails, the count falls again after cleanup.
Otherwise the first close decrements it after release or invalidation. `BatchTransportEngine` covers the
same interval for a standalone operation. Each exit runs in a `finally` block, including failed
cleanup. Requesting cancellation elsewhere does not return the connection on the borrower's behalf.

During a batch switch the replacement and the previous connection can coexist. Returning either
one still leaves the other on loan. Returning the last one removes the count. No Mailer or transport
is stored on the thread. Dedicated connections leave it unchanged. Keep this count separate from
`PoolCallbackScope` so borrowing a connection does not impose a physical pool worker's shutdown rules.

The guard also checks `PoolCallbackScope` independently. Suppose the pool calls a socket
factory to open the first connection. A health check takes the diagnostic lock and waits
for the pool. With one place it needs the reserved place. With two it can reserve the
second but still needs the allocator to finish opening the first. Calling a probe inside
the factory would wait for that health check in both cases. Reject the nested request
before taking a diagnostic lock, including during validation or disposal.

### Blocking points and lock order worth preserving

The main lock sequence is **reserve under bookkeeping → unlock → prepare under allocator serialization → unlock → fence cancellation handlers → hand off under bookkeeping**. The handoff may briefly nest `claimLock → ClaimControl`; invalidation nests `claimLock → deallocateLock`. No provider send or close belongs inside those nested regions.

For ordinary SJM sends, `signalTransportUsed()` and `signalTransportFailed()` are called after the transport adapter has released the SMTP monitor. Therefore their registration fence and disposal join do not hold that monitor while the abort/deallocator needs to finish. The join is conditional on the lease being `INVALIDATED`: a healthy release intentionally does not wait for eventual physical disposal.

Exceptional cleanup follows the same disposal boundary. If healthy release throws after invalidating the lease, `signalTransportUsed()` still waits for disposal before propagating the release failure. On the failed-send path, abort, invalidation and disposal can each fail: the first cleanup failure remains primary and later failures are suppressed onto it. A disposal failure therefore neither skips the wait nor replaces an earlier failure. `RoutedConnectionScope` attaches cleanup failure to an escaping send failure; retained callbacks use try-with-resources against their actual escaping exception, not a failure already handled by application code.

Under `lifecycleMonitor`, the SJM engine either admits a newly claimed lease or sees that shutdown won. It invalidates a late lease after leaving the monitor. `stopClaimsAndInvalidateActiveLeases()` also snapshots under the monitor and invalidates outside it. Direct invalidation leaves the optional monitor-independent abort separate. Arbitrary application callbacks can still delay shutdown.

### Race: cancel a waiter without touching the current borrower

```mermaid
sequenceDiagram
    participant A as Borrower A
    participant B as Claimant B
    participant P as Pool
    participant S as Stop requester
    A->>P: Own sole lease, wait for SMTP reply
    B->>P: No capacity, register availability waiter
    Note over B,P: Release selection or claim locks before waiting
    S->>P: MailSendControl invokes B's ClaimControl
    P->>P: Cancellation handler releases B's semaphore
    Note over S,P: Handlers execute on the signaling thread
    P-->>B: Cancellation observed, no lease handed off
    Note over A: A's socket was never B's to abort
    A->>P: Healthy release
    P-->>A: Same physical connection remains reusable
```

### Race: abort wins while a send is unwinding

```mermaid
sequenceDiagram
    participant S as Stop thread
    participant W as Send worker
    participant L as Lease generation
    participant D as Pool deallocator
    S->>L: CAS ACTIVE to INVALIDATED
    S->>L: Close tracked socket, enqueue invalidation
    Note over W: SMTP failure unwinds, SMTP monitor released
    W->>W: Close stop registration, fence in-flight action
    W->>L: Invalidate again (already terminal)
    W->>D: Await invalidated object's disposal
    D->>D: Provider close, complete disposal stage
    D-->>W: Disposal settled
    W->>W: Notify observer or hand it off, complete result
    Note over W: Observer may now make a pool-size-one reentrant send
```

The deallocator may run concurrently with the original send unwinding; it can need the SMTP monitor. That is why the wait is after the adapter returns, not inside its send monitor.

## Invariants and scope boundaries

Removing an entry from engine tracking can precede physical disposal. A caller returning an invalidated lease
still waits for acknowledgement. The worker settles independently requested completion views separately so
a broken observer cannot strand other borrowers. Each observer must return without waiting on sibling views.
If the scope must close a dedicated connection or await an invalidated lease's disposal, a failure belongs to the scope. It has no single email receipt.
An existing send or callback failure remains primary and carries the cleanup failure as suppressed.

- Acquisition cancellation cannot revoke an already handed-off resource; lease cancellation is a separate generation-bound capability.
- An aborted lease cannot become reusable. A stale handle cannot abort the next borrower, even when that borrower gets the same `Transport` instance.
- Ordinary pooled-send notification happens after healthy release or invalidated-disposal settlement, including exceptional release and invalidation paths. Cleanup failure can still fail the send or be attached to its existing failure; disposal acknowledgement is not a success guarantee.
- A confirmed SMTP acceptance is a fact about that submission. Invalidating its transport afterwards does not retract it and does not establish delivery to an inbox.
- A timed cluster claim validates every Session it could select. The engine reads the membership snapshot, releases its monitor and asks each live member to check physical abort support. Only the same snapshot can authorize the claim and mark the cluster for future deadline checks. Adding or removing a member replaces that cluster's snapshot, even if a replacement uses the same Session. A changed snapshot requires a fresh pass within the original deadline.
- When a marked cluster gains a member, the first registration pass requests the check without publishing the Session, observer or allowance. Provider lookup and close run outside both the batch module and engine monitors. The second pass checks the current allowance owner before registering the pool and binding its allowance. [Selection tests](../../modules/batch-module/src/test/java/org/simplejavamail/internal/batchsupport/BatchTransportSelectionTest.java) hold a provider check open while another cluster selects, add a member during validation and reuse the same Session after retirement.
- The standalone `BatchTransportExecutor` shares this lease engine but is not automatically instrumented with Mailer observers or `MailSendControl`; ordinary facade operations pass no send control.
- Without configured failover, `sendMailsInSimpleBatch` and `withOpenConnection` own one dedicated direct transport. With failover, `FailoverSharedSends` retains the acquired destination's pool lease when the optional module is present, or a direct connection without it. Both shapes notify for each reached email while the shared connection stays in scope. Simple batch uses one send budget; open-connection opening and each email have separate budgets. See [SendMailsInSimpleBatchClosure][simple-batch], [SendMailsWithOpenConnectionClosure][open-connection] and [connection failover](10-connection-failover.md#retained-scopes-and-shutdown).
- Cancellation is a functional signal, not `Thread.interrupt()`. A real interrupted acquisition is a separate path: `BatchTransportEngine` restores the interrupt flag and wraps the cause.
- Custom token suppliers, allocators, DNS, provider code and cleanup can be non-cooperative. A stop request does not promise an immediate completed result, nor permit handing off a late resource after cancellation wins.

## Regression evidence and remaining boundaries

These links identify actual assertions, not a claim that every possible interleaving has been enumerated.

| Test method | What it establishes |
|---|---|
| [MailSendExecutionControlTest][execution-tests] — `poolAcquisitionCanBeCancelledWithoutAbortingItsCurrentBorrower()` | Waits until a worker is in `ResourcePools.awaitAvailability` or `ClaimAttempt.awaitAvailability`, then cancels. The owner remains pending, later succeeds, and another send reuses its single connection; the cancelled claimant submits nothing. |
| Same class — `simultaneousHealthyLeasesAreUnaffectedByOneAbortedLease()` | Cancels a blocked send alongside twelve others with a four-connection limit; healthy receipts retain their own recipient addresses. |
| Same class — `aPoolSizeOneObserverCanSendAgainAfterTheCancelledLeaseIsDisposed()` | A failure observer synchronously sends another email with pool size one and obtains `ACCEPTED` before the original result completes. It exercises the completion/reuse ordering; it is not a standalone direct assertion on every disposal-stage transition. |
| Same class — `cancellationAbortsThePooledAttemptAndTheNextLeaseHasFreshFacts()` | Blocks greeting, EHLO, AUTH, MAIL, RCPT, DATA and final response; checks exact observer failure/receipt identity, fresh subsequent recipient facts and harmless repeated/late cancellation. |
| [BatchTransportExecutorTest][batch-tests] — `failedAsyncOperationsWakeAlreadyWaitingAttempts()` | Confirms the second caller has reached the upstream wait before the first fails; the waiter obtains a replacement transport for core sizes zero/one, sticky/non-sticky selection and connection/recipient failures. |
| [PoolIdleExpiryTest](../../modules/batch-module/src/test/java/org/simplejavamail/internal/batchsupport/PoolIdleExpiryTest.java) | Holds a lease past the idle threshold, reuses the same connection, and checks that each healthy return restarts idle time. Separate cases cover creation-age retirement and asynchronous replacement at core size. |
| [LifecycleDelegatingTransportImplTest][cleanup-tests] — `failedReleaseWaitsForInvalidatedDisposal()` / `failedInvalidationStillWaitsForDisposal()` | Latches the disposal wait after release or invalidation throws; the cleanup call remains pending until disposal settles. Healthy release does not wait for eventual disposal. |
| Same class — `disposalFailureDoesNotReplaceReleaseFailure()` / `disposalFailureDoesNotReplaceInvalidationFailure()` / `abortFailureRetainsBothInvalidationAndDisposalFailures()` | Runtime exceptions and errors retain the first cleanup failure and suppress later failures. A separate regression guards against self-suppression. |
| [SMTP 5.2.0 SmtpLeaseCancellationTest][lease-tests] — `aDelayedHandleFromAnOldLeaseCannotAbortTheNextBorrower()` / `releaseAndAbortRaceHasExactlyOneWinner()` | A latched stale handle cannot affect the next borrower; sixty release-versus-abort races have one terminal winner and the corresponding abort count. |
| Same upstream class — `disposalAcknowledgementWaitsForCleanupAndRetainsFailure()` | Blocks final close, observes pending disposal, then checks its cleanup failure; cancelling a detached stage cannot cancel real cleanup. |
| [SMTP 5.2.0 SmtpClaimCancellationTest][claim-tests] — `cooperativePreparationAbortExitsTheOperationAndDisposesBeforeReturning()` / `cancelledPreparationWaitsForPartialTransportDisposal()` | Controlled connect/readiness cancellation closes the resource before claim settlement; a deliberately blocked partial-resource close keeps settlement pending. |
| [FailoverProxyContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverProxyContractTest.java) | Nonzero-core authenticated-proxy sends stay on a healthy primary and reuse its lease. A genuine proxied setup failure still opens the configured alternative. |

The finite race test is not exhaustive scheduling verification. Provider-independent support still depends on an honest abort capability, and these tests do not turn blocking third-party callbacks into preemptible code.

[engine]: ../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchTransportEngine.java
[delegate]: ../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/LifecycleDelegatingTransportImpl.java
[settings]: ../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/PoolSettings.java
[acquired]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java
[simple-batch]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsInSimpleBatchClosure.java
[open-connection]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SendMailsWithOpenConnectionClosure.java
[execution-tests]: ../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendExecutionControlTest.java
[batch-tests]: ../../modules/batch-module/src/test/java/org/simplejavamail/batch/BatchTransportExecutorTest.java
[cleanup-tests]: ../../modules/batch-module/src/test/java/org/simplejavamail/internal/batchsupport/LifecycleDelegatingTransportImplTest.java
[lease]: https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/SmtpTransportLease.java
[allocator]: https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/TransportAllocator.java
[smtp-cluster]: https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/SmtpConnectionPoolClustered.java
[clusters]: https://github.com/bbottema/clustered-object-pool/blob/5.2.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourceClusters.java
[pools]: https://github.com/bbottema/clustered-object-pool/blob/5.2.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourcePools.java
[resource-pool]: https://github.com/bbottema/clustered-object-pool/blob/5.2.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourcePool.java
[generic]: https://github.com/bbottema/generic-object-pool/blob/2.9.0/src/main/java/org/bbottema/genericobjectpool/GenericObjectPool.java
[claim-attempt]: https://github.com/bbottema/generic-object-pool/blob/2.9.0/src/main/java/org/bbottema/genericobjectpool/ClaimAttempt.java
[claim-control]: https://github.com/bbottema/generic-object-pool/blob/2.9.0/src/main/java/org/bbottema/genericobjectpool/ClaimControl.java
[allocation-context]: https://github.com/bbottema/generic-object-pool/blob/2.9.0/src/main/java/org/bbottema/genericobjectpool/AllocationContext.java
[lease-tests]: https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/test/java/org/simplejavamail/smtpconnectionpool/SmtpLeaseCancellationTest.java
[claim-tests]: https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/test/java/org/simplejavamail/smtpconnectionpool/SmtpClaimCancellationTest.java
