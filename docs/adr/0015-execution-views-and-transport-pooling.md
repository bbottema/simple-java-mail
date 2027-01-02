# ADR 0015: Explicit execution views over shared Mailer resources

- Status: Accepted, recorded retrospectively
- Decision recorded: 2026-09-16; not the original decision date
- Applies to: `codex/10.0.0`, including unreleased execution views
- Implementation status: Existing pooling architecture and implemented, unreleased 10.0.0 API
- Amendment accepted 2026-12-23: [How pool time counts](#how-pool-time-counts) when a sender has to regain its allowance. Implemented under [#989](https://github.com/bbottema/simple-java-mail/issues/989).
- Amendment: [ADR 0047](0047-predictable-mail-execution.md) (2026-12-16) clarifies listener ownership and selection between visits.

## Context

A send has two independent choices: where the operation executes, and which SMTP connection it uses. Historically, a Mailer-wide async default made the first choice invisible at the call site. A method returning a future could already have sent the message synchronously; boolean overloads exposed the setting without explaining it. Separately, creating a connection for every message repeated SMTP connection and authentication work, even when many messages went to the same server.

These concerns must remain separate. Selecting synchronous execution does not disable connection pooling, and using asynchronous execution must not require the optional batch module. A new public view must not become a second Mailer with a different executor, pool registration or shutdown obligation.

## Standalone scheduling failure retirement (accepted 2 November 2026)

Retire unstarted standalone work after an executor scheduling Error without changing borrowed-executor ownership or Error propagation. ADR 0016 defines the lifecycle accounting correction for released behavior under #956.

## Decision

Require `mailer.sync()` or `mailer.async()` at the operation call. Both are cached immutable views of one owning `MailerImpl`. A single synchronous send returns its `MailSubmissionReceipt`. An asynchronous send returns a `MailSubmission`, a `MailSend<MailSubmissionReceipt>` with a [detached outcome for that email](0012-terminal-send-observation.md#an-individual-asynchronous-send-owns-its-outcome-accepted-14-december-2026). A caller interested only in completion may ignore the receipt. Remove the Mailer-wide async default, boolean-mode overloads and separate receipt-specific families without deprecated forwarding aliases.

Keep simple batches lazy, sequential and first-failure-stopping. Their return values describe batch completion, not an accumulated receipt history. The scoped `MailSender` remains synchronous and uses the same receipt-returning `sendMail(Email)` vocabulary as the synchronous view. Callers may ignore its receipt; a separate receipt-specific send method adds no behavior. Views delegate to the existing preparation, admission, control, outcome and cleanup machinery, preserving receipt identity and failure behavior.

Route SMTP transport acquisition through the optional batch module when it is present; otherwise use a directly owned Session transport. The batch bridge owns pool registration, acquisition and shutdown, while the Mailer owns asynchronous scheduling. Reusable transports are exclusive leases, released after success and invalidated after failure. A batch or open-connection callback can keep one transport for its own scope; it does not expose a transport for unrestricted concurrent use.

### Simple-batch setup cleanup (accepted 8 November 2026)

A simple batch owns its dedicated Transport as soon as the supplied Session returns it, before per-operation lifecycle-adapter setup.
If adapter discovery, construction or abort-action creation fails, close that Transport and propagate the original failure, retaining any
secondary close failure as suppressed. After successful setup, keep the abort registration active through Transport close and detach it
afterward. Preserve the existing send loop, provider-discovery lifetime, connection semantics and later cancellation/receipt facts.
This clarification completes the unreleased lifecycle integration under [#726](https://github.com/bbottema/simple-java-mail/issues/726),
with [ADR 0007](0007-provider-neutral-mime-boundary.md#provider-discovery-lifetime-749) retaining per-operation provider construction.

### Authentication belongs to a pool registration (accepted 5 November 2026)

The SMTP pool manager's existing `registerResourcePool` API accepts an explicit nullable OAuth token supplier alongside a
registration's ordinary defaults or explicit expiration/core/max choices. A supplier selects OAuth; a null supplier selects
ordinary Jakarta Mail Session authentication. These explicit overloads do not consult legacy pool OAuth alias properties.
Existing registration overloads and implicit claims retain their property-based compatibility behavior, so ordinary callers
need no new authentication object or registration step. The constructors still receive pool settings rather than a first Session.

Bind the choice to the exact `(clusterKey, Session)` pool registration and its allocator lifetime. Preserve the Session's
properties, ordinary duplicate-registration rules and independent bindings for separate clusters. A failed registration must
not change an existing pool's credentials, and a retiring allocator cannot read a replacement registration's supplier.
Actual resource retirement releases manager-owned registration/callback state without closing an application-owned callback.
A caller deliberately retaining an old selection, lease or resource can retain the old registration and its callback by ordinary
reachability; retirement prevents further pool claims through stale selections and does not promise heap erasure through retained handles. Register the choice
before the first claim; this adds no live account rotation or reauthentication of connected transports.

Resolve tokens at physical connection establishment or reconnection, including configured eager allocation, while connected
reuse retains the same authentication. Supplier failure and null/blank results fail preparation without credential fallback.
Keep provider-owned username/TLS resolution, original failure causes, cancellation and lease/disposal ownership. Do not invoke
application callbacks under pool bookkeeping locks or expose tokens in diagnostics.

SJM passes its current optional token source through its core-owned batch boundary and uses the explicit overload even for
ordinary authentication. It no longer copies credentials into extra Session properties. Its application-facing APIs and
standalone batch ownership stay unchanged; ADR 0039 owns current credential selection. [SMTP Connection Pool #39](https://github.com/simple-java-mail/smtp-connection-pool/issues/39)
owns the additive supporting API, and [SJM #967](https://github.com/bbottema/simple-java-mail/issues/967) tracks integration for
unreleased 10.0.0. Acceptance records the contract; delivery is tracked separately in those issues.

Ordinary simple batches and `withOpenConnection` callbacks retain their dedicated, non-pooled connection behavior. Opting into [connection failover](0029-smtp-submission-failover.md) changes acquisition for those scopes: they follow the selected route and retain a lease when the batch module is available, or a direct connection otherwise. That lease occupies pool capacity until the scope releases it; release need not close the socket. A simple batch can replace its retained connection between untouched emails, while an open-connection callback stays pinned and runs once. Application work and sending-limit waits inside these scopes therefore keep the selected lease occupied. Waiting for another send that needs the same exhausted pool cannot make progress until that lease is released.

The standalone [BatchTransportExecutor](../../modules/batch-module/src/main/java/org/simplejavamail/batch/BatchTransportExecutor.java), delivered in [#698](https://github.com/bbottema/simple-java-mail/issues/698), exposes the same lease-engine implementation to applications using Jakarta Mail directly. Each facade owns its engine; it does not add another physical pool around the upstream SMTP pool. It registers caller-owned Sessions, lends one connected Transport only for the callback, releases it on a normal return, and invalidates it on an escaping exception or error. The raw lease stays private. The facade closes its own executor, while caller-supplied executors remain caller-owned and must keep making progress while graceful shutdown drains accepted work. Forced shutdown cannot forcibly stop arbitrary callback code. This ownership model avoids making standalone users depend on Mailer-specific configuration or observers.

Keep worker count, queue capacity and connection-pool capacity distinct. Cluster keys identify reusable routing groups. Different keys may have different pool defaults; Mailers sharing a key use the first configuration established for that cluster. The Mailer closes its owned executor and pool registration, while caller-provided executors remain application-owned. The drain and cancellation contracts are recorded in [ADR 0016](0016-bounded-async-admission-and-shutdown.md) and [ADR 0017](0017-deadlines-and-physical-cancellation.md).

That first-registration ownership lasts while the cluster is in use or still retiring resources. Once its final Session has been unregistered and disposal
has finished, the shared batch bridge forgets the empty upstream cluster and its settings. A later registration of the same key starts a fresh cluster.
Closing one member must not discard another member's settings, and a captured selection must never become a selection of a replacement registration.
The globally cached batch module must not accumulate metadata for every short-lived Mailer ever constructed.

The standalone shutdown clarification accepted on 22 October 2026 extends [ADR 0016](0016-bounded-async-admission-and-shutdown.md#standalone-batch-shutdown-accepted-22-october-2026)
to this facade: expose detached views of authoritative cleanup and reject blocking close from its own operations or workers before initiating
shutdown. The released shared-handle identity changes deliberately; graceful draining, forced escalation and borrowed-executor ownership remain.
Implementation and delivery are tracked by [#826](https://github.com/bbottema/simple-java-mail/issues/826) and [#827](https://github.com/bbottema/simple-java-mail/issues/827).

### Ownership of physical pool work (accepted 22 December 2026)

A connection can be created before the first send and disposed of after its last borrower has gone. Its physical lifetime
belongs to the exact pool registration, including the time between removal from selection and final disposal. The send
owns its lease and keeps its participating Mailers alive through required cleanup. A later borrower acquires its own rights.

[Relay key rotation](0048-tls-public-key-pinning.md#rotate-keys-by-replacing-the-mailer) uses this same lifetime.
Each new TLS connection uses the registration's captured pins, including during background allocation and retirement.

[Route preparation](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026)
precedes registration. A private route keeps its existing child-first registration order so the first
member still determines shared pool settings. Registration can start a worker before the next pool starts.

Generic Object Pool owns maintenance, allocation and disposal. Both workers must start successfully before eager allocation
can begin. A failed launch releases any worker already started. Once shutdown is visible, the pool owes callers a completion
with a live producer through the final disposal. A failure to create another thread cannot strand cleanup. Clustered Object
Pool carries worker creation settings into each pool and includes retiring registrations in aggregate shutdown. SMTP
Connection Pool owns provider setup, reuse checks, physical abort capability and transport closure. A failure before
handoff leaves cleanup with the layer that still owns the resource. Throwing from a callback cannot discharge that duty.

Pool shutdown waits for disposal attempts to finish. Each connection has its own disposal result. If the provider
fails to close one connection, that result records the failure and the pool continues draining. The aggregate shutdown
can still succeed. Both the Mailer and the standalone executor propagate a failure of the aggregate itself.
The Mailer also waits for individual disposal when returning an invalidated lease and preserves any failure on that path.

A registration has one initializer, even if a factory calls back on its own thread. When a later claimant finishes an
interrupted registration, it owes the same capacity signal or removal of the failed entry. Replacing a registration
under the same key gives the new registration a separate lifetime.

The batch module identifies when the current thread is doing physical work for an SJM pool. This includes publishing
the registration and starting its workers, the foreground claim, maintenance, provider cleanup and physical abort
on a cancellation thread. Use the registration's provider class
loader for maintenance and skip inheritance of application thread-local state. Keep send admission, credentials, progress
and callback execution separate. In particular, a maintenance callback grants no right to enter a draining Mailer.
The [blocking-close rule](0047-predictable-mail-execution.md#shutdown-inside-physical-pool-work) belongs to the SJM lifecycle owners.

The [connection-check rule](0016-bounded-async-admission-and-shutdown.md#connection-checks-while-holding-a-pooled-connection)
applies while a Mailer or standalone batch operation holds a pooled connection on its executing
thread. Keep it separate from the physical callback rule above. Ordinary use of a healthy lease
does not acquire the physical pool worker's shutdown restrictions.

### Check demand before background permission (accepted 1 January 2027)

Generic Object Pool owns whether another resource is needed to maintain its configured core size.
Check the allocated and pending counts before asking the application for permission to replenish.
A pool that already meets its core size, including a core size of zero, does not invoke that callback
merely because a maintenance poll ran. Expiration, disposal and foreground claims retain their lifetimes.

Release the capacity bookkeeping lock before invoking the callback. Another claimant can fill the gap
or shutdown can begin during that call, so recheck demand and shutdown before reserving capacity.
Keep the final permission check before allocation. A refusal releases any reservation it owns.
An already entered callback remains part of pool shutdown even if the demand disappears while it runs.

SJM owns recovery eligibility and the selected destination's connection requirements, including its
captured relay key policy. These checks remain before actual setup. The Mailer does not duplicate
the upstream capacity counters or infer shared-cluster demand from its own builder settings.
The first registration continues to own cluster sizing, and each concrete pool enforces that sizing.
This uses the existing maintenance workers and adds no public tuning option.

Verify the [decision and callback boundaries](0047-predictable-mail-execution.md#background-demand-and-permission)
with both a waiting foreground claimant and a retiring registration.

### Explicit executor tuning (accepted 19 October 2026)

An explicit worker count or keep-alive configures the Mailer's owned executor even without the batch module. This includes Java choices,
resets selecting a published value, and captured property choices. Preserve provenance independently of resolved values: absent choices retain
one worker with zero keep-alive without batch, and the existing ten-worker/batch defaults with batch. A caller-owned executor remains untouched.
Transport pooling still activates through the existing optional-module boundary; worker tuning neither enables nor disables pooling.

### Caller-supplied Session baseline

A supplied Jakarta Mail Session retains its connection configuration unless the application explicitly customizes those settings on the
Mailer builder or a factory lock requires a value. Do not apply ordinary SJM timeout, local-binding, EHLO or certificate-trust defaults to it.
A Session's historical transport-strategy marker can help identify its settings, but never transfers ownership to SJM. Standard `smtp` and
`smtps` protocol selection suffices to apply explicit connection customizations; an opaque protocol requires its provider's raw properties
instead of a silently ignored convenience setter. Configured additional Jakarta Mail properties retain their explicit overlay behavior.

Resolve both the connection overlay and the corresponding inspection snapshot before allocating resources, then apply the overlay only
after exclusive Session ownership is claimed. `OperationalConfig.getSessionTimeout()` reports a nullable common configured connect/read/write
timeout. Missing, unusable or different values have no common value; they must not be presented as SJM's default or as unlimited. Getters do
not rediscover settings or resolve provider defaults. This follows [ADR 0003](0003-immutable-configuration-snapshots.md); mandatory restrictions
remain subject to [ADR 0025](0025-factory-scoped-locked-configuration.md).

This distinction does not change proxy routing's documented override, managed-provider initialization, conversion-context ownership,
exclusive Session reuse, pooling or shutdown. A Session may be reused by another Mailer only after its former owner's successful shutdown.

The failed-construction clarification accepted on 7 November 2026 under [#969](https://github.com/bbottema/simple-java-mail/issues/969)
keeps the same exclusive claim through restoration of the caller's settings. Capture restoration state only after claiming ownership;
finish resource cleanup and restoration before releasing the Session for another build. A rejected claim cannot restore another owner's
state, and unresolved cleanup retains the claim. [ADR 0039](0039-explicit-configuration-resolution.md#supplied-session-failure-cleanup-accepted-7-november-2026)
owns the construction ordering. Successful shutdown continues to retain the settings of the Mailer that completed construction.

The complete-application clarification accepted later on 7 November 2026 under #969 makes every planned configuration change carry its
restoration obligation, including callbacks and removed provider selectors. A claimed Session whose relevant baseline changed since capture
is rejected before application. [ADR 0039](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026)
also reserves allowance rules for the complete owned route before resource construction; unresolved cleanup keeps dependent reservations.

### Native Session state and initialization (accepted 5 November 2026)

Keep the supplied Session, Authenticator, provider registrations and address mapping intact. Native sending can use an address mapping
without `mail.transport.protocol`; SJM protocol-specific interpretation and probing require an explicit effective declaration instead of
assuming SMTP. Protocol-independent message preparation and transparent native sending do not acquire that requirement. Direct OAuth
connections leave username resolution to the already selected provider.

An owned Session receives completed validated properties at creation. Constructor-consumed runtime objects remain borrowed: SJM does
not initialize or close application executors or socket factories during configuration capture. For Session-scoped event delivery,
`mail.event.executor` must already be configured when a caller creates its Session. Reject an ineffective late replacement before
activation, while allowing equivalent preconfigured choices and effective service-scoped overlays. Debug has public setters and is
applied with the selected destination installed before enabling it. Preserve exclusive ownership, rollback, cancellation, pool
registration and shutdown boundaries.

See [ADR 0038](0038-connection-configuration-conflicts.md#explicit-protocol-and-provider-selection-accepted-5-november-2026) for
declaration authority and [ADR 0039](0039-explicit-configuration-resolution.md#passive-session-capture-and-construction-order-accepted-5-november-2026)
for passive capture and construction order. [#969](https://github.com/bbottema/simple-java-mail/issues/969) tracks implementation and delivery.

### Captured TLS identity setting (accepted 30 October 2026)

`OperationalConfig.getVerifyingServerIdentity()` returns nullable `Boolean` construction data. Recognized raw Boolean and case-insensitive
`true`/`false` String settings, including inherited String properties, remain true or false. An absent or unusable setting, or an opaque
protocol, remains null. Null means unspecified; it does not establish that the provider disables identity verification. Do not ask a live
provider for its default, write a guessed value back to the Session, or follow later Session mutation. Library-created Sessions still report
the default actually applied by SJM. Explicit choices and locks retain their existing resolution and enforcement.

Replace the released primitive `isVerifyingServerIdentity()` inspection getter rather than keeping a Boolean shim that conflates absence
with false. Callers must recompile and handle all three results. The nullable `TlsConfig` getter continues to inspect stored choices; neither
getter proves the security of a live connection. Internal reconstruction omits unknown choices instead of turning them into explicit removal.
This is an inspection correction, not a TLS-policy change. [#925](https://github.com/bbottema/simple-java-mail/issues/925) tracks delivery for
unreleased 10.0.0; passive inspection follows [ADR 0031](0031-public-api-and-internal-construction.md).

### Independent socket timeout resolution (accepted 22 October 2026)

Apply [ADR 0003's per-operation choices](0003-immutable-configuration-snapshots.md#independent-socket-timeout-choices-accepted-22-october-2026)
independently at Session construction. An explicit read-timeout choice changes only the read setting of a supplied Session;
its connect and write baselines remain untouched unless selected separately. This holds for ordinary and historically SJM-marked
Sessions. Custom protocols keep their provider-specific raw-property route and reject unsupported SMTP convenience mappings.
Resolve and inspect overlays without mutating the supplied Session or allocating resources; apply them only after ownership is claimed.

`OperationalConfig.getConnectTimeout()`, `getReadTimeout()` and `getWriteTimeout()` describe the effective construction
settings as nullable `Duration` values. `getSessionTimeout()` is their common value only when all three are known and equal.
Missing or uninterpretable settings remain absent; inspection does not ask the provider for a guessed default or follow later
direct Session mutation. The supplied `ConnectionConfig` and its builder instead expose stored choices, including omissions.

This changes neither total-send deadlines nor timeout-resource ownership. Managed Angus write-timeout monitoring remains
shared per owned Session/protocol and stops after its last physical connection is disposed; supplied schedulers and caller
Sessions retain their existing ownership. [#845](https://github.com/bbottema/simple-java-mail/issues/845) tracks the unreleased
10.0.0 implementation and delivery of this clarification.

### Validate settings before creating pools

The batch module owns the pool constraints for both Mailer registration and the standalone pool API. Core size is non-negative, maximum size is positive, claim timeout and idle expiry
are non-negative, and optional creation-age expiry is positive. Zero retains its established meaning for each setting. Validate the effective
core/maximum pair after cluster overrides resolve; an intermediate setter order is not a completed configuration. Invalid settings must be
reported in Simple Java Mail terms before constructing pool resources, rather than accepted or diagnosed differently by an upstream pool.

Core configuration objects and the main builder only collect these choices. Property loading parses their numeric types, not pool semantics.
The existing `BatchModule.registerToCluster` boundary validates effective settings before engine initialization; it is not called when batch support
is absent. Unselected cluster settings and values replaced by selected-cluster overrides are not effective pool configuration and are not validated.
This preserves the optional-module ownership recorded in [ADR 0006](0006-optional-modules.md#feature-semantics-stay-with-the-feature-implementation).

### Idle expiry counts available time

The batch module uses `idleAgeMs()` to measure how long a connection has been available for reuse. Every healthy return
starts a new interval. Measuring from the last claim could retire a connection as soon as a long send returned it.
Zero disables idle expiry. Borrowing and returning a connection leave its creation age unchanged.

The pool checks available connections asynchronously. Either threshold can make a connection eligible for retirement,
even at core size. Neither interrupts an active lease. Core size is a target that the pool works toward in the background
when the destination allows it.

## Recorded reasoning and evolution

| Evidence | What it establishes |
| --- | --- |
| [Issue #198, reuse discussion](https://github.com/bbottema/simple-java-mail/issues/198#issuecomment-498060264) and [#214](https://github.com/bbottema/simple-java-mail/issues/214) | Connection reuse avoids repeated setup; multiple blocking transports permit concurrency; clustering supports multiple SMTP servers. The discussion explicitly avoided a large general-purpose dependency solely for caching and investigated a dedicated pooling module. Historical benchmark figures are workload-specific and some async measurements were later corrected; they are not performance guarantees. |
| [8fd76f0d](https://github.com/bbottema/simple-java-mail/commit/8fd76f0d55206c45dd853c24bfa91cbc1f3380fe), [bf6db367](https://github.com/bbottema/simple-java-mail/commit/bf6db367586207b611e86c1ad471e569fcdacf70) | Integration of SMTP Connection Pool and its cluster configuration into the regular API. |
| [a53ce99a](https://github.com/bbottema/simple-java-mail/commit/a53ce99a85219aa7831938d89b48af04f9b04af3), [c1a7ef2e](https://github.com/bbottema/simple-java-mail/commit/c1a7ef2efc8387ae0a6fa0871007ed126488af00) | Executor ownership was recorded to avoid closing application resources or leaving owned threads alive; basic async support without batch was deliberately restored after a regression. |
| [#565 use case](https://github.com/bbottema/simple-java-mail/issues/565#issuecomment-2541400404), [resolution](https://github.com/bbottema/simple-java-mail/issues/565#issuecomment-4889806767), [bda44754](https://github.com/bbottema/simple-java-mail/commit/bda44754723e7f51480b7dc11f2e1e21d5d9b665) | Two SMTP servers needed different retained-connection limits. This changed defaults from process-wide behavior to cluster-key scope while preserving first-Mailer configuration within a cluster. |
| [#711](https://github.com/bbottema/simple-java-mail/issues/711), [implementation comment](https://github.com/bbottema/simple-java-mail/issues/711#issuecomment-5427968690), [e560795a](https://github.com/bbottema/simple-java-mail/commit/e560795a223704071da8b1c29483b52fbe1e2813) | The first 10.0.0 step added named sync/async methods while retaining the older configurable methods. Its reason was agreement between method name, return type and failure timing. |
| [#734](https://github.com/bbottema/simple-java-mail/issues/734), [completion comment](https://github.com/bbottema/simple-java-mail/issues/734#issuecomment-5652027411), [c132e07c](https://github.com/bbottema/simple-java-mail/commit/c132e07c268249ffd1897ad6e2195f7ea0f133f4) | The later accepted decision superseded that compatibility approach: require execution views, unify single-send receipts and deliberately migrate callers. Execution mode belongs to application code rather than a resource configuration default. |

The separation of execution policy from connection reuse is also visible in the current code. Treating it as a durable ownership rule is a retrospective architectural synthesis, rather than a claim that the entire rule was decided in one historical discussion.

## Alternatives and consequences

The additive named-method approach was actually implemented under #711 before #734 replaced it. Retaining it would preserve source compatibility but leave overlapping ways to select execution and request receipts. The chosen API requires recompilation and migration for 10.0.0, including removal of CLI `--mailer:async`; CLI commands use the synchronous view while daemon concurrency remains daemon-owned.

A connection per email is still the supported no-batch path. A single permanently shared transport would reduce resource bookkeeping but serialize every SMTP conversation and make routing and failure recovery harder; this is an analytical comparison, not a documented rejected proposal. Pooling adds lease, eviction and shutdown obligations, and changing a cluster key is a resource-policy decision, not simply a label change.

The views add no workers, connections or locks. Asynchronous admission can nevertheless wait for capacity; `async()` is not a promise of immediate return. Destination selection and ordinary governance/validation now run inside executor execution, so the actual selected member supplies its templates. This corrects the clustered ownership regression tracked in [#757](https://github.com/bbottema/simple-java-mail/issues/757), independently of enabling [failover](0029-smtp-submission-failover.md). Direct/caller-runs executors retain their own behavior. Connection reuse is not a promise of final delivery, and releasing a healthy lease is not physical socket disposal.

Managed Angus write timeouts follow that physical boundary, not executor or Mailer ownership. One internal Session/protocol controller
shares a lazy daemon scheduler across its live connections. The last connection disposal stops its generation; a later connection can
create another. A healthy lease return and raw-socket abort do not release a connection's reference. Clustered sends retain the selected
Session's controller, so closing an unrelated invoking Mailer cannot stop it. Supplied schedulers are never shut down by this mechanism.
See [scheduler ownership and races](../concurrency/07-angus-transport-abort.md#write-timeout-resource-ownership) and the guide's regression landmarks.

## Implementation anchors

[ADR 0030](0030-safe-bounded-mail-send-retries.md) records the retry extension implemented under #756. Ordinary async
backoff releases the send worker and connection while retaining one admitted operation; synchronous and intentional retained
scopes keep their execution ownership. Retries stay with the selected Mailer instead of restarting cluster or failover selection.

- [Mailer](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/Mailer.java), [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java), [MailerGenericBuilderImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerGenericBuilderImpl.java)
- [TransportRunner](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/TransportRunner.java), [BatchSupport](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchSupport.java), [PoolSettings](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/PoolSettings.java)
- [Execution-view implementation, #734](https://github.com/bbottema/simple-java-mail/issues/734), [pool claims and leases](../concurrency/06-pool-claims-and-leases.md)

## Connection conflict policy (accepted 24 October 2026)

ADR 0038 supersedes unconditional explicit-connection/proxy override wording with strict conflict rejection by default and an explicit override mode. Different explicit factory, raw, visible Session and Java declarations are checked at construction. A supplied Session still retains omitted settings; ordinary factory defaults do not automatically fill its gaps. Session ownership, execution views, pooling and shutdown retain their own contracts. See [ADR 0038](0038-connection-configuration-conflicts.md), accepted under [#867](https://github.com/bbottema/simple-java-mail/issues/867). Implementation is tracked separately from design acceptance.

## Shared layered resolution (accepted 26 October 2026)

ADR 0039 supplies shared selection for partial Mailer cluster settings over resolved operational defaults and for complete standalone batch cluster configurations. Preserve the distinction: omitted partial members inherit, explicit zero remains supplied, and a complete standalone configuration replaces the previous value as a whole. Registration, first-writer pool policy and borrowed executor ownership remain unchanged. See [ADR 0039](0039-explicit-configuration-resolution.md) and [#867](https://github.com/bbottema/simple-java-mail/issues/867).

## Authenticated proxy setup capacity (accepted 29 October 2026)

This section records the former bridge's capacity model. [ADR 0043](0043-direct-authenticated-socks-sockets.md) supersedes it on 2026-11-06 by removing setup workers and forwarding entirely. Direct authenticated sockets retain foreground-only acquisition, ordinary pool/retained transport ownership and the existing application-executor boundaries.

Application send workers, transport-pool leases and the authenticated SOCKS adapter's setup workers remain separate resource layers. An established tunnel does not retain a bridge setup worker; it transfers forwarding and final cleanup to its own lifetime under [ADR 0010](0010-authenticated-socks-bridge.md#setup-capacity-is-separate-from-established-forwarding-accepted-29-october-2026). This permits new setup while existing pooled or dedicated retained connections stay open. Simultaneous unfinished proxy setups have bounded admission, and ordinary refusal affects only the new peer. It adds no public tuning setting and does not change execution views, pool sizing, retained-scope behavior, client timeout authority or the existing established-write limitation. [#921](https://github.com/bbottema/simple-java-mail/issues/921) tracks the correction for unreleased 10.0.0.

## Admission and pool capacity

[ADR 0045](0045-capacity-signals-for-pull-based-dispatch.md#expose-capacity-through-a-view-on-the-running-mailer) groups live checks and listener registration under the cached `mailer.capacity()` view. It shares the initiating Mailer's resources and lifetime with `sync()` and `async()`. The batch module reports whether an eligible pool can accept a claim. Only the actual send advances load balancing and acquires the selected connection. If a selected registration retires before its allowance can be bound, report a capacity failure. A replacement using the same Session cannot supply the original registration’s allowance, and retirement gives no evidence that the relay failed. A direct reservation belongs to `mailer.async().sendReservation()` and works without pooling.

When a connection returns, borrowers compete for it. A sender waiting for rate allowance cannot reserve the next opening.
[ADR 0047](0047-predictable-mail-execution.md#progress-when-borrowing-a-connection) explains when a waiting borrower must make progress.

Each listener registration belongs to that Mailer and names one callback. A supplied send executor still owns its admission policy. A pooled Mailer using it can signal room in the pool without promising the executor will accept a task. When routing needs another member, retain the original membership and ask the pool to choose using current room. Pin the choice before applying that member’s templates. [Selection between visits](0047-predictable-mail-execution.md#10-freeze-membership-and-reconsider-room-at-each-selection)

### How pool time counts

Suppose borrowing a connection has a five-second limit and the send has twelve seconds left. The sender waits two seconds for
room, then four seconds for permission to send again. It has three seconds left to borrow and six seconds left overall.
This keeps a deliberate sending limit from triggering a pool timeout.

Keep the two existing uses of a positive pool timeout separate. Choosing an eligible member draws on the group's selection
limit. Once the destination is pinned and the sender starts borrowing, count the whole interval through acceptance of
a usable lease. Include provider capability checks, repeated membership validation, waiting for room, setup and pickup.
A connection that arrives too late still needs to be returned or disposed of. Add up the intervals across every missed
place in the same acquisition. A wake-up, a lost race or a return to the rate queue cannot restart either limit.

When only [sending allowance](0027-factory-scoped-sending-limits.md#when-the-selected-pool-fills-up) is holding the sender back,
the borrowing clock pauses. Resume it at the grant even if the worker has yet to run again. The [overall deadline](0017-deadlines-and-physical-cancellation.md#decision) keeps running through
both waits and setup. Measure elapsed intervals with a monotonic clock. Honor cancellation throughout. A missed place consumes
no additional connection attempt. A separate attempt authorized by the existing retry or failover policy keeps its usual limits.

An explicitly configured zero allows an immediate check for room. If the pool is full, do not wait for a return. If there is
room, the pool can still validate or open a connection within the remaining send and setup limits. Exhausting a positive
timeout ends the wait, with no extra immediate try.
