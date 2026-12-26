# SMTP connection failover architecture

[Failover documentation](README.md) · [Concurrency mechanism](../concurrency/10-connection-failover.md) · [Design decision](../adr/0029-smtp-submission-failover.md)

This guide describes the current connection-failover implementation: its responsibilities, abstractions, ownership, routing boundaries and maintenance contracts. Keep it aligned with code changes together with the concurrency mechanism and shared infographic.

This guide describes the implemented recovery-state and resource-scope contracts. It supersedes the pre-refactor baseline and local-checkpoint notes. The [regression section](#10-regression-evidence-and-maintenance-verification) identifies maintained tests and verification boundaries; dated execution results remain in commit and CI history.

## Architectural overview

In the [execution hierarchy](../concurrency/README.md#execution-hierarchy), the initiating operation asks routing for a usable destination. A route search can end while the send or retained connection scope still has work to do. The [resource ownership graph](../concurrency/README.md#resource-ownership-graph) explains why two separate searches can compete for one lease or one due recheck. Each search applies its own policy to the shared facts. [ADR 0047](../adr/0047-predictable-mail-execution.md#why-these-boundaries) records the rationale.

The responsibilities have five distinct owners:

1. **Policy:** immutable rules describing permitted connection attempts and reconsideration intervals.
2. **Recovery:** factory-local observations about a configured destination, shared across operations.
3. **Routing:** an execution-local traversal that returns an acquired destination scope, under one deadline and cancellation control.
4. **Resources:** a common scope owns the transport and participating Mailer lifetimes.
5. **Per-email work:** `ReadyMailSend` owns one governed Email and reservation; retained connections prepare and reserve for each Email separately. Submission runs after routing returns.

The router's continuation catch surrounds only the final connection-acquisition method. Preparation occurs before that catch; MIME conversion and provider or CustomMailer invocation occur after the route returns. The call structure enforces connection-only failover even when application or provider code throws a similarly typed exception. No mutable submission-started flag is needed.

The common resource scope reduces duplicated cleanup, and `ReadyMailSend` moves per-email reservation and submission work out of `MailerImpl`. The main integration costs are the indirect association between a pooled Session and its owning Mailer, observation identity across the pool layers, and the different per-email lifetimes of ordinary and retained sends. These are the principal [deeper review seams](#11-deeper-implementation-review-seams).

## 1. Responsibilities in the onion

The [Inside a mail send infographic](../concurrency/assets/inside-a-mail-send.png) provides a useful responsibility map. Its rings describe execution layers, rather than a formal dependency-inverted onion architecture.

![Updated five-layer mail-send onion with connection failover](../concurrency/assets/inside-a-mail-send.png)

**Failover belongs principally around per-email sending and connection acquisition.** It chooses which destination enters the inner rings. The socket and SMTP adapter do not decide where an email goes next.

| Onion responsibility | Responsibility | Principal implementation |
| --- | --- | --- |
| **01 — Entry and supervision** | Admits the operation before destination-specific preparation, tracks use of delegated Mailers, and distinguishes borrowed from privately constructed failover Mailers. | `MailerImpl`, builders, `MailSendOperations` |
| **02 — Execution and control** | Runs selection, governance and validation inside the operation. All candidate visits share its cancellation and total deadline; delegated work stays on its executor. | `MailSendOperation`, `MailSendControl`, `MailSendAttempt` |
| **03 — Per-email send** | Returns an acquired scope before submission; separates per-email preparation/reservation from common connection and participant ownership. | `MailConnectionRoute`, `ReadyMailSend`, `RoutedConnectionScope`, `RoutedMailConnection`, `AcquiredMailTransport` |
| **04 — Connection pool** | Exposes finite candidate selection without borrowing; carries claim identity and its observer through acquisition, preserving setup evidence and background-replenishment permission. | `SelectedPoolTransport`, `BatchSupport`, `BatchTransportEngine`, upstream `AllocationContext` |
| **05 — SMTP and network** | Preserves narrowly typed setup evidence for SMTP `421` and empty EOF while Angus is connecting; owns SMTP submission and receipt production. | `ManagedAngusTransport`, `SmtpServiceUnavailableException` |
| **Outcome reporting across the rings** | Records connection attempts and cached skips inside one terminal email outcome and accumulates preparation across candidates. | `MailSendAttempt`, `MailSendDiagnosticsRecorder`, `MailSendConnectionStep` |
| **Configuration outside the execution rings** | Captures named definitions and route policy, enforces locks, and supplies matching Spring/CLI inputs; runtime recovery stays outside configuration snapshots. | `FactoryMailerRuntime`, `ConfiguredFailover`, `ConfigLoader`, Spring/CLI adapters |

The following UML view shows the principal collaboration, omitting forwarding classes and individual fields. Solid arrows indicate an association or retained dependency; dashed arrows indicate use.

```mermaid
classDiagram
    direction TB
    class MailerImpl {
        <<send orchestration>>
        executeEmailSend()
        prepareSelectedEmail()
    }
    class MailSendOperation {
        <<operation>>
        executeSync()
        schedule()
    }
    class MailSendControl {
        <<operation control>>
    }
    class MailConnectionRoute {
        <<execution local route>>
        execute()
    }
    class DestinationPreparation {
        <<interface>>
        prepare()
    }
    class FailoverPolicy {
        <<immutable value>>
    }
    class ConnectionRecovery {
        <<shared recovery state>>
        openVisit()
    }
    class RoutedConnectionScope {
        <<abstract resource owner>>
        acquireConnection()
        close()
    }
    class ReadyMailSend {
        <<one email and reservation>>
        prepare()
        sendAndClose()
    }
    class RoutedMailConnection {
        <<retained connection>>
        send()
    }
    class AcquiredMailTransport {
        <<resource owner>>
        acquire()
        send()
        close()
    }
    class BatchTransportEngine {
        <<pool adapter>>
    }
    class ManagedAngusTransport {
        <<provider>>
    }
    MailerImpl ..> MailSendOperation : starts one operation
    MailSendOperation --> MailSendControl : owns control
    MailerImpl ..> MailConnectionRoute : executes within operation
    MailConnectionRoute --> MailSendControl : shares control
    MailConnectionRoute --> FailoverPolicy : evaluates stage rules
    MailConnectionRoute ..> ConnectionRecovery : claims eligible visit
    MailConnectionRoute ..> MailerImpl : resolves selected owner
    MailConnectionRoute --> DestinationPreparation : prepares candidate outside retry catch
    MailConnectionRoute ..> RoutedConnectionScope : acquires and returns scope
    ReadyMailSend --|> RoutedConnectionScope
    RoutedMailConnection --|> RoutedConnectionScope
    RoutedConnectionScope --> AcquiredMailTransport : owns transport and cleanup
    MailerImpl ..> ReadyMailSend : submits after route returns
    AcquiredMailTransport ..> BatchTransportEngine : pooled acquisition
    AcquiredMailTransport --> ManagedAngusTransport : managed Angus transport when used
```

The infographic shows executor-side async preparation, routing and recovery in ring 03, and the physical transport and lease owner `AcquiredMailTransport`. `ReadyMailSend` and `RoutedConnectionScope` refine ownership within that ring. Claim identity refines the pool integration in ring 04. The [editable wording source](../concurrency/inside-a-mail-send.md) describes the five responsibility rings and the optimized website derivative.

## 2. Destination ownership and preparation

Preparing an Email before selecting its pooled destination could combine A's templates with B's connection. Selection therefore precedes destination-specific preparation, including when explicit failover is absent.

If A selects B, **B's ordinary defaults, overrides, validator, signing settings and connection configuration apply**. Every candidate starts from the original Email, so a failed A cannot leave its ordinary templates in the version prepared for B.

Mandatory message locks are a separate concern. The selected Mailer applies its own governance and locks; the traversed route stages contribute their mandatory message locks. For example, A's locked archive BCC survives routing to B, while A's ordinary default BCC does not. Preparation and validation are separated in `EmailSource` implementations so that validation can inspect the final governed and locked Email, including exact-EML envelope rules.

| Concern | Owner after routing |
| --- | --- |
| Executor, async admission, completion, total deadline, cancellation and public observer | Initiating Mailer |
| Ordinary Email templates, validation and destination-specific message security | Selected Mailer |
| Session, credentials, TLS requirements, proxy and provider behavior | Selected Mailer |
| Message and recipient allowance | Selected destination's allowance; explicitly shared groups remain shared |
| Mandatory message restrictions | Selected Mailer plus traversed route stages |
| Shared pool settings | Existing first-registration owner of the cluster |
| Recovery observations | Configured definition in its factory/runtime context |
| Governed Email and ordinary-send reservation | `ReadyMailSend`; retained sends prepare and reserve per Email |
| Transport acquisition and participating Mailer lifetimes | `RoutedConnectionScope` |
| Physical transport or pooled lease | `AcquiredMailTransport` |

Consequently, async preparation failures complete the returned handle exceptionally during execution. Simple argument checks occur at entry, and admission may wait according to queue policy. A direct or caller-runs executor can execute preparation on the caller, but preparation belongs to operation execution rather than the pre-scheduling phase.

The original Email, attempt and control enter execution directly. `readyAt` means ready for admission, `startedAt` precedes preparation, and the preparation measurement accumulates work across visited candidates.

Source anchors: [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java), [EmailSource](../../modules/simple-java-mail/src/main/java/org/simplejavamail/email/internal/EmailSource.java), [MailSendAttempt](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAttempt.java).

## 3. Abstractions and their lifetimes

Routing, recovery and resource ownership live in `modules/simple-java-mail`. `core-module` supplies the public policy/diagnostic values and internal module bridges; `batch-module` and `angus-mail-provider-module` adapt acquisition and provider evidence. Spring and CLI consume the shared configuration rules. `MailerImpl` instances are composed through a relationship; there is no separate public failover Mailer type.

| Abstraction | Lifetime / boundary | Responsibility |
| --- | --- | --- |
| `FailoverPolicy` | Public immutable, serializable value in `core-module` | Setup-attempt count/delay, failed-destination recheck/backoff, independent authentication and certificate opt-ins. Holds no live Mailer or history. |
| `ConfiguredFailover` | Internal configuration helper | Resolve property/CLI inputs into the same policy and verify policy locks. |
| `FactoryMailerRuntime` and `Definition` | Factory lifetime | Give captured named definitions a stable identity; hold recovery and allowance identity beside immutable configuration. Independent builders receive independent definitions. |
| `ConnectionRecovery`, `ConnectionRecoveryState`, `ConnectionFailureIncident`, `ConnectionRecoveryVisit`, `ConnectionRecoveryObservation` | Definition lifetime; short-lived visit/observation handles | `ConnectionAttemptsAllowed`, `ConnectionFailureRecorded` and `ConnectionRecheckInProgress` own transitions. Generation fences older connection windows; explicit visit ownership fences cancellation. Failure leaves overlapping success eligible to publish; backoff advances once per failed recheck visit. |
| `DestinationConnectionObserver` | Destination instance, using shared definition state | Translate physical connection observations and background-allocation permission; deduplicate incident/recovery logs. |
| `MailConnectionRoute<T>` and `DestinationPreparation<T>` | One route traversal | Walk stages and pinned cluster candidates; apply stage policy, bounded retries, cancellation and safe-continuation checks. Preparation produces an owned candidate, never a receipt or submission callback. Only final connection acquisition is caught for failover. |
| `ConnectionSetupFailure` | Failed acquisition evidence | Classify reliable setup causes; check policy permission and unresolved cleanup. This exception is also the router's continuation boundary. |
| `PoolConnectionObserver`, `PoolConnectionSetupException` | Internal cross-module bridge in `core-module` | Let the optional batch module expose physical observations and setup evidence without depending on the main implementation. |
| `AllocationContext` claim identity and batch observer association | One started upstream claim, through settlement | Preserve one opaque identity and remaining budget through narrowed contexts; bind foreground setup to its explicit observer and remove the association in `finally`. Background work retains an independent lifetime. |
| `SmtpServiceUnavailableException` | Internal provider evidence | Represent setup-time SMTP `421` without teaching the router Angus-specific reply parsing. |
| `AcquiredMailTransport` | One acquired transport/lease | Own send access, abort registration, release/invalidation or physical close, and cleanup failure handling. Execution-confined. |
| `RoutedConnectionScope` | Execution-confined resource scope | Final acquisition boundary and common cleanup for transport and delegated lifetimes; cannot submit. |
| `ReadyMailSend` | One ordinary send | Governs from the original Email and reserves allowance before acquisition; submits only after routing returns. |
| `RoutedMailConnection` | Retained batch/open-connection scope | Uses the common resource scope, with separate per-email governance and allowance. |
| `FailoverSharedSends` | Batch or open-connection invocation | Adapt routing to a lazy iterator or a callback that runs once on a pinned connection. |
| `ScopedMailSender` | Application callback | Reject use from another thread or after the callback ends. Used by ordinary and failover open-connection paths. |
| `MailSendConnectionStep` | Public immutable diagnostic snapshot | Describe a destination acquisition or cached skip, distinct from submission/acceptance facts. |
| `CliFailoverMailerBuilder` | Internal generated-CLI facade | Expose named relationship and policy options without adding text-based overloads to the Java Mailer API. |

The public Java entry is the paired `withFailoverMailer(Mailer, FailoverPolicy)` / `clearFailoverMailer()` builder API, plus `OperationalConfig.getFailoverPolicy()`. A configured failover Mailer is an association between runtime objects, not a configuration value. Composition accepts SJM-created `MailerImpl` instances; a third-party Jakarta Mail provider can participate through one, but an arbitrary foreign implementation of `Mailer` cannot supply the required internal lifecycle contract.

The factory/configuration separation can be read as this UML ownership model. `MailerDefinition` represents the actual nested `FactoryMailerRuntime.Definition` class.

```mermaid
classDiagram
    direction TB
    class SimpleJavaMail
    class SimpleJavaMailConfig {
        <<immutable snapshot>>
    }
    class FactoryMailerRuntime
    class MailerDefinition {
        <<runtime identity>>
        name
        privateAllowance
    }
    class ConnectionRecovery
    class MailerImpl
    class OperationalConfig {
        <<interface>>
    }
    class FailoverPolicy {
        <<immutable value>>
    }
    SimpleJavaMail --> SimpleJavaMailConfig : configuration
    SimpleJavaMail *-- FactoryMailerRuntime : runtime
    FactoryMailerRuntime *-- "0..*" MailerDefinition : named definitions
    MailerDefinition --> SimpleJavaMailConfig : captured settings
    MailerDefinition *-- ConnectionRecovery : observations
    MailerImpl --> MailerDefinition : identity
    MailerImpl --> OperationalConfig : effective settings
    OperationalConfig --> "0..1" FailoverPolicy : policy value
    MailerImpl --> "0..1" MailerImpl : next failover Mailer
```

Repeated construction of a named definition within one factory shares its connection observations and private allowance identity, while the privately built Mailers and their resources remain separate instances. Equal hostnames do not imply shared identity. Supplied Mailers retain the identity of their own runtime context. Nothing here coordinates health or allowance across machines.

## 4. Routing and the submission boundary

An explicit relationship creates a **route stage**. A stage's policy applies to its candidate group; a following stage can override it with its own policy, or inherit it if none is configured. A selected cluster member contributes its destination configuration, rather than starting another independent public failover operation.

With failover enabled, the first selection captures a finite set of registration identities. After a qualifying failure and cleanup,
the upstream strategy chooses again among the remaining original members with room. A member can join while the first choice
is pending. After that choice, a new registration must wait for another operation, even when it reuses a captured Session.
Each visit stays pinned through preparation, allowance and the policy's bounded setup retries. Without a failover policy,
ordinary selection chooses one destination.

The [three-member example](../concurrency/10-connection-failover.md#choosing-the-next-member-after-a-failed-visit) shows why
room must be checked at each choice. Waiting for a busy peer spends the group's remaining selection budget. A timeout ends
the send with a capacity failure. The route can advance to an explicit next Mailer only on permitted setup failure evidence.

If two stages share a cluster, the later stage tests its own permissions against the causes already seen there. This includes earlier failed attempts and cached skips. The [repeated-cluster example](../concurrency/10-connection-failover.md#when-two-stages-share-a-cluster) shows why remembering only the last cause can give the wrong answer. The capacity view follows the same rule.

Candidate selection reserves no connection capacity. After eligibility and participant admission, an individual send prepares/validates for that destination, resolves the envelope, reserves its allowance, starts the selected proxy and acquires a usable connection. MIME conversion and message protection then occur for the usable destination, immediately before submission. Failed connection candidates therefore do not require attachment serialization merely to route.

```mermaid
sequenceDiagram
    participant Op as Send operation
    participant Route as Connection route
    participant A as Primary ReadyMailSend
    participant B as Failover ReadyMailSend
    participant Conn as Acquired transport
    participant Provider
    Note over Op: Executing admitted work
    Op->>Route: original Email and one control
    Route->>A: prepare original Email and reserve allowance
    Note over Route,A: Preparation is outside the connection-failure catch
    Route->>A: final acquireConnection()
    A->>Conn: acquire primary transport or lease
    Conn-->>A: classified setup failure
    A->>A: dispose resources and release unused allowance
    A-->>Route: ConnectionSetupFailure
    Route->>Route: check safe continuation
    Route->>B: prepare original and reserve B allowance
    Route->>B: final acquireConnection()
    B->>Conn: acquire B connection
    Conn-->>B: connection acquired
    B-->>Route: ready scope owns usable connection
    Route-->>Op: return ReadyMailSend
    Op->>B: sendAndClose()
    B->>Conn: send selected Email
    Conn->>Conn: convert and protect MIME
    Note over Conn,Provider: Routing has returned and cannot replay
    Conn->>Provider: invoke submission once
    Provider-->>Conn: submission result or failure
    Conn-->>B: receipt or terminal exception
    B->>B: common scope closes or releases/invalidates
    B-->>Op: terminal result with cleanup settled
    Note over Op: Notify initiating observer once
```

The diagram shows a successful fallback. If provider invocation, conversion or local preparation fails, it does not authorize another connection route for that email. `MailConnectionRoute` returns a `ReadyMailSend` before any MIME conversion or provider invocation. Its connection-failure catch surrounds only the final `RoutedConnectionScope.acquireConnection` method, which cannot submit. Governance and allowance preparation are outside that catch too. Replay prevention therefore no longer relies on a mutable flag or diagnostic collection.

| Failure or wait | Routing decision |
| --- | --- |
| Classified DNS/refusal/unreachable, socket timeout/disconnect, or setup `421` | May retry the connection or continue according to policy. |
| Authentication rejection | Continue only with its independent opt-in. |
| Certificate/server identity verification failure | Continue only with its independent opt-in; destination TLS requirements remain in force. |
| Credential-provider failure, local preparation/validation/capability/lock error, or opaque setup cause | Stop. |
| Busy pool/claim-capacity timeout, queue pressure or rate-limit wait | Keep the ordinary waiting/failure contract; do not mark an outage. |
| Cancellation, interruption, shutdown or total deadline | Stop under the operation/lifecycle contract. |
| Setup failure with unresolved cleanup | Stop before starting another destination. |
| Provider/CustomMailer invocation or later submission/cleanup failure | Stop routing to other destinations. Separately configured safe retries remain governed by [ADR 0030](../adr/0030-safe-bounded-mail-send-retries.md); preserve final failure/receipt semantics. |

`ConnectionSetupFailure` inspects both causes and Jakarta Mail `nextException` chains, guards against cycles, and gives certificate/authentication evidence precedence over nested network symptoms. It extends `MailException`, preserving that public catch boundary even when no failover is configured or continuation is forbidden. The managed Angus hook is enabled only during `protocolConnect`, so a later SMTP `421` does not become setup evidence. Its empty-EOF handling depends on Angus's exact `[EOF]` sentinel. The 10.0.0 development snapshot also retains a typed `SSLPeerUnverifiedException` cause when a custom hostname verifier returns false, allowing the existing certificate-failover opt-in to recognize that rejection.

After failed acquisition cleanup, `MailConnectionRoute.checkStoppedAfterConnectionFailure` preserves the caught setup failure when cancellation or timeout prevents continuation. The stop exception retains suppressed cleanup errors too; it does not invent a receipt or start another destination. Remediable setup failures do not call terminal `translateFailure`, because that would freeze the stop classification for later work on a healthy destination.

Source anchors: [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java), [ReadyMailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java), [RoutedConnectionScope](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedConnectionScope.java), [ConnectionSetupFailure](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ConnectionSetupFailure.java), [TransportRunner](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/TransportRunner.java), [ManagedAngusTransport](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/ManagedAngusTransport.java).

## 5. Recovery is shared bookkeeping, with operation-led probing

`ConnectionRecovery.Eligibility` distinguishes a ready destination, a permitted skip, a policy restriction and an incomplete cleanup. A [passive inspection](../concurrency/10-connection-failover.md#reading-capacity-during-recovery) can return unavailable without throwing. Active selection explains the reason for a block. Opening a visit checks the facts again before taking the right to recheck. The recovery monitor protects this decision and publishes its wake-up after unlocking.

`ConnectionRecovery` uses private `ConnectionAttemptsAllowed`, `ConnectionFailureRecorded` and `ConnectionRecheckInProgress` state objects. The latter two own incident evidence/time/backoff; only `ConnectionRecheckInProgress` owns a due visit. It uses monotonic time. Each caller evaluates its own policy against those facts; a permissive caller's authentication or certificate setting does not authorize a stricter caller to bypass that destination.

```mermaid
flowchart TB
    A["ConnectionAttemptsAllowed<br/>No incident"] -->|Setup fails| F["ConnectionFailureRecorded<br/>Keep every failure kind"]
    F -->|Usable connection| A
    F -->|Claim due recheck| R["ConnectionRecheckInProgress<br/>Same incident, one owner"]
    R -->|No recovery| F
    R -->|Usable connection| A
```

`ConnectionAttemptsAllowed` permits setup attempts; it does not claim that the destination is healthy or already connected. These states manage transitions in code, without a public health API or general rules engine. A stricter caller stops on cached evidence when skipping is not permitted; once due, it can recheck the original destination. A working failover destination can serve other operations while one caller checks the failed primary. Successful acquisition restores eligibility and clears failure/backoff state without resetting sending-limit history.

An incident spans rechecks. Keep one cause per failure category, unresolved cleanup and the latest failure for reporting. If A rejects credentials and also fails certificate verification, bypass requires both permissions. A timeout during the next check cannot relax either condition. An unknown failure or an incomplete cleanup also prevents bypass. A usable connection ends the incident.

The [late-greeting example](../concurrency/10-connection-failover.md#reading-capacity-during-recovery) separates writing history from reading it. An old attempt can lose its right to publish, yet its caller still has to respect the current restrictions. `ConnectionRecoveryVisit.checkContinuation` takes a snapshot before moving on. The route also carries the relevant causes into later checks of the same cluster. Only a visit that contributed to this incident or skipped it can report the corresponding remedy.

The monitor protects bookkeeping only. Acquisition, waits, disposal, logging and callbacks execute outside it. `ConnectionRecoveryObservation` captures the current generation and an explicitly supplied `ConnectionRecoveryVisit` owner, or an independent/background lifetime. It never inherits an ambient active recheck. It publishes at most once while that generation and owner remain valid. A failure leaves that generation open: a concurrent connection can still succeed and restore preference. Success, or the start of a deliberate due recheck, advances the generation and retires older results. Closing/cancelling a visit fences unfinished results from that visit without invalidating a replacement. The visit ends after acquisition settles; the returned sending scope retains resources, not recheck ownership. A send still running therefore cannot block the next incident's recheck. The [publication table](../concurrency/10-connection-failover.md#publication-rules) records these transition rules and their regressions.

These are separate state machines with separate owners: route traversal decides whether another destination may be visited, recovery decides which connection observations remain valid, and the acquired transport owns release/invalidation. A general rules engine would not remove those lifetime constraints. Keep the transitions explicit inside their owners and test the contracts across them, including the public failure type and retained-scope lease behavior. Do not introduce one global send state whose combinations also encode pool, cancellation and provider state.

There is no new health executor. Once coordinated failover applies, recorded failure blocks background creation until an operation obtains usable-connection evidence. Expiry of the recheck interval alone does not let pool maintenance probe the destination. Existing healthy leases remain usable, and a successful borrowed lease can also clear the failure observation. An allocation already underway is not synchronously revoked by the gate.

Authenticated SOCKS retains foreground-only setup after removal of the local bridge. The destination's immutable gate disables background allocation so Mailer construction does not begin proxy authentication or invoke application factories. Foreground acquisition owns its direct socket and can reuse healthy leases. Anonymous proxies/direct SMTP retain normal background behavior subject to recovery eligibility; logging-only and CustomMailer start no background SMTP work. The gate defers without reserving capacity or publishing a false server incident. This restriction is independent of whether failover is configured.

Source anchors: [ConnectionRecovery](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ConnectionRecovery.java), [DestinationConnectionObserver](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/DestinationConnectionObserver.java).

## 6. Pool and provider integration boundaries

The dependency chain is SJM batch support → SMTP Connection Pool → Clustered Object Pool → Generic Object Pool. The integration APIs carry selection/evidence/permission, while the routing policy stays in SJM.

| Boundary | Integration contract | Architectural purpose |
| --- | --- | --- |
| SJM main → optional batch module | `BatchModule.CandidateSelection`, `SelectedPoolTransport.acquireTransport(control, observer)` and `PoolConnectionSetupException` | Separate the pool's choice from membership, carry the observation owner into acquisition and distinguish setup failure from a shortage of room. |
| Batch engine → SMTP pool | Context-aware `TransportConnectionObserver`, `claimTransportWithContext` and typed `SmtpConnectionException` | Dispatch foreground setup by claim identity; use the Session observer for independent/background work. Remove claim associations after settlement and Session associations as pools shut down. |
| SMTP pool → clustered pool | Pinned selections and `claimWithContext` | Continue the same claim identity and budget without repeating load balancing or replacing a retired registration. |
| Clustered pool → generic pool | `AllocationContext.getClaimIdentity()`, budget narrowing and `Allocator.isBackgroundAllocationAllowed()` | Preserve caller attribution and the remaining deadline; defer refused background replenishment before reserving capacity. Default permission remains permissive. |
| Angus → SJM evidence | Setup-only `421` / empty-EOF translation | Normalize provider-specific evidence before the routing classifier sees it. |

Selection handles (`SelectedPoolTransport`, `SmtpTransportSelection`, `ResourcePoolSelection`) represent the registrations in finite candidate lists rather than acquired resources. Retirement causes a subsequent claim to fail instead of silently substituting a new registration with the same key.

`PoolConnectionObserver` is an internal connection bridge, separate from the application's `MailSendResultObserver` and `MailSendProgressObserver`. The batch engine has one upstream allocator observer. Foreground routed claims dispatch by `AllocationContext.getClaimIdentity()` to their explicitly registered observer; the association is removed in `finally` after claim settlement. Background and unrelated connections use the independent Session observer. Narrowed budgets preserve identity, and pinned `claimWithContext`/`claimTransportWithContext` methods do not reselect or restart the budget. Physical success is deferred until the caller accepts a usable lease after cancellation checks; abandonment is neither outage nor recovery. Old registration overloads use `NONE` to preserve their default behavior.

This UML sequence follows a successful foreground claim through the handoff boundary. Physical failures publish through the same explicitly bound observation during allocation; healthy lease reuse needs no new physical setup callback.

```mermaid
sequenceDiagram
    participant Acquire as AcquiredMailTransport
    participant Ticket as ConnectionRecoveryVisit-owned observation
    participant Batch as BatchTransportEngine
    participant Pools as Pinned upstream pools
    Acquire->>Ticket: create once-only observation
    Acquire->>Batch: acquire selected transport with scoped observer
    Batch->>Batch: start context and register observer by claim identity
    Batch->>Pools: claimTransportWithContext(context)
    Pools->>Batch: physical setup callback with Session and context
    Batch->>Ticket: bind failure or abandonment callbacks to this owner
    Note over Pools,Ticket: Physical success is provisional for this foreground claim
    Pools-->>Batch: connected lease after claim settlement
    Batch->>Batch: remove claim observer association in finally
    Batch-->>Acquire: selected lease
    Acquire->>Acquire: check send cancellation and deadline
    alt usable handoff accepted
        Acquire->>Ticket: connected once, including healthy reuse
    else handoff cancelled
        Acquire->>Acquire: release or invalidate acquired lease
        Acquire->>Ticket: abandoned once, no recovery publication
    end
    Note over Ticket: Generation and explicit visit lifetime gate publication
```

The [batch-module POM](../../modules/batch-module/pom.xml) declares the versions used by the integration. The current cascade carries forward the original failover hooks and retirement of disposed registrations. [SMTP Connection Pool 5.0.0](https://github.com/simple-java-mail/smtp-connection-pool/releases/tag/5.0.0), [Clustered Object Pool 5.0.0](https://github.com/bbottema/clustered-object-pool/releases/tag/5.0.0), [Generic Object Pool 2.7.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.7.0).

Source anchors: [BatchModule](../../modules/core-module/src/main/java/org/simplejavamail/internal/modules/BatchModule.java), [BatchTransportEngine](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchTransportEngine.java), [batch-module POM](../../modules/batch-module/pom.xml).

## 7. Resource and retained-scope behavior

`RoutedConnectionScope` owns the transport and participating lifetimes. `ReadyMailSend` additionally owns the governed email and its allowance reservation; `RoutedMailConnection` instead prepares and reserves separately for each retained-scope email. `AcquiredMailTransport` owns the physical transport or lease. That owner holds either a direct transport with its abort registration or a pooled lease. Closing a successful pooled connection means **release for reuse**, while a send failure normally invalidates it; direct connections are physically closed. Cleanup preserves the primary exception and existing acceptance/receipt handling. Failed acquisition must finish disposal before the router starts a replacement.

Delegation also participates in Mailer lifecycle admission. `MailSendOperations` tracks a stack of executing owners, so a callback cannot synchronously wait for a participating Mailer to close its own operation. Privately built named failover Mailers are owned and closed by their initiating object; supplied Mailers are borrowed. Construction validates the graph and known lock conflicts before allocating private resources, with rollback for failed construction.

```mermaid
classDiagram
    direction TB
    class FailoverSharedSends {
        sendBatch()
        withOpenConnection()
    }
    class RoutedMailConnection {
        send()
    }
    class ReadyMailSend {
        governed email
        sendAndClose()
    }
    class RoutedConnectionScope {
        <<abstract resource owner>>
        selected destination
        traversed stages
        acquireConnection()
        close()
    }
    class AcquiredMailTransport
    class SendingReservation {
        <<SendingAllowance.Reservation>>
    }
    class ParticipantScope {
        <<MailSendOperations.Scope>>
    }
    class ScopedMailSender {
        callback thread
        delegate until callback exit
    }
    class RetainedRoute {
        selectConnection()
        prepare()
        close()
    }
    class DestinationPreparation {
        <<interface>>
    }
    FailoverSharedSends ..> RetainedRoute : one per scope
    RetainedRoute ..|> DestinationPreparation
    RetainedRoute --> RoutedMailConnection : owns current connection
    ReadyMailSend --|> RoutedConnectionScope
    RoutedMailConnection --|> RoutedConnectionScope
    RoutedConnectionScope *-- "0..1" AcquiredMailTransport : transport or lease
    RoutedConnectionScope *-- "0..*" ParticipantScope : delegated lifetimes
    ReadyMailSend *-- "0..1" SendingReservation : one email
    RoutedMailConnection ..> SendingReservation : reserves for each email
    FailoverSharedSends ..> ScopedMailSender : guards callback
    ScopedMailSender ..> RoutedMailConnection : pinned delegate
```

| Sending form | Retained-connection contract |
| --- | --- |
| Individual sync/async Email | Route before that email's submission; one operation and terminal outcome. |
| Simple batch with explicit failover | Preserve one lazy iterator. Finish the current email and observer handoff before reconsidering earlier stages. Acquire a recovered preferred connection before releasing the retained one; move only untouched emails. Stop on the first email failure. |
| `withOpenConnection` with explicit failover | Route initial acquisition, then pin the selected connection. Invoke the application callback once; recovery does not replay or move it. |
| Ordinary simple batch or open-connection callback | Owns a dedicated, non-pooled connection. The callback uses the same `ScopedMailSender` thread/scope guard. |

At a recovery boundary keep membership fixed and ask the upstream strategy to choose again. A busy original member cannot hide another eligible original member with room. A new failure that the current policy forbids bypassing still stops the route. New registrations wait for a fresh operation. [Reconsidering a retained connection](../concurrency/10-connection-failover.md)

Shared connection setup is outside individual email diagnostics, so its opening/closing cost is not repeated as a fictitious per-email attempt. Connection wrappers are confined to the executing thread; concurrent cancellation aborts the underlying transport without invoking wrapper cleanup or releasing its lease. The callback sender becomes unusable in `finally`, before cleanup starts.

Failover-enabled scopes retain a selected pool lease when the batch module is present, or a direct connection otherwise. A lease occupies capacity through application work, inline observation and sending-limit waits; a healthy release need not close its socket. Do not synchronously wait inside that scope for another send that needs the same exhausted pool. The ordinary no-failover scopes keep their dedicated-connection behavior.

For a batch, `FailoverSharedSends.RetainedRoute` owns the current connection and prepares a replacement under the same send control. Publish the replacement to outer cleanup before closing the old one. Only read the next email after that close succeeds and the stop check passes. The [handoff diagram](../concurrency/10-connection-failover.md#retained-scopes-and-shutdown) shows when another borrower can use the previous connection.

The batch uses the stop registration held by its direct connection or pooled lease. For a pinned callback, each email supplies its own control. The callback sender releases its delegate on exit. The transport remembers one decision until release. Once a send requires invalidation, no later email can make that lease reusable. A local compatibility refusal alone leaves it healthy. If application code handles a send failure, cleanup errors still fail the retained scope. If the callback throws, its exact exception remains primary and the scope attaches cleanup errors as suppressed exceptions.

Source anchors: [RoutedConnectionScope](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedConnectionScope.java), [ReadyMailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java), [AcquiredMailTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java), [RoutedMailConnection](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedMailConnection.java), [FailoverSharedSends](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/FailoverSharedSends.java), [MailSendOperations](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperations.java).

## 8. Configuration and observation surfaces

Named definitions under `simplejavamail.mailers.<name>.*` reuse the ordinary property vocabulary and parsers, but resolve independently: missing secondary settings are not inherited from the primary. `ConfiguredFailover` rejects orphan policy properties; graph validation rejects missing references/cycles and checks captured relationship identity and message-lock compatibility. Locks constrain the approved definition and nested route, rather than trusting a matching display name.

Spring adapts named/failover metadata and canonical/alias/provenance handling. The generated CLI exposes an internal text facade; `CliMailerProfile` includes named definitions, policies, locks and referenced security-file fingerprints so daemon reuse does not conflate materially different configurations. These are configuration adapters, not alternate failover engines.

Diagnostics attach `MailSendConnectionStep` history to the outcome: logical endpoint/name, attempted/acquired flags, optional duration and a bounded explanation. A cached skip is explicitly not a new acquisition. The recorder retains the first 63 entries plus the latest, with an omitted count; **64 is a diagnostic bound, not a routing bound**. Old constructors/serialized snapshots expose empty history, and unobserved sends do not allocate a history list. Factory incident logs remain available independently of per-email observation.

Source anchors: [ConfigLoader](../../modules/core-module/src/main/java/org/simplejavamail/config/ConfigLoader.java), [MailerGenericBuilderImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerGenericBuilderImpl.java), [MailSendDiagnosticsRecorder](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendDiagnosticsRecorder.java), [CliMailerProfile](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/CliMailerProfile.java).

## 9. Maintenance contracts and tradeoffs

| Architectural property | Maintenance contract / tradeoff |
| --- | --- |
| **Policy, observations, operation and resources have distinct owners.** | Strong separation. Preserve it: configuration snapshots should remain free of recovery state; pools should remain free of application routing policy. |
| **The no-replay boundary is structural and independent of observation.** | `MailConnectionRoute<T extends RoutedConnectionScope>` catches only final acquisition. Keep preparation outside that catch and submission after route return; avoid adding a general callback capable of submitting inside routing. |
| **Per-email work and shared cleanup have explicit owners.** | `ReadyMailSend` owns ordinary-send preparation/reservation/submission; `RoutedConnectionScope` centralizes resource cleanup and participating lifetimes. `MailerImpl` retains entry, selected governance and lifecycle coordination. Keep the base scope free of per-email submission logic. |
| **Recovery generations and visit lifetimes are distinct fences.** | Failure keeps concurrent success eligible; success and due recheck retire older generations. Closing a visit retires only its observations. Do not infer ownership from whichever recheck is ambient or couple visit closure to the longer sending scope. |
| **Foreground pool setup carries an explicit claim identity.** | Preserve identity and remaining budget through all integration layers, remove scoped associations after settlement, and defer recovery publication until usable handoff. Session identity alone cannot distinguish concurrent foreground owners from background work. |
| **Selected ownership travels through `Session.getProperties()`.** | The selected pool handle exposes a Session, and `selectedOwner()` recovers its exact Mailer-owned token. Claim the Properties atomically before configuring the Session or registering a pool so a second Mailer cannot change the first Mailer's pooled templates or validation. See [Session ownership before registration](../concurrency/06-pool-claims-and-leases.md#session-ownership-before-registration) for rejection, rollback and shutdown rules. |
| **Failure classification is structurally tied to exception evidence.** | Appropriate conservative choice, with provider-version sensitivity. Keep classification inside acquisition and retain wire tests for `[EOF]`, `421`, security precedence and local credential failures. New provider support needs explicit evidence rather than broader exception catching. |
| **Ordinary and retained sending have different orchestration paths.** | Justified by lazy-batch recovery and callback pinning. Maintain parity for governance, security, allowance, cancellation and cleanup; changes to one path require checking the other. |
| **Some helper classes are public for cross-package/module access.** | These are internal integration seams (`api.internal` / `internal`), despite Java visibility. Avoid treating them as customer extension APIs; intentional public additions are principally policy, paired builder methods and diagnostic history. |
| **Pooling uses published integration contracts.** | SMTP Connection Pool 4.4.0, Clustered Object Pool 4.4.0 and Generic Object Pool 2.6.0 supply the integration. Check the selected POM versions and their published artifacts when updating these links; local tests alone do not establish artifact availability. |

Routing uses the existing operation scheduler. Recovery remains factory-local bookkeeping, and provider adapters report evidence rather than coordinating routes. The main maintenance boundaries are destination ownership and resource lifetimes.

## 10. Regression evidence and maintenance verification

The diagrams simplify forwarding calls. When changing a responsibility, update this guide, the [concurrency mechanism](../concurrency/10-connection-failover.md) and the [infographic maintenance source](../concurrency/inside-a-mail-send.md) together. Preserve the ownership and continuation contracts with the relevant regressions below.

The coverage map below is a maintenance guide, not a claim that a suite was rerun for the latest documentation edit. Run the relevant public-boundary, model and integration checks against the source being changed, and retain the tested revision with its CI or commit evidence. After editing diagrams, check relative links and render the changed diagrams.

| Contract | Existing regression evidence |
| --- | --- |
| Selected templates and executor-side preparation | `SelectedMailerPreparationTest` |
| Exclusive Session ownership, rejected-construction isolation and shutdown/reuse | `MailerSessionOwnershipTest`; unchanged rate assertions with independent Sessions in `MailerSendingLimitsTest`; trust reconfiguration after completed close in `MailerImplTest` |
| No replay, strict failure classification, capacity waits, disposal, locks and delegated lifecycle | `ConnectionFailoverTest`, public `FailoverProviderContractTest`, `FailoverSmtpContractTest`, `FailoverTlsContractTest`, `FailoverPoolContractTest` |
| [Failure evidence and retained ownership](../../tools/mail-execution/README.md#failure-evidence-and-retained-ownership) | `LeaseHealthTest` checks the next borrower, `IncidentTest` checks both failure orders and delayed replies, `RecheckVisitTest` checks the next deadline and owner, and `BatchSwitchTest` checks the occupied replacement, old borrower, drain and lazy reads. |
| Generations, one due recheck, visit backoff, policy isolation and independent observation ownership | `ConnectionRecoveryTest`, `ConnectionRecoveryOwnershipTest`, public `FailoverRecoveryContractTest` and pool-free direct recovery scenarios |
| Pooled usable handoff, healthy reuse, abandonment and claim observer association retirement | `AcquiredConnectionObservationTest`, batch `ClaimObservationOwnershipTest`, upstream claim-context/observation tests |
| Authenticated-proxy prerequisites and background setup | `FailoverProxyContractTest` uses real loopback SMTP/SOCKS for nonzero-core sync/async sends, healthy lease reuse and a genuine setup outage. `DestinationConnectionObserverTest` pins the foreground-only gate and non-SMTP modes. |
| Cancellation while failed setup cleanup is still running | `FailoverProviderContractTest.cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover` uses a supported fault provider and the public handle, with/without observation or a cleanup error. The same suite also runs without pool artifacts. |
| Greeting EOF, setup `421` and required-STARTTLS stopping on real loopback sockets | `SmtpConnectionFailoverWireTest` |
| Bounded history, accumulated preparation and terminal outcome/exception identity | Diagnostics/attempt tests and public provider contracts, including observation-disabled scenarios |
| Callback thread confinement, scope expiry, lease health and cleanup propagation | `ScopedMailSenderTest`, public `FailoverScopeContractTest` and failover open-connection regressions |
| Named configuration, Spring and CLI identity | Named/Spring/CLI regression suites, the supported Spring matrix and packaged consumers |


### Public-boundary tests

The suites in `modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover` exercise public builders, execution views, observers, completions and results. They do not reflect into routing state or mock module availability. `FailoverDirectClasspathTest` runs common suites in a child JVM with the batch and pool artifacts removed and verifies their absence; pool-only tests remain separate. Count child scenarios separately from their parent launchers.

`RecordingSmtpServer` records connections, commands and complete DATA transactions. A completed DATA transaction is not proof of acceptance or delivery. Wiser checks MIME and recipient occurrences separately: two emails with three recipients can produce six recipient deliveries, not six submissions. The supplemental ServiceLoader provider injects otherwise hard-to-reach cleanup failures; those cases are not real SMTP/TLS evidence.

Concurrency tests must establish actual overlap. The default pool-free executor has one worker, and one pool serializes physical allocation. Use explicit caller-owned workers or separate Mailers from the same named definition where the timeline requires overlapping observations. Barriers and bounded watchdogs coordinate those tests; tiny elapsed-time assertions do not.

The public tests complement, rather than replace, deterministic model/upstream tests for backoff arithmetic, stale-owner fencing, registration replacement and lease disposal. Real certificate rejection does not replace successful-TLS conformance, and injected cleanup errors cannot cover every provider or server interleaving.

Run the public boundary selection from the repository root with a supported JDK:

```powershell
mvn -pl modules/simple-java-mail -am test `
  '-Dtest=Failover*ContractTest,FailoverDirectClasspathTest,RecordingSmtpServerTest' `
  '-Dsurefire.failIfNoSpecifiedTests=false' '-Dtest.forkCount=1' `
  '-Dlicense.skip=true' '-Dspotbugs.skip=true' `
  '-Dlog4j.configurationFile=log4j2-failover-contract.xml'
```

Dependency enforcement stays enabled with the published pool artifacts. Also run the [maintainer verification gates](../MAINTAINER_WORKFLOW.md#6-verify), including real-JDK-11 and modern-JDK lanes, packaged consumers, applicable upstream suites and [SMTP conformance](../../tools/smtp-conformance/README.md) when changing those boundaries. A focused green selection is not a full-reactor or hosted result.

Related design records: [ADR 0029](../adr/0029-smtp-submission-failover.md), [connection failover concurrency mechanism](../concurrency/10-connection-failover.md), and [#755](https://github.com/bbottema/simple-java-mail/issues/755). The completed implementation plan is preserved in [commit-pinned history](https://github.com/bbottema/simple-java-mail/blob/c8baad90556a37de3fb7b23c4e39ed5c36c049ec/docs/plans/755-smtp-connection-failover.md); current guidance remains in this guide and the linked ADRs.

## 11. Deeper implementation review seams

The current implementation preserves the connection-only design and makes the submission boundary and shared resource ownership more explicit. The review priorities now concentrate on observation attribution and lifetime handoffs. These are contracts to examine, rather than newly identified defects.

| Priority | Boundary and source entry | Review contract and adverse timeline |
| --- | --- | --- |
| 1 | Claim context → explicit observation → usable handoff: [BatchTransportEngine](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchTransportEngine.java), [AcquiredMailTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java) | Preserve claim identity and remaining budget through generic, clustered and SMTP pools; retire associations after settlement. Cancel after physical setup but before handoff: the observation must abandon, the lease must settle once, and independent/background work must retain its own owner. |
| 2 | Observation generation → visit cancellation → recovery transition: [ConnectionRecovery](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ConnectionRecovery.java), [DestinationConnectionObserver](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/DestinationConnectionObserver.java) | Exercise concurrent success/failure in both completion orders, cancellation during immediate retries and replacement rechecks. A failed connection cannot discard its concurrent peer's success; a retired visit cannot publish or retire independent work. Backoff advances once per failed recheck visit. |
| 3 | Common scope → transport/reservation/participant cleanup: [RoutedConnectionScope](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedConnectionScope.java), [ReadyMailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java) | Trace partial preparation, cancellation after acquisition, accepted submission followed by cleanup failure, and graceful participant shutdown. Preserve the exact escaping failure, attach disposal failures to it, settle reservations and resources once, and keep setup cleanup complete before continuation. A callback-handled send failure must not swallow a later cleanup error. |
| 4 | Preparation → acquisition-only routing → submission: [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java), [TransportRunner](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/TransportRunner.java) | Keep preparation outside the setup catch and submission after route return. Trace validator/token-provider/provider failures, including a similarly typed setup exception, with diagnostics enabled and disabled. Preserve conservative setup classification, independent security opt-ins and the public `MailException`/observer identity contract. |
| 5 | Selected registration → Email governance and allowance: [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java), [ReadyMailSend](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/ReadyMailSend.java) | For A → B → C and ordinary cluster selection, start each preparation from the original Email. Apply selected templates/security/validation and traversed mandatory locks; carry the same destination into Session use and allowance charging. Exercise Session ownership mutation and registration retirement without substituting another owner. |
| 6 | Ordinary scope → retained batch/callback lifetime: [FailoverSharedSends](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/FailoverSharedSends.java), [RoutedMailConnection](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedMailConnection.java) | Switch recovered destinations only between untouched batch emails; invoke pinned callbacks once. Use the current email's control and release per-email reservations while retaining the connection. Check callback confinement, inline observer reentry, pool capacity occupied by application work, and exception propagation when replacing a retained connection. |

For each boundary, trace ownership from entry through failure, cancellation and cleanup, then compare the observable outcome with the relevant regression. Deterministic transition tests and public socket/pool-free contracts provide complementary evidence. Changes to a pool handoff need review across all four repositories, even when the SJM call site is small.
