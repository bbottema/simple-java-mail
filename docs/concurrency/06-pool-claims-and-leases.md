# Pool claims and transport leases

This machinery lets one send stop waiting for, or using, a connection without taking that connection away from another send.

[Catalogue](README.md) · [Stop registration](05-stop-registration.md) · [Angus transport abort](07-angus-transport-abort.md)

## Where this fits

An ordinary send follows `MailConnectionRoute` → `RoutedConnectionScope.acquireConnection()` → `AcquiredMailTransport.acquirePooled()` → `BatchTransportEngine.claimSelected()` → the upstream SMTP/cluster/generic pools. The route first pins a registration without borrowing. After acquisition, `AcquiredMailTransport` owns the `LifecycleDelegatingTransportImpl` lease until cleanup returns it healthy or invalidates it. This page describes that path, not a new public send API.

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

The upstream links pin published SMTP Connection Pool **4.4.0**, Clustered Object Pool **4.4.0** and Generic Object Pool **2.6.0**. They include candidate traversal, claim attribution and background observation/gating; clustered 4.4.0 also retires disposed registrations. The [batch-module POM](../../modules/batch-module/pom.xml) is the source of truth for SJM's selected dependencies. See the [failover integration boundaries](../failover/architecture.md#6-pool-and-provider-integration-boundaries); these are no longer unpublished SNAPSHOT dependencies.

### Background setup has its own prerequisites

`DestinationConnectionObserver.isBackgroundConnectionAllowed()` combines recovery eligibility with the destination's ability to set up a connection independently. Refusal defers allocation before capacity reservation; it is not a failed SMTP attempt. A foreground claim remains available and starts its required resources normally.

Authenticated SOCKS keeps foreground-only acquisition, including after removal of the local bridge. A pool's configured core size does not make Mailer construction start proxy authentication or invoke application factories. Healthy pooled connections remain reusable. Anonymous SOCKS and direct SMTP keep normal background allocation, subject to recovery backoff. Logging-only and CustomMailer modes start no background SMTP connections.

The [authenticated SOCKS transport](../adr/0043-direct-authenticated-socks-sockets.md) owns its upstream socket directly. Existing custom-factory, supplied-Session, shutdown and recovery boundaries still apply; no proxy listener counter or forwarding lifetime participates in pool release.

## Session ownership before registration

Pool selection returns the selected Session, and `selectedOwner()` reads the Mailer owner from its Properties. If construction could replace that owner, a pooled send through the first Mailer could use the second Mailer's templates and validator. Each live Mailer therefore needs exclusive ownership of the Properties, even when two distinct Sessions share them.

`MailerImpl.claimSessionOwnership()` runs before changing properties, installing the MIME converter, configuring a proxy or registering a pool. The check-and-claim is atomic under the actual Properties monitor. That monitor protects only token claim/removal and converter retirement; configuration, pool callbacks, waits and network work run outside it.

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

## Acquisition: reserve, prepare, hand off

These are **derived phases**, not a Java enum. They summarize the controlled-claim route through the three upstream libraries. `ClaimAttempt`/`AllocationContext` carry the actual budget and cancellation checks.

