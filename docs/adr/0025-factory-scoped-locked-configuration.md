# ADR 0025: Factory-scoped locked configuration

- Status: Accepted
- Decision date: 2026-09-29
- Target: 10.0.0
- Implementation status: Original decision implemented for unreleased 10.0.0. The 2026-10-07 failover addendum is implemented and accepted under #755 for unreleased 10.0.0.
- Tracking: [#740](https://github.com/bbottema/simple-java-mail/issues/740)

## Context and decision drivers

The accepted 26 October 2026 extension of [ADR 0039](0039-explicit-configuration-resolution.md) captures Mailer lock facts as detached data,
then validates them across the complete owned failover graph before construction. Constraint validation and construction do not reread a
builder. Actual Session ownership, selected-pool requirements and established allowance registration remain runtime checks with rollback;
the plan does not freeze borrowed resources or disable mandatory requirements.

Inherited socket-factory class names remain subject to the custom-factory restriction under TLS locks, for both SSL and plain factory slots.
Caller and live Session checks use the same property-specific observation as declaration capture: inherited TEXT values remain visible behind
opaque direct entries, while direct numeric, Boolean and resource values retain their provider meaning. This observation rule does not turn
the ignored defaults of an explicit additional-property overlay into new declarations.

An application can receive centrally supplied mail configuration and still need to customize individual messages. Most settings should remain ordinary defaults: choose a different subject, add recipients, or use another timeout. A few settings may need to stay fixed within that configuration, such as the company relay, mandatory connection TLS, or an archive BCC recipient.

The existing defaults and overrides do not promise that restriction. Builder calls can replace ordinary configuration, Email suppression controls can skip templates, and exact messages deliberately bypass ordinary Email governance. Supplying more of those ordinary overrides through properties would make them easier to distribute, but would not make them non-removable.

The goal is to prevent unintended changes in applications that adopt a centrally supplied configuration. It is not to stop application code from deliberately choosing another configuration or transport.

The decision needs to balance the following:

- Centrally supplied values must survive later customization within the adopting factory, while ordinary settings remain customizable.
- Users should reuse familiar property names and types, without learning another public policy model.
- Message settings and operational settings must retain their existing owners rather than being forced into one Email template.
- Properties files and Spring YAML must support ordinary and locked values together, without a second runtime configuration loader.
- Required envelope behavior must survive the actual send path without changing exact or protected message bytes.
- The API must describe its local guarantee honestly, without implying control over application code or downstream delivery.

## Decision

Adopt factory-scoped locked configuration using a `simplejavamail.locked.` namespace. Store the resolved locks in the immutable configuration snapshot and reject conflicting customization through the existing configuration owners. This combines familiar configuration values with an explicit restriction that ordinary defaults and overrides do not provide.

### Declare locked values in a separate namespace

Support a locked counterpart for existing Simple Java Mail properties:

```properties
simplejavamail.locked.<existing-property-tail>=<value>
```

For example:

```properties
simplejavamail.smtp.port=587

simplejavamail.locked.smtp.host=relay.company.com
simplejavamail.locked.transportstrategy=SMTP_TLS
simplejavamail.locked.defaults.requiretls=true
simplejavamail.locked.defaults.bcc.address=archive@company.com
```

The locked entry contains the configured value, not a Boolean marker referring to a separate ordinary value. Reuse the existing property's type, parser, validation, sensitivity rules and metadata definition. The `defaults` part of a message property's name identifies its existing configuration route; a locked counterpart is not a suppressible Email default.

Ordinary and locked values coexist naturally in nested YAML:

```yaml
simplejavamail:
  smtp:
    port: 587
  locked:
    smtp:
      host: relay.company.com
    transportstrategy: SMTP_TLS
    defaults:
      requiretls: true
      bcc:
        address: archive@company.com
```

Both examples use the implemented configuration syntax.

### Keep locks on the factory's immutable snapshot

Locks belong to `SimpleJavaMailConfig`, alongside the resolved configuration captured by the factory. Every Mailer created from that factory inherits them. Creating another Mailer from the same factory does not remove a lock. Deliberately creating an independently configured factory remains possible.

Configuration-source resolution and subsequent customization are separate concerns. Keep the existing source precedence when resolving ordinary and locked entries into the snapshot. A lock is not a privileged configuration source or a trust ranking among property files, environment variables and application code. An ordinary property cannot displace its locked counterpart, regardless of where that ordinary value came from.

For a locked single-value setting, the locked value supplies the effective configuration. Reject explicit customization that conflicts with it; allow the same parsed value. Ordinary, unlocked settings remain customizable as before. Detect conflicts at the appropriate builder or preparation boundary, before an incompatible operation reaches submission, rather than silently accepting a customization that will not take effect.

### Socket timeout lock scope (accepted 22 October 2026)

The independent timeout choices in [ADR 0003](0003-immutable-configuration-snapshots.md#independent-socket-timeout-choices-accepted-22-october-2026)
retain this rule for each socket operation. A locked connect, read or write timeout constrains only that operation, leaving the
other two independently configurable. A locked shared session timeout requires all three to have that common value. Conflicting
applicable lock values are invalid; neither a more specific name nor a later ordinary setting chooses which requirement wins.

Apply the same scope to locked raw Jakarta Mail timeout properties. An explicit typed choice, reset or raw overlay that conflicts
with an applicable lock rejects; compatible values are allowed. Locks also apply to supplied Sessions without authorizing ordinary
inherited defaults to replace their remaining settings. [#845](https://github.com/bbottema/simple-java-mail/issues/845) tracks
this accepted clarification for unreleased 10.0.0.

### Use the existing configuration owners

Apply message-related locks through Email governance and operational locks through the existing Mailer configuration owners. Do not add a requirement enum, a third public Email template, or feature-specific Mailer setters for message settings.

Per-email default/override suppression must not remove a lock. Neither replacement of ordinary templates nor selection of a different send entry point may silently bypass it. Preserve the existing unlocked defaults/overrides behavior; locks are an explicit additional restriction on participating factories.

Collections retain their meaningful additive behavior. A locked archive BCC requires that recipient's inclusion in the actual SMTP submission envelope. It does not replace or freeze the complete recipient list. Checking only the Email's BCC getter is insufficient if an explicit envelope or receiver override later changes who receives the message. This requirement is about including the recipient in the submission, not guaranteeing delivery to the archive.

For [queue finalization](0046-finalizing-mail-for-queued-submission.md), resolve the required archive address before protecting composed content. Keep the mailbox in delivery, validation and encryption-recipient decisions while omitting its private address from the outgoing Bcc header. A separately locked display name is a content requirement that exact submission cannot add. Never remove headers from supplied exact bytes. A mandatory delivery-notification request must remain mandatory when the application stores the exact EML and its delivery envelope separately.

A receiving Mailer combines its own required destinations with any archive requirement carried by the supplied draft or [selected from a completed template](0037-repeatable-email-completion.md#locked-configuration-remains-binding). This still applies when the receiving factory has no locks of its own. Inspect the rehearsal's delivery envelope before redirecting test mail.

An application can also [reuse a completed Email as a template](0046-finalizing-mail-for-queued-submission.md#reusing-an-approved-email-as-a-template-15-december-2026). Only the values contributed by that template carry their submission restrictions into the new message. The sending factory keeps its own lock policy. A custom sender can inspect a mandatory request on the Email even after the application has made an editable copy.

Do not assume every collection or compound value can use one generic merge rule. Use the existing setting's meaning and value boundary when deciding what must be retained and what constitutes a conflict.

### Message locks and targeted diagnostics

Accepted 27 December 2026 for [#1001](https://github.com/bbottema/simple-java-mail/issues/1001) and
[#1002](https://github.com/bbottema/simple-java-mail/issues/1002). Implemented for 10.0.0.

A company can require an archive copy on every invoice. Its administrator still needs to check whether the relay
accepts a single customer address in isolation. Adding the archive to that diagnostic would disclose an extra address
and could obscure which permission is missing.

When an [envelope preview](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content) or
[recipient probe](0020-dedicated-smtp-connection-diagnostics.md#the-input-determines-the-question) starts with an Email,
honor the applicable message locks along the inspected route, including the mandatory archive. An explicit envelope or
recipient list defines a diagnostic sample. Leave that sample free of message templates and message locks. The Mailer’s
connection restrictions apply to every network check. An actual submission always enforces its own applicable locks,
including when it uses a previously inspected envelope.

### Preserve exact and protected content

Locks do not authorize rewriting exact EML, signed content or other protected message bytes. Honor compatible envelope-only locks without changing those bytes. If a path cannot honor a lock while preserving its other contracts, reject the incompatible operation instead of silently ignoring the lock or rewriting the content.

For example, an archive recipient must appear in the real envelope, but adding that recipient must not silently break the existing encryption-recipient contract. A content-related lock on an exact message cannot be implemented by reconstructing the message. The implementation must establish which requirements it can honor or verify and reject unsupported combinations clearly.

Apply the same reasoning at provider boundaries. A caller-owned Session, CustomMailer or third-party provider must not silently bypass an applicable lock. Establish what Simple Java Mail can guarantee before delegating, and reject an incompatible path where it cannot uphold the requirement. This decision does not claim that all such paths already support locks, or that a submission receipt proves downstream compliance.

### Keep Spring on the shared loader

Spring continues resolving values through `Environment` and `SpringEnvironmentConfigSource` into the shared configuration loader and immutable snapshot. Do not introduce a second runtime binding or resolution route for locks.

`SimpleJavaMailProperties` remains an IDE-metadata model, not the runtime configuration binder. Its leaf fields do not become wrapper objects. Reuse the existing property definitions to provide metadata for locked counterparts, without duplicating types, parsers or sensitivity rules. Preserve plain-Spring support without adding a Boot runtime dependency.

## Alternatives considered

### Ordinary property-backed overrides

This would reuse the existing override mechanism and make centrally supplied values easier to distribute without introducing locks. It is useful when those values should remain replaceable.

Rejected for this requirement because existing overrides can be replaced or suppressed, and exact messages bypass ordinary Email governance. Distribution is not the same as restricting later customization. Making ordinary overrides non-removable would instead change their established contract, including for callers that did not opt into locking.

### A third `policyOverrides` Email template

An additional non-suppressible Email template would resemble the existing defaults/overrides API and could reuse its message-configuration routes. It would also let applications express message policy using familiar Java builders.

Rejected because it introduces another public configuration layer and cannot naturally represent Mailer-owned settings such as the relay, connection TLS or timeouts. Covering those would require a second policy surface or moving operational settings onto Email. Reuse the internal governance routes without introducing a third public template.

### A dedicated requirement enum or policy model

Named requirements could offer a small vocabulary for selected guarantees, such as requiring onward TLS, and make those supported cases easy to discover.

Rejected because that vocabulary would duplicate existing configuration concepts and need to grow independently as new settings become relevant. It would also need additional mechanisms for values such as an archive address. The chosen scope is restrictions on existing configured values, not a separate language for evaluating compliance or minimum security levels.

### Suffix-based locks and wrapped property leaves

A suffix such as `simplejavamail.smtp.host.locked` puts the locked counterpart close to the ordinary property's name. A wrapper containing `value` and `locked` could express both parts explicitly.

Rejected because a single value at `smtp.host` and a nested `smtp.host.locked` cannot occupy that same location naturally in nested YAML. Wrapped leaves would change the configuration shape for ordinary values and multiply metadata structures. Spring does not require that redesign: `SimpleJavaMailProperties` is an IDE-metadata model, while the shared loader reads values through `Environment`.

### A separate `locked` namespace on the factory snapshot

Selected because it accommodates message and operational settings without changing their ownership, keeps ordinary and locked values distinct in properties and YAML, and reuses existing types and parsing. Factory ownership gives all participating Mailers the same restrictions without introducing process-global state.

The cost is explicit lock handling in the schema, diagnostics and customization paths. Reusing a property definition does not make its locking semantics automatic: conflicts in single-value settings, additive collections, compound values and provider boundaries still need deliberate handling and tests.

## Consequences and tradeoffs

### Benefits

Applications can vary ordinary settings while keeping selected centrally supplied values fixed within one factory. Creating another Mailer from that factory does not accidentally discard those restrictions. The configuration stays recognizable, and Spring users keep the same runtime loading path.

The decision preserves the distinction between message and operational configuration. It also preserves the meaning of additive requirements: an archive BCC requires inclusion, not replacement of the application's complete recipient list.

### Costs and limitations

Implementation and maintenance become more demanding. Conflicts must be detected across builder customization, template replacement, suppression and send preparation. Future configuration additions need to account for lock behavior as well as ordinary precedence; reusing a parser alone is insufficient.

Diagnostics and IDE metadata must distinguish ordinary and locked entries without exposing secret values or drifting from the canonical property definitions. Source precedence explains where the configured value came from; it does not by itself explain why later customization was rejected.

Some operations that work with ordinary configuration will be rejected when locks are enabled. Exact content, recipient encryption and opaque provider paths can make a requirement impossible to honor. Preserving those contracts means rejecting incompatible operations rather than promising universal compatibility or quietly dropping the restriction. Unlocked configuration retains its existing behavior.

The guarantee remains local to the adopting factory. Independent factories are still possible, and including a requirement in an SMTP submission does not establish downstream compliance or final delivery.

## Boundaries

### Local configuration restrictions, not a security sandbox

Application code can use a different factory, another library, or a transport directly. Adopting the factory is the boundary of participation; the lock protects configuration within that boundary, not against code that intentionally leaves it. There is no server-verifiable configuration hash or authentication protocol in this decision.

At this boundary, the previously discussed names "locked" and "enforced" describe equivalent behavior: conflicting customization is rejected and the configured requirement remains applicable. The chosen name describes a local configuration restriction without suggesting organization-wide control. Renaming it does not make it stronger or weaker.

### Caller-supplied Session settings

The Session baseline in [ADR 0015](0015-execution-views-and-transport-pooling.md#caller-supplied-session-baseline) does not suppress locks.
An applicable locked timeout, local binding, EHLO or TLS choice is resolved explicitly, then verified against the effective Session settings.
Ordinary SJM defaults are not mandatory overlays. A standard SMTP/SMTPS Session does not need SJM's historical marker for those checks;
an opaque protocol or hidden credentials still requires rejection where the lock cannot be honored reliably. Validate conflicting explicit
customization before changing the Session, and retain the existing post-initialization check for managed-provider safeguards.

### Existing settings, not a new compliance framework

The namespace applies to existing Simple Java Mail configuration. It does not justify duplicating Angus settings or expanding provider-specific configuration merely to offer more locks. Do not introduce a general-purpose compliance evaluator or duplicate message settings on Mailer.

First-hop TLS and onward REQUIRETLS remain different settings. Locking either one does not establish final delivery or downstream behavior. Exact-message preservation and the existing configuration-owner boundaries remain in force.

## Accepted addendum: delegation to approved failover Mailers (2026-10-07)

**Status: Accepted; implemented and accepted under [#755](https://github.com/bbottema/simple-java-mail/issues/755) for unreleased 10.0.0.**
This extends the lock contract for the accepted failover design in [ADR 0029](0029-smtp-submission-failover.md).
It does not describe behavior delivered by the original #740 implementation or approve unrelated cross-factory operations.

A logical send must not silently lose its mandatory message requirements when it delegates to an approved failover, including a Mailer
from another factory. Retain the initiating Mailer's applicable message locks and those of participating failover Mailers. Each selected destination
keeps its own connection settings and locks; the initiating Mailer continues owning execution, cancellation and the overall deadline.
This extends participation for that logical send without merging immutable snapshots, runtime state or ordinary Email templates.

For example, a mandatory archive BCC or onward REQUIRETLS survives fallback. A failover Mailer may use its own locked host and credentials rather
than being forced to match the primary's host. Connection TLS and certificate verification remain configured per approved destination;
a company requiring TLS everywhere must configure and lock it on every eligible route. Do not infer equivalence or a minimum-security
ordering between fixed transport-strategy values, and do not disable verification to make a failover Mailer usable.

Failover relationships must be centrally configurable and lockable through the existing mechanisms, so application customization cannot
silently replace a permitted alternative with an arbitrary relay or clear the restriction. The accepted named-configuration model in
[ADR 0029](0029-smtp-submission-failover.md#accepted-named-mailer-configuration) captures independently configured alternatives through
the shared loader. A locked reference protects the resolved permitted relationship and its nested alternatives, not merely a matching
name; destination values that must remain fixed retain their own locks. The relationship uses `simplejavamail.locked.failover.mailer`,
and destination locks use `simplejavamail.locked.mailers.<name>.<existing-property-tail>`. Policy fields under
`simplejavamail.locked.failover.*` are checked separately from the relationship. Ordinary unlocked failover configuration remains available without a separate approval workflow. Neither a hostname
nor an arbitrary instance claiming the same name establishes permission to replace a locked failover.

Keep existing lock semantics: equal parsed values are compatible, conflicting fixed values are rejected, and required recipients must
remain in the actual envelope. A participating failover's conflicting lock cannot be ignored or overwritten by the initiating Mailer.
Clearing/suppressing ordinary templates and preserving exact/protected bytes do not permit silently dropping a requirement. Detect known
composition conflicts before sending, and check runtime-only facts before submission; errors identify the locked properties and when
the configuration owner must provide a compatible failover. Do not route around a lock conflict.

This remains a local guarantee for the adopted sending path. Deliberately calling an independently configured factory or Mailer directly
remains possible; the feature is not an organization-wide security boundary. Do not add a public lock-propagation mode, an ignore-locks
switch, another Email template or a compliance evaluator.

ADR 0029 owns the [decision matrix](0029-smtp-submission-failover.md#decision-matrix),
[concrete ownership matrix](0029-smtp-submission-failover.md#ownership-matrix), approved-route examples, nested traversal,
configuration representation and future verification obligations. This addendum owns the lock contract they must preserve.

## Related decisions

The following records retain their existing unlocked behavior. This ADR adds an opt-in restriction at their existing configuration owners.

| Record | Relationship |
| --- | --- |
| [0001: Email configuration scopes](0001-email-configuration-scopes-and-inheritance.md) | Keep message, recipient and operational ownership where it belongs; do not duplicate message setters on Mailer. |
| [0002: Email defaults and overrides](0002-email-defaults-and-overrides.md) | Retain ordinary template precedence, collection behavior and suppression. A lock is not another suppressible template. |
| [0003: Immutable configuration snapshots](0003-immutable-configuration-snapshots.md) | Keep source resolution and factory isolation. The snapshot additionally carries the restrictions on later customization. |
| [0004: Configuration provenance diagnostics](0004-configuration-provenance-diagnostics.md) | Preserve safe provenance and redaction, and distinguish locked declarations from ordinary values in diagnostics. |
| [0005: Spring integration](0005-spring-integration-and-boot-compatibility.md) | Keep Environment-based construction and the separation between runtime loading and IDE metadata. |
| [0013: Exact EML submission](0013-exact-eml-submission.md) | Preserve authoritative bytes and the ordinary template bypass. That bypass must not silently remove a lock; reject incompatible operations. |
| [0023: Per-message REQUIRETLS](0023-per-message-requiretls.md) | Keep onward TLS separate from connection TLS. A locked REQUIRETLS value is non-suppressible within the factory, unlike the existing ordinary default. |
| [0028: Per-email recipient rejection handling](0028-per-email-recipient-rejection-handling.md) | Implemented under #754: lock either Boolean choice at the existing Email owner, preserve exact bytes, and reject conflicting advanced settings or unsupported providers. |
| [0029: SMTP submission failover](0029-smtp-submission-failover.md) | The accepted addendum above defines lock ownership during delegated sends; ADR 0029 supplies the route-specific matrices, boundaries and implementation obligations. The #755 implementation is accepted for unreleased 10.0.0. |
| [0030: Safe mail-send retries](0030-safe-bounded-mail-send-retries.md) | The local #756 candidate retains applicable locks across stable same-destination replay and reuses locked counterparts for policy settings. Retry is not an escape around a conflict; verification is complete; production-only review remains pending. |
| [0034: Optional OpenTelemetry](0034-optional-opentelemetry-integration.md) | Lock activation and endpoint-reporting permission separately. Allow equal choices and reject conflicts through reset/clear. A local activation lock does not install an SDK or guarantee export. |
| [0048: Relay public-key pinning](0048-tls-public-key-pinning.md#keep-the-pin-lock-independent-of-trust-and-hostname-locks) | Lock the approved key set independently of certificate trust and hostname verification. A custom TLS factory is compatible with a pin lock when the provider can still enforce the pins and all other applicable locks. |

## Implementation status and verification obligations

Implementation under [#740](https://github.com/bbottema/simple-java-mail/issues/740) targets unreleased 10.0.0. Follow the [API expansion workflow](../API_EXPANSION_WORKFLOW.md) and [coding guide](../CODING_STYLE_GUIDE.md). Maintain coverage for:

- **Resolution and conflicts:** reuse schema parsing and validation, retain source precedence, allow equal parsed values, reject conflicting explicit customization, and keep unlocked behavior unchanged. Verify copying, clearing, builder reuse and replacement templates cannot accidentally lose a lock.
- **Factory isolation:** all Mailers from one snapshot inherit its locks; separately configured factories and concurrent loads remain isolated. Do not introduce process-global lock state.
- **Diagnostics:** retain the source of each locked value and distinguish it from an ordinary counterpart. Reuse redaction and safe display formatting; conflict messages and metadata must not expose secrets.
- **Spring and metadata:** cover properties files, nested YAML, profiles, placeholders and existing aliases or wildcard entries where applicable. Verify IDE metadata coverage without turning the metadata model into a runtime binder.
- **Message and envelope handling:** cover single-value, compound and additive collection settings through ordinary sends, batches, open connections, validation and rehearsal. Check the actual envelope after receiver overrides, including required archive recipients and relevant encryption-recipient handling.
- **Exact and protected messages:** prove unchanged bytes for compatible operations and clear rejection for incompatible requirements. Do not silently exempt exact submission or apply ordinary composition templates to it.
- **Ownership and providers:** characterize selected cluster configurations, caller-owned Sessions, CustomMailer and provider adapters. Keep checks with the responsible owner and reject unsupported combinations before submission rather than claiming a guarantee the chosen path cannot provide.

These are continuing implementation and test obligations, not proof from the ADR itself. GitHub owns delivery status; commit and CI records identify the revisions and checks actually run.

### Implementation boundaries

- `ConfigLoader` resolves ordinary and locked namespaces separately, parses the winning effective values once, and retains concrete lock values and sources in `ConfigurationLocks`. Snapshot copies preserve locked names. No runtime tracker or process-global state is added.
- Mailer builders check their final values before resource initialization. `LockedSmtpConfiguration`, retained with the existing Session conversion context, checks low-level properties and the actual selected cluster owner. A Session cannot belong to two live Mailers, with or without locks. A locked SMTP username or password requires factory-owned authentication: matching visible Session properties cannot rule out cached credentials or an Authenticator selecting different credentials. Custom TLS ownership is rejected when it prevents checking applicable locks.
- `LockedEmailConfiguration` reapplies message restrictions after ordinary governance. `LockedMessageProtection` checks individual key/certificate/algorithm fields rather than freezing unrelated configuration. Required recipients are included in the actual envelope, including override receivers, before recipient-rate accounting.
- Exact EML uses the same immutable source bytes. Compatible envelope changes and matching readable headers are allowed. Duplicate Subject, From or Reply-To fields prevent confirming a lock on that header, even when the parsed getter matches; inspect original headers without copying or reading the body. One Reply-To field may still contain multiple addresses. A requirement needing content or signature changes is rejected. Operational `defaults.*` settings are not mistaken for message-content requirements.
- Locked DSN is marked explicitly on the provider-neutral `DeliveryEnvelope`. The backwards-compatible adapter capability defaults to unsupported, so an older adapter that accepts generic envelope options cannot silently omit this requirement. Angus checks usable DSN and rejects contradictory raw return options before MAIL FROM. This does not promise that a notification arrives.
- Spring enumerates both namespaces through `Environment`. The locked metadata root reuses ordinary nested property classes; no runtime wrapper model is introduced. The CLI loads the same snapshot, and its daemon profile identity includes the restrictions as well as effective values.


## Interpreted sender-address locks (accepted 23 October 2026)

From and bounce address locks reuse the ordinary singular mailbox interpretation. Compare and apply the parsed mailbox address rather than comparing that address with its original named-mailbox source string. Compatible named/bare forms may therefore express the same locked address without a false conflict. Use the same interpreted representation when comparing these address locks between participating owners, while retaining existing address case semantics and real-conflict rejection.

An address lock protects the mailbox address; an embedded display name remains an ordinary parsed default unless a separate name lock fixes it. Keep separate name locks, template replacement/suppression, strict singular outgoing validation, malformed-source interpretation, exact/protected message compatibility and required recipients under their existing contracts. This adds neither a general canonicalization rule nor a new parser. [#740](https://github.com/bbottema/simple-java-mail/issues/740) tracks implementation and delivery for unreleased 10.0.0.

## Connection conflict policy (accepted 24 October 2026)

ADR 0038 adds a default-strict connection conflict policy independently of value-specific locks. Both modes honor every applicable lock, including a locked connection conflict policy. Validate typed/raw proxy conflicts against the resolved remote endpoint and compare managed factory decorators with their original application delegates. ADR 0043 removes generated loopback routing and bridge-port requirements. Permissive ordinary resolution never grants permission to defeat a lock. See [ADR 0038](0038-connection-configuration-conflicts.md), accepted under [#867](https://github.com/bbottema/simple-java-mail/issues/867). Implementation is tracked separately from design acceptance.

## Shared configuration resolution (accepted 25 October 2026)

[ADR 0039](0039-explicit-configuration-resolution.md) retains feature-owned constraint semantics while sharing declaration mechanics. Adopted connection paths compare supported typed and raw representations consistently before applying a validated plan; locks cannot silently mask a contradictory customization. Reusable requirements still check provider initialization and selected pool members. Authenticated proxy inspection and requirements name the actual remote endpoint under ADR 0043. Subject resolution retains the existing Email lock owner.

Implemented for unreleased 10.0.0 under [#867](https://github.com/bbottema/simple-java-mail/issues/867); publication remains pending.

## Shared layered resolution (accepted 26 October 2026)

All layered Email/Mailer adapters adopted by ADR 0039 preserve the mandatory restriction owner. Shared selection does not weaken a lock, change its validation boundary, or apply ConnectionConflictPolicy outside connection configuration. Domain-specific lock comparison remains with the feature that understands the value. See [ADR 0039](0039-explicit-configuration-resolution.md) and [#867](https://github.com/bbottema/simple-java-mail/issues/867).
