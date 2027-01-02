# ADR 0039: Explicit configuration resolution

- Status: Accepted, 2026-10-25
- Target: Unreleased 10.0.0
- Tracking: [#867](https://github.com/bbottema/simple-java-mail/issues/867)
- Implementation status: Complete layered adoption and the accepted 2026-10-26 logical-identity/whole-Mailer construction extension are implemented for unreleased 10.0.0 under #867.
- Follow-up: CLI default-file fingerprint eligibility is implemented for unreleased 10.0.0 under [#488](https://github.com/bbottema/simple-java-mail/issues/488); the issue tracks delivery.

## Context

The loader already resolves configured sources into typed immutable snapshots. Later construction still needs to combine those inputs with builder choices, supplied objects and mandatory requirements. Losing the difference between absence, explicit removal, fallback and an imported declaration makes subsequent validation depend on which path interpreted a property first.

Connection settings exposed this problem through interacting raw properties, partial TLS/proxy groups, supplied Sessions and locks. The same declaration and provenance concepts apply to other features, while their resolution rules differ. Email subject selection uses ordinary override/submitted/default precedence; recipients and signing policies have their own value boundaries.

The explicit internal ownership used for connection recovery provides a useful precedent: retain the states needed to enforce invariants at their boundaries. Configuration resolution needs a small deterministic value model and construction boundary, rather than an asynchronous state-machine framework.

## Resolved proxy validation before effects (accepted 2 November 2026)

Validate active remote SOCKS ports in 1..65535 on the resolved Mailer before allocating resources. Setters remain passive and inactive or overridden inputs retain their original resolution semantics. [ADR 0038](0038-connection-configuration-conflicts.md) and #955 own the port validation boundary. [ADR 0043](0043-direct-authenticated-socks-sockets.md) removes the local port setting.

## Decision

### Share declaration mechanics, retain feature ownership

Introduce the internal foundation in `org.simplejavamail.internal.configresolution` in the main implementation module. Core continues to own application contracts, `ConfigKey`, schema parsing, immutable input snapshots, provenance and lock metadata. No new public API, resolution report, rule-registration mechanism or dependency is added.

The foundation uses:

- `ConfigurationChoice<T>`: Inherit, Set(value), or Remove. Reset supplies the documented fallback explicitly and retains its origin; restoration returns to Inherit.
- `ConfigurationDeclaration<T>` and `ConfigurationOrigin`: supplied choice and its source, scope and explicitness.
- `ConfigurationResolution<T>`: selected choice and the declarations retained for validation.
- `ConfigurationResolver`: pure selection mechanics driven by the owning feature's rules.

Keep ordinary immutable lists instead of adding a collection wrapper without an invariant. Prefer explicit methods for capture, resolution and validation. Create a separate collaborator only when it owns reused behavior or a distinct responsibility. Internal assembly follows [ADR 0031](0031-public-api-and-internal-construction.md); a validated plan has a controlled creation boundary.

Feature owners decide precedence, eligibility, equivalence, compound-value boundaries and removal semantics. Clearing a local Email value can permit fallback, while removing an imported connection setting can conflict. No universal merge rule or connection conflict policy is imposed on all configuration.

### Preserve facts through validation

Input adapters retain the distinction between explicitly supplied values, built-in fallbacks and absence. They preserve available source labels and redaction without reopening configuration sources. Selection does not discard competing declarations before their constraints have been checked.

Typed input remains typed. Raw property access stays at an explicit integration boundary; unsupported representations do not gain meaning from application `equals`, `hashCode` or `toString` methods. Borrowed runtime resources retain identity. Capturing configuration does not traverse arbitrary content, initialize borrowed factories or execute application callbacks.

### Connection application requires a validated plan

Connection construction follows:

```text
capture inputs -> resolve complete choices -> validate requirements -> immutable plan -> claim Session -> apply
```

`CapturedConnectionInputs` retains final choices, source facts and Session property views. `ResolvedConnection` retains the selected logical configuration and its declarations. Only successful validation creates `ValidatedConnectionPlan`.

The plan supplies the accepted property patch, logical inspection facts, remote proxy and factory decisions, and reusable requirements. Application does not perform another precedence pass or silently overwrite conflicting input with locks. Provider-owned helpers remain derived application facts; authenticated SOCKS inspection names the remote proxy under ADR 0043. Post-initialization and selected-pool checks verify actual requirements using the same interpretation rules.

Prepare each privately constructed named-failover node once per build, preserving cycle checks and ancestor restrictions before allocating owned resources. Do not cache prepared plans across separate builds. Borrowed Mailers retain their existing ownership.

The same preflight checks feature-owned execution compatibility for every node, including rejection of a caller-owned executor combined
with non-default built-in queue settings. No privately constructed child may allocate resources before a parent has passed this check.
This remains a Mailer-construction rule; group builders and inspection stay passive, and caller-owned executors are not closed on rejection.

Validation and ownership rejection leave a supplied Session unchanged. Retain construction rollback and borrowed-resource boundaries. This is a connection-specific effect boundary; ordinary subject selection does not need a synthetic application-plan lifecycle.

### Passive Session capture and construction order (accepted 5 November 2026)

Capture a supplied Session as data: retain its original reference for later application, detach its observed property containers and
retain its native debug flag and borrowed output stream in the existing `SessionDebugConfig`. Keep that flag separate from raw
`mail.debug`, since native setters can legitimately leave them different. Internal consumers receive detached property views. Capture,
resolution, validation and inspection do not create or configure a live Session, construct transports, run authentication callbacks or
write to application streams merely to represent configuration.

Resolve and validate the completed choices before activation. For an SJM-owned Session, assemble the final properties before creating
it so constructor-consumed settings take effect. Preserve runtime object identity, direct-entry/default visibility and borrowed-resource
ownership. For a supplied Session, apply the validated choices to that same native instance after exclusive ownership is claimed;
its Authenticator, providers, address mapping and private cached state remain its own.

When applying debug choices, install the selected destination before enabling debugging. Owned Session construction must suppress raw
`mail.debug=true` bootstrap output until that destination is ready while preserving the property view and resolved native flag. Owned
Sessions retain existing Java/configured debug precedence; raw `mail.debug=true` does not override that selection. A live
private Session with debugging enabled is not an input snapshot.

Guard only known ineffective late construction changes on supplied Sessions. In particular, a Session-scoped event queue captures
the direct `mail.event.executor` object at Session construction; a requested replacement cannot retrofit that queue. The `session`
scope is case-insensitive. Equivalent already-present choices retain executor identity; an effective service-scoped overlay, including
a transport's default `folder` scope, remains eligible because its queue is created later. Conflict policy and
locks still select eligible declarations; permissive conflict handling cannot make a native constructor field mutable. Visible properties
do not establish how an application's earlier mutations affected private cached state.

[#969](https://github.com/bbottema/simple-java-mail/issues/969) tracks implementation and delivery. Passive capture completes the
unreleased #867 machinery. Property application order also corrects the published 9.3.9 owned-Session path.

### Initial consumers and adoption boundary

Connection configuration is the first complete consumer, with its behavior owned by [ADR 0038](0038-connection-configuration-conflicts.md).

Email subject selection is the second production consumer. Preserve eligible override, submitted value, then eligible default; empty values, suppression, template replacement, copying, repeated completion, exact-message boundaries and existing subject locks retain [ADR 0002](0002-email-defaults-and-overrides.md). Other Email fields and execution settings remain with their current implementations.

### Contract coverage

Each adopted setting and raw alias has a declared coverage category. Independent contract models enumerate feasible combinations of source, choice, representation, scope, policy and requirements. Coupled features include their multi-input interactions; bounded operation sequences cover editing and restoration. Expectations do not call production resolution or interpretation helpers.

Pure matrices establish resolution invariants. Public-builder and provider-boundary cases establish capture, application, inspection and cleanup. Finite category coverage does not claim exhaustive behavior for arbitrary application objects or unknown providers.

### Complete finite adapter contract (accepted 26 October 2026)

The maintainer requires full coverage of the supported finite adapter inventory. Classification alone is insufficient: each exact public setup
overload is invoked and checked, each canonical property and supported raw alias has a behavioral witness, and every adopted logical field and
consumer adapter is assigned an executable contract. Shared category proofs continue to avoid repeating a Cartesian product for every field.
Native provider access and grammar are separate axes. Angus parity witnesses execute the actual property access, parsing, factory lookup and
trust policy, intercepting only network/resource handoff. Expectations for deliberate SJM restrictions remain separate from provider parity.
State-carrying `toBuilder()` and copy-factory overloads remain setup routes even when their immutable holder has no setters. They preserve
supplied/removal states and borrowed identities while returning independent drafts; neutral zero-argument value-builder factories add no competing input.
For trusted hosts, preserve the provider's whitespace-token grammar without trimming nonseparator characters; compare interpreted membership
without changing the selected raw property or inspection order.

Normal verification enforces a fixed independent inventory against successful evidence from the current Maven invocation. A library gate remains
Java 11 compatible; the full reactor additionally requires CLI, Spring and Boot starter witnesses. Failed/skipped invocations, missing adapters,
stale runs and changed inventory fingerprints cannot contribute accepted evidence. Runtime membership discovery includes newly reachable setup
interfaces and inherited routes. No instrumentation or evidence API is added to the runtime library; support lives in the test artifact and tests.
The [configuration coverage guide](../CONFIGURATION_CONTRACT_COVERAGE.md) owns maintenance and gate usage. A complete result is a finite contract
claim, not a universal guarantee for unknown providers, arbitrary application code or all possible values.

## Alternatives

- More checks at individual setters or application sites retain competing interpretations and make final-choice behavior depend on the route taken.
- A universal merge algorithm would change deliberate differences between scalars, collections, compound policies and mandatory requirements.
- A general workflow engine, phase-service hierarchy or external rule registry adds flexibility not required by the two consumers.
- A connection-only data model would duplicate the common declaration and provenance concepts when the next configuration owner adopts them.
- Migrating every configuration path immediately would expand the change beyond the two consumers needed to establish the shared boundary.

## Consequences

Construction retains more explicit information until validation, and supported settings need clear interpretation and coverage classifications. The common model remains small while each feature's rules stay discoverable in its owner. Public usage and input-loading precedence remain unchanged; connection compatibility consequences continue to belong to ADR 0038 and its migration guidance.

## Complete layered adoption (accepted 26 October 2026)

The complete inventory includes standalone batch cluster/default settings and provider recipient/Email/Session fallbacks. These are genuine optional-module consumers, so the small foundation moves to core under the same internal package/type names, with an internal JPMS export. This supersedes its initial main-only placement. Core is the appropriate owner once the machinery is actually shared across modules; no optional module gains a dependency on main.

Converter option selection retains lazy fallback Session/governance creation. Provider-owned selection retains runtime negotiation and generated identifier timing. Per-recipient certificates remain authoritative over the governed Email fallback. Public APIs and the feature-owned interpretation/activation boundaries remain unchanged.

The maintainer extends the initial two-consumer boundary to every application configuration value assembled from multiple layers. This supersedes the initial adoption limit above; the deliberately small foundation and feature-owned rules remain the architecture. The issue tracks delivery of the expanded implementation.

Email adoption includes all scalar and whole-policy template contributions, the calendar pair, recipient/Reply-To/envelope additions, case-insensitive header selection, attachment/image contributions, encoding, delivery and receipt choices, fixed message metadata, local construction defaults and recipient/group default/fixed policies. Preserve existing source eligibility, null versus empty, suppression, supplied duplicates and ordering, conservative resource identity, copying/serialization and exact-message boundaries.

Mailer adoption includes pool/cluster, executor/queue, sending allowance, retry/failover, deadline, debug, telemetry, validation, logging, template selection and legacy-content choices as well as the existing connection consumer. Explicit Java, captured configuration and documented built-in fallback become typed declarations. Group replacement, explicit removal, reset and restoration retain their established feature meanings. Named node preparation does not transfer failover or retry execution ownership to the foundation.

Core remains the input-loading owner. Its public value builders collect data; source precedence and schema parsing produce immutable snapshots before consumer resolution. Main-owned adapters consume those typed snapshots. Single-source callback registration and send/close operations retain their existing ownership rather than acquiring artificial configuration layers. The adoption inventory classifies every property and public configuration family, including these justified boundaries.

The foundation shares deterministic scalar selection and ordered eligible declarations. Collection matching, header-name identity, compound completion, constraints, activation and resource effects remain with the owning feature. A completed value may be projected from a retained result when its feature has no further comparison requirement. ConnectionConflictPolicy continues to govern its existing connection scope only.

Public signatures and observable precedence remain unchanged. Ordinary Email setters store submitted choices; buildEmail creates a submitted Email without applying templates. Explicit completion or selected-Mailer preparation applies defaults/overrides. Mailer settings keep their documented construction and validation boundaries. A separate application plan is required where it protects effects, not for every scalar or collection.

A final source-level Javadoc audit compares every migrated declaration against the pre-change baseline, accounting for moved or corrected documentation and preserving useful examples, defaults, constraints, ownership, security caveats and links. Generated public documentation and CLI metadata must reflect the final sources. Finite behavioral models cover the adopted domains; provider/application behavior outside those categories remains outside a universal guarantee.

### Rule/category proof and representative wiring (accepted 26 October 2026)

The expanded implementation proves the shared rules over explicit source/choice/merge categories and all supported input routes, then checks representative API wiring and field/category membership. Exhaustive Cartesian products of all fields and contextual settings are not required. Keep deterministic category cases, meaningful transition examples and permanent regression reproductions; avoid repeating the same rule proof for every API field. Category classification and behavioral assertions establish different facts and neither substitutes for the other.

### Logical setting identity and complete Mailer preparation (accepted 26 October 2026)

The maintainer approved strengthening the two boundaries around selection. Each declaration and resolution now names a `ConfigurationSetting<T>`:
the logical target of supported input representations. A source `ConfigKey<T>` still identifies a loaded property. The resolver rejects candidates
for a different logical setting before eligibility or inheritance filtering, even when their Java value types match. Ordinary immutable lists
continue to carry declarations; no public registration mechanism is introduced.

Feature owners establish identity and applicability before flattening information. Header capture keeps original spellings and sources while
grouping case-insensitive names. S/MIME inner/outer declarations are resolved before constructing the header snapshot. Template resolution
retains suppression, first eligible display spelling and the previous last-matching-entry interpretation of legacy flat maps. Connection
adapters keep original property/setter labels and protocol applicability while assigning projected members a common logical target. Unknown
provider properties retain their literal identity without acquiring interpretation or guarantees.

Property interpretation also governs locks and live-state verification. TEXT members use provider-visible Strings, including inherited defaults
behind opaque direct entries. Factory object slots retain direct-entry access; factory class names use the TEXT view. Numeric and Boolean members
retain their provider direct-value rules. Non-String keys are preserved as opaque entries without invoking their rendering methods to invent names.
Explicit additional-property maps keep their literal-entry contract, including the documented omission of their inherited defaults.

The earlier connection-specific effect boundary is extended for Mailer construction:

```text
CapturedMailerInputs -> ResolvedMailerConfiguration -> ValidatedMailerPlan -> construct
```

Capture detaches mutable configuration structures, borrowed identities and the named-route topology once per build. It retains no live builder
for later resolution or construction. Resolve completes connection choices, debug fallback, operational choices and Email governance. Configured
signing-material reads retain their existing selection and stream-ownership rules; a replacement template still skips unused ordinary defaults.
Application callbacks and telemetry binding do not run during capture or resolution.

Only the controlled `ValidatedMailerPlan.validate(...)` path can produce construction input. It checks every owned node and route relationship,
including connection declarations and locks, execution compatibility, applicable optional-pool shape, governance requirements and shared allowance
consistency within the captured graph. Compare connection declarations before constructing the server representation so a representation failure
cannot hide the actionable source conflict. The existing BatchModule internal SPI owns pure pool validation and uses the same selected-cluster
interpretation as runtime registration; unused overrides remain unused.

Construction consumes frozen plan values without another builder read or precedence pass. It creates executors, binds observers and constructs
owned named children only after whole-graph validation succeeds. Borrowed executors, Sessions, callbacks and supplied Mailers retain identity
and ownership. Existing internal injection constructors continue to accept completed supplied facts rather than inventing declaration history.
Acquisition rollback covers newly owned executors and children even when failure precedes the Session-configuration body.

The plan certifies checks possible from captured input. Session ownership can change, optional providers can initialize differently, and established
pool/allowance state remains live. Keep atomic registration, post-initialization/selected-pool verification, cleanup and rollback. Type boundaries
enforce phase order and construction inputs; behavioral contracts establish interpretation and constraint completeness. Simple scalar consumers
such as subject selection retain direct resolution without a synthetic construction lifecycle.

### Supplied Session failure cleanup (accepted 7 November 2026)

Failed construction retains exclusive ownership of a supplied Session until its owned resources have been cleaned up and its planned
property/debug changes have been restored. Claim the Session before capturing its restoration snapshot. Release it only after restoration
finishes, so a replacement cannot receive late writes from the failed build. A rejected claim neither captures restoration state nor undoes
another owner's settings. Resource cleanup or restoration failure retains the existing claim and original/suppressed failure handling.

This completes the unreleased rollback ordering from #867 within [#969](https://github.com/bbottema/simple-java-mail/issues/969), following
[ADR 0015](0015-execution-views-and-transport-pooling.md#caller-supplied-session-baseline). It adds no public configuration choice or general
Session transaction facility. Native Session identity, borrowed resources and the settings retained after successful shutdown keep their
existing contracts. Which individual writes belong in the restoration plan remains separate from this ownership-ordering decision.

### Complete Session application and route reservations (accepted 7 November 2026)

The maintainer extended #969 to make validated application and failure restoration consume the same internal change description.
Each construction property set/removal, selected OAuth callback, initial proxy route, native debug update and converter installation
includes its restoration obligation. Capture original direct-entry absence and borrowed object identity before mutation, once per affected
setting. Restore only attempted mutations, marking each before invoking its mutator so a write that changes state and then throws is included.
Unreached properties and native setters must not acquire new cleanup side effects. Preserve inherited defaults. Public ConfigKey remains
a schema-bound input read contract, not a runtime restoration registry.

After claiming a supplied Session, compare its relevant captured baseline before application. String values compare by content; opaque
objects and native debug output compare by identity. Exclude this attempt's ownership marker. A changed baseline is rejected without
configuration writes or another resolution pass. Capturing, validation and this comparison neither invoke application callbacks nor
construct a temporary Session or Transport. A successful build discards restoration records and adds no work to the send path.

The complete owned route is one construction attempt. Reserve its shared/private allowance rules before constructing children or
allocating owned resources; the existing atomic registry check provides the reservation. Commit new rules only after the whole route
and final initialization succeed. Failure retires owned resources and releases only this attempt's provisional registrations, preserving
established rules and compatible concurrent successes. Unresolved cleanup retains dependent reservations and the Session claim.
Borrowed Mailers retain their own lifetime. Registry locks cover bookkeeping, never resource initialization or application code.

A configuration rejection anywhere in a private route must precede registration of every new pool.
Complete the real Session settings, provider checks, locks and observer setup on all owned Mailers first.
Prepare the batch module's registration inputs at that point, including the lazy credential source.
The module checks static pool compatibility before activation. Membership and deadline support
remain live checks because another participant can join or leave in the meantime.
Then register from the deepest child back to the primary, preserving cluster ownership. A runtime
startup failure can follow a successful child warmup. Retire each attempted registration, including
a partially started one, before restoring a supplied Session. Preserve the first failure and attach
cleanup failures to it, even when application code throws an undeclared checked exception.

This refines the unreleased construction work from #867/#755 while keeping configuration precedence, locks, optional-feature eligibility,
native Session/provider identity and successful-shutdown contracts. Known configuration incompatibility precedes Session application;
complete cleanup still handles later resource failures. [ADR 0015](0015-execution-views-and-transport-pooling.md) owns Session exclusivity
and [ADR 0029](0029-smtp-submission-failover.md) owns private-route lifetime.

### Inherited fixed OAuth2 token activation (accepted 1 November 2026)

Apply the provider-visible String interpretation to fixed-token activation when opening a transport, consistently with credential validation
and token resolution. A token inherited through a supplied Session's `Properties` defaults, including one behind an opaque direct entry,
remains visible without adding or replacing the direct `simplejavamail.oauth2.token` entry. Direct connections and the optional pool's
credential bridge use this same visibility, including sending, connection checks and authenticated probes. Existing pool-owned credential
aliases keep their separate role. The normal builder and direct-token paths retain their existing behavior.

The callback-provider slot remains a direct-entry object lookup, with lazy invocation and its existing validation and failure contracts.
Do not render, replace or remove opaque entries, flatten caller defaults, or change authentication mechanisms, precedence or TLS choices.
This correction adds no public API or setting. [#938](https://github.com/bbottema/simple-java-mail/issues/938) tracks the change for 10.0.0;
it completes the String-versus-resource interpretation shared with [ADR 0038](0038-connection-configuration-conflicts.md).

### OAuth2 eligibility on supplied Sessions (accepted 2 November 2026)

OAuth2 provider validation uses the completed effective configuration at the same boundary as other connection requirements. An owned Session
uses its selected OAuth preset. A supplied Session instead uses its current protocol and authentication mechanisms, including explicit
additional-property choices, irrespective of a historical strategy marker retained from an earlier Mailer. Reusing a Session after successful
completed shutdown does not restore the previous owner's authentication choice. An old OAuth marker likewise does not permit a provider when
the effective mechanism is no longer OAuth2.

Apply this distinction during preflight and Session application, including internal completed-facts construction. Preserve missing/conflicting
credential errors, lazy provider invocation, ordinary connection conflicts and locks, Session ownership and rollback. Do not rewrite the marker,
change authentication mechanisms or TLS policy, or add a public API or setting. This clarifies the supplied-Session baseline in
[ADR 0015](0015-execution-views-and-transport-pooling.md) and effective choices in [ADR 0038](0038-connection-configuration-conflicts.md).
[#958](https://github.com/bbottema/simple-java-mail/issues/958) tracks the correction of published 9.3.9 behavior for 10.0.0; #692 introduced providers.

### Current OAuth credentials on a pool registration (accepted 5 November 2026)

A successfully closed Mailer does not leave another credential authority for its replacement. Select the current fixed token,
callback or ordinary authentication using the same completed configuration, String/default visibility, direct-object lookup,
validation and locks as the direct connection path. Pass the lazy choice through the core-owned optional-module boundary;
the batch adapter supplies it explicitly to the selected pool registration under ADR 0015. Core/main do not depend on optional
pool implementation types.

Do not copy credentials into legacy pool OAuth properties. Preserve application-owned entries, opaque values and property
defaults without deleting or normalizing them. A new explicit registration uses only its selected supplier or ordinary Session
authentication, so a stale alias from an older registration cannot revive a removed callback or override a fixed token. This
supersedes the bridge-copy mechanism described by #938 above, while preserving its String visibility and ownership decisions.

Fixed tokens may use a constant supplier. Preserve callback laziness at physical connection/reconnection, conflict and missing
credential errors, original causes and no fallback after supplier failure. Standalone batch integration retains its documented
inputs through the same controlled handoff. No application-facing SJM method, configuration key or CLI option is added.
[#967](https://github.com/bbottema/simple-java-mail/issues/967) tracks the correction of published 9.3.9 behavior for unreleased
10.0.0; the compatible supporting registration API belongs to [SMTP Connection Pool #39](https://github.com/simple-java-mail/smtp-connection-pool/issues/39).

### CLI fingerprints follow default selection (accepted 1 November 2026)

The CLI's reuse identity must respect the same effective Email-default selection as Mailer construction. When an explicit replacement or
`withoutEmailDefaults()` makes ordinary configured security material unused, profile generation must not read those files or treat their
content rotation as a compatibility change. Existing ordered restoration remains meaningful: the CLI's `clearEmailDefaults` adapter restores
the captured defaults, corresponding to Java's `useConfiguredEmailDefaults()`.

Preserve reads and content identity for active material and requirements still demanded by locks. A primary Mailer's ordinary-default choice
does not suppress a selected named Mailer's independently resolved defaults. One-shot and daemon commands share the rule, with existing
configuration-directory ownership, path/inline-data interpretation, named-route selection, redacted identity and actual construction validation
unchanged. This clarifies reuse-profile eligibility rather than changing security policy, source precedence, public APIs or configuration keys.
The maintainer accepted the behavior under [#488](https://github.com/bbottema/simple-java-mail/issues/488). It is implemented for unreleased 10.0.0;
the issue tracks delivery.