```mermaid
stateDiagram-v2
    [*] --> Selecting
    Selecting --> Waiting: selected pool has no available capacity
    Selecting --> Preparing: reserve existing object or allocation slot
    Waiting --> Selecting: availability signal and claim still active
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
| Enter `BatchTransportEngine.claim()` | Check `claimsOpen`, cluster membership and sticky Session identity; for a timed send, require abort support for every registered Session in the cluster | Send worker, or synchronous caller |
| Start controlled acquisition | Register the claim stop action; use `min(send remaining budget, configured claim timeout)`; clustered layers narrow the same running budget rather than restarting it | Same claimant |
| No capacity | Record the waiter under generic `claimLock`; release it before waiting on the attempt's semaphore | Same claimant |
| Cancellation or mail-send deadline | SJM's stop registration calls the fresh `ClaimControl`; its cooperative handlers wake the waiter and, during preparation, abort its transport | Cancellation requester or deadline worker; an already-stopped registration fires on the registering thread |
| Resource prepared | Detach/fence acquisition handlers outside generic bookkeeping; under `claimLock`, `ClaimControl.handOffUnlessCancelled()` decides whether ownership can transfer | Claimant |
| Claim returns after engine shutdown began | Recheck `claimsOpen`, invalidate the returned lease and fail instead of publishing it | Claimant |
| Successful claim | Add the lease to `activeLeases`; the SJM acquisition registration is closed before installing the lease-specific registration | Claimant |

There is a small interval between acquisition handoff and lease registration. It is not an unobserved stop: `MailSendControl.onStop()` immediately invokes the newly registered lease action if the stop was already recorded.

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
| `MailSubmissionException` has `MailTransportCompatibilityException` as its cause | `AcquiredMailTransport.close()` selects `signalTransportUsed()` instead: return the otherwise healthy connection rather than invalidating it because the payload/provider combination is unsupported | Send worker/caller |
| Release races with a stop already in flight | Fencing waits for the stop action; if the lease is invalidated, release cannot return it healthy and SJM waits for disposal | Send worker/caller |
| Release itself throws | Upstream changes the lease to `INVALIDATED`, requests invalidation and rethrows; SJM waits for disposal before propagating the release failure, suppressing any additional disposal failure | Releasing thread |
| Late handle from an old lease | CAS sees a terminal state; no abort action runs against a new borrower | Any caller retaining that old handle |

`INVALIDATED` is visible before provider abort and disposal have finished. Conversely, `RELEASED` can become visible before `claimedTransport.release()` has finished its work. Do not use the enum as a completion notification.

## Lock and signal ownership

| Identity | Exact state or operation protected | Important boundary |
|---|---|---|
| SJM `BatchTransportEngine.lifecycleMonitor` | `clusterSettings`, identity-based `registeredSessions`, `deadlineClusters`, `claimsOpen`, `shutdownStarted`; admitting a returned lease into `activeLeases` | The actual blocking claim runs outside this monitor. Registration and upstream shutdown delegation still occur inside it; it is not universally an I/O-free monitor. |
| SJM `activeLeases` concurrent set | Concurrent additions, removals and shutdown snapshots | Removals happen in `finally`. It is bookkeeping, not the exclusive-ownership arbiter. |
| SJM `MailSendControl`/`Registration` monitors | Stop reason and the registration's running-action fence | Stop callbacks run outside the control and registration monitors; closing may wait for an in-flight callback. See [registration](05-stop-registration.md). |
| SMTP lease `AtomicReference<State>` | One lease generation's terminal ownership transition | No lease monitor. Winning abort consumes the generation before any physical side effect. |
| Cluster `ResourceClusters.registryLock` / `ResourcePools.registryLock` | Cluster/config registry and the selected cluster's pool registry respectively | Registry locks are released before generic-pool acquisition and resource preparation. |
| Cluster `selectionLock` | Strategy collection creation/reconciliation and load-balancing callbacks | `cycle()` takes selection then the pool-registry lock for its snapshot; it releases selection before claiming the chosen pool. A custom strategy can still block its own caller. |
| Cluster `ResourcePool.initializationLock` and its object monitor | Single pool-factory invocation; publication/retirement of `pool`, `retired`, `initializing` | Factory execution holds initialization, not registry; `beginInitialization()`/`finishInitialization()` briefly acquire the object monitor. Retirement includes late initialization. |
| Generic `claimLock` | Available/reserved/claimed membership and counts, waiter registration, handoff, release/invalidation bookkeeping | Never held across allocator callbacks, availability waits or the controlled failed-claim disposal join. |
| Generic `allocatorLock` | Serialized allocate, reuse preparation and deallocate-for-reuse callbacks | Obtained after releasing `claimLock`; provider checks/connect can block here. |
| Generic `deallocateLock` and disposal condition | Disposal queue and wake-up of its deallocator | `queueInvalidated()` holds `claimLock` then `deallocateLock`; provider final close occurs outside these bookkeeping locks. |
| Upstream `ClaimControl` monitor | One-shot `cancellationRequested`, handler list, atomic cancellation-versus-handoff decision | Handoff takes generic `claimLock` then this monitor; cancellation snapshots handlers here but runs them after leaving it. |
| Upstream `ClaimControl.Registration` monitor | Handler active state and the complete cooperative handler invocation | Unlike SJM's registration, upstream runs the handler while holding this registration monitor. Detach fences it before handoff, outside generic bookkeeping. |
| Upstream `AllocationContext.registrations` monitor | Registered handlers and `handlersDetached` | Detach snapshots here, then closes registrations outside it. |
| Per-claim semaphore | Availability/cancellation wake-up permits | Waiting releases generic bookkeeping; signaling is not ownership transfer. The claimant must recheck and compete for a reservation. |

There is no pool/lease `ThreadLocal` in this slice. The socket-factory binding is [transport-specific](07-angus-transport-abort.md).

### Blocking points and lock order worth preserving

The main lock sequence is **reserve under bookkeeping → unlock → prepare under allocator serialization → unlock → fence cancellation handlers → hand off under bookkeeping**. The handoff may briefly nest `claimLock → ClaimControl`; invalidation nests `claimLock → deallocateLock`. No provider send or close belongs inside those nested regions.

For ordinary SJM sends, `signalTransportUsed()` and `signalTransportFailed()` are called after the transport adapter has released the SMTP monitor. Therefore their registration fence and disposal join do not hold that monitor while the abort/deallocator needs to finish. The join is conditional on the lease being `INVALIDATED`: a healthy release intentionally does not wait for eventual physical disposal.

Exceptional cleanup follows the same disposal boundary. If healthy release throws after invalidating the lease, `signalTransportUsed()` still waits for disposal before propagating the release failure. On the failed-send path, abort, invalidation and disposal can each fail: the first cleanup failure remains primary and later failures are suppressed onto it. A disposal failure therefore neither skips the wait nor replaces an earlier failure. `RoutedConnectionScope` attaches cleanup failure to an escaping send failure; retained callbacks use try-with-resources against their actual escaping exception, not a failure already handled by application code.

The SJM engine's post-claim shutdown check invalidates the late lease under `lifecycleMonitor`, but does not join disposal there. `stopClaimsAndInvalidateActiveLeases()` closes admission and snapshots under the monitor, then invalidates outside it. Its direct invalidation is not the same as requesting the optional monitor-independent abort, and does not forcibly stop arbitrary operation callbacks.

### Race: cancel a waiter without touching the current borrower

```mermaid
sequenceDiagram
    participant A as Borrower A
    participant B as Claimant B
    participant P as Pool
    participant S as Stop requester
    A->>P: Own sole lease, wait for SMTP reply
    B->>P: No capacity, register availability waiter
    Note over B,P: claimLock released before semaphore wait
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

- Acquisition cancellation cannot revoke an already handed-off resource; lease cancellation is a separate generation-bound capability.
- An aborted lease cannot become reusable. A stale handle cannot abort the next borrower, even when that borrower gets the same `Transport` instance.
- Ordinary pooled-send notification happens after healthy release or invalidated-disposal settlement, including exceptional release and invalidation paths. Cleanup failure can still fail the send or be attached to its existing failure; disposal acknowledgement is not a success guarantee.
- A confirmed SMTP acceptance is a fact about that submission. Invalidating its transport afterwards does not retract it and does not establish delivery to an inbox.
- A timed cluster claim validates **all** its registered Sessions, because non-sticky selection may choose a Session other than the Mailer's own. Future registrations into that marked cluster must also support abort.
- The standalone `BatchTransportExecutor` shares this lease engine but is not automatically instrumented with Mailer observers or `MailSendControl`; ordinary facade operations pass no send control.
- Without configured failover, `sendMailsInSimpleBatch` and `withOpenConnection` own one dedicated direct transport. With failover, `FailoverSharedSends` retains the acquired destination's pool lease when the optional module is present, or a direct connection without it. Both shapes notify for each reached email while the shared connection stays in scope. Simple batch uses one send budget; open-connection opening and each email have separate budgets. See [SendMailsInSimpleBatchClosure][simple-batch], [SendMailsWithOpenConnectionClosure][open-connection] and [connection failover](10-connection-failover.md#retained-scopes-and-shutdown).
- Cancellation is a functional signal, not `Thread.interrupt()`. A real interrupted acquisition is a separate path: `BatchTransportEngine` restores the interrupt flag and wraps the cause.
- Custom token suppliers, allocators, DNS, provider code and cleanup can be non-cooperative. A stop request does not promise an immediate completed result, nor permit handing off a late resource after cancellation wins.

## Regression evidence and remaining boundaries

These links identify actual assertions, not a claim that every possible interleaving has been enumerated.

| Test method | What it establishes |
|---|---|
| [MailSendExecutionControlTest][execution-tests] — `poolAcquisitionCanBeCancelledWithoutAbortingItsCurrentBorrower()` | Waits until a worker is in upstream `ClaimAttempt.awaitAvailability`, then cancels. The owner remains pending, later succeeds, and another send reuses its single connection; the cancelled claimant submits nothing. |
| Same class — `simultaneousHealthyLeasesAreUnaffectedByOneAbortedLease()` | Cancels a blocked send alongside twelve others with a four-connection limit; healthy receipts retain their own recipient addresses. |
| Same class — `aPoolSizeOneObserverCanSendAgainAfterTheCancelledLeaseIsDisposed()` | A failure observer synchronously sends another email with pool size one and obtains `ACCEPTED` before the original result completes. It exercises the completion/reuse ordering; it is not a standalone direct assertion on every disposal-stage transition. |
| Same class — `cancellationAbortsThePooledAttemptAndTheNextLeaseHasFreshFacts()` | Blocks greeting, EHLO, AUTH, MAIL, RCPT, DATA and final response; checks exact observer failure/receipt identity, fresh subsequent recipient facts and harmless repeated/late cancellation. |
| [BatchTransportExecutorTest][batch-tests] — `failedAsyncOperationsWakeAlreadyWaitingAttempts()` | Confirms the second caller has reached the upstream wait before the first fails; the waiter obtains a replacement transport for core sizes zero/one, sticky/non-sticky selection and connection/recipient failures. |
| [LifecycleDelegatingTransportImplTest][cleanup-tests] — `failedReleaseWaitsForInvalidatedDisposal()` / `failedInvalidationStillWaitsForDisposal()` | Latches the disposal wait after release or invalidation throws; the cleanup call remains pending until disposal settles. Healthy release does not wait for eventual disposal. |
| Same class — `disposalFailureDoesNotReplaceReleaseFailure()` / `disposalFailureDoesNotReplaceInvalidationFailure()` / `abortFailureRetainsBothInvalidationAndDisposalFailures()` | Runtime exceptions and errors retain the first cleanup failure and suppress later failures. A separate regression guards against self-suppression. |
| [SMTP 4.1.0 SmtpLeaseCancellationTest][lease-tests] — `aDelayedHandleFromAnOldLeaseCannotAbortTheNextBorrower()` / `releaseAndAbortRaceHasExactlyOneWinner()` | A latched stale handle cannot affect the next borrower; sixty release-versus-abort races have one terminal winner and the corresponding abort count. |
| Same upstream class — `disposalAcknowledgementWaitsForCleanupAndRetainsFailure()` | Blocks final close, observes pending disposal, then checks its cleanup failure; cancelling a detached stage cannot cancel real cleanup. |
| [SMTP 4.1.0 SmtpClaimCancellationTest][claim-tests] — `cooperativePreparationAbortExitsTheOperationAndDisposesBeforeReturning()` / `cancelledPreparationWaitsForPartialTransportDisposal()` | Controlled connect/readiness cancellation closes the resource before claim settlement; a deliberately blocked partial-resource close keeps settlement pending. |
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
[lease]: https://github.com/simple-java-mail/smtp-connection-pool/blob/4.4.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/SmtpTransportLease.java
[allocator]: https://github.com/simple-java-mail/smtp-connection-pool/blob/4.4.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/TransportAllocator.java
[smtp-cluster]: https://github.com/simple-java-mail/smtp-connection-pool/blob/4.4.0/smtp-connection-pool/src/main/java/org/simplejavamail/smtpconnectionpool/SmtpConnectionPoolClustered.java
[clusters]: https://github.com/bbottema/clustered-object-pool/blob/4.4.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourceClusters.java
[pools]: https://github.com/bbottema/clustered-object-pool/blob/4.4.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourcePools.java
[resource-pool]: https://github.com/bbottema/clustered-object-pool/blob/4.4.0/src/main/java/org/bbottema/clusteredobjectpool/core/ResourcePool.java
[generic]: https://github.com/bbottema/generic-object-pool/blob/2.6.0/src/main/java/org/bbottema/genericobjectpool/GenericObjectPool.java
[claim-attempt]: https://github.com/bbottema/generic-object-pool/blob/2.6.0/src/main/java/org/bbottema/genericobjectpool/ClaimAttempt.java
[claim-control]: https://github.com/bbottema/generic-object-pool/blob/2.6.0/src/main/java/org/bbottema/genericobjectpool/ClaimControl.java
[allocation-context]: https://github.com/bbottema/generic-object-pool/blob/2.6.0/src/main/java/org/bbottema/genericobjectpool/AllocationContext.java
[lease-tests]: https://github.com/simple-java-mail/smtp-connection-pool/blob/4.4.0/smtp-connection-pool/src/test/java/org/simplejavamail/smtpconnectionpool/SmtpLeaseCancellationTest.java
[claim-tests]: https://github.com/simple-java-mail/smtp-connection-pool/blob/4.4.0/smtp-connection-pool/src/test/java/org/simplejavamail/smtpconnectionpool/SmtpClaimCancellationTest.java
