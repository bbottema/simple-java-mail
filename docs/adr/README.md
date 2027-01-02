# Architecture decision records

The accepted 8 November [#976](https://github.com/bbottema/simple-java-mail/issues/976) correction parses CLI integer options at their declared
width, rejecting Boolean words, fractions and overflow before builder invocation. [ADR 0018](0018-cli-from-builder-contracts.md#integer-option-input-accepted-8-november-2026)
owns the translation; ADR 0039 retains adapter binding. Valid values and option-specific range checks keep their existing meaning.

The accepted 8 November [#961](https://github.com/bbottema/simple-java-mail/issues/961) follow-up includes address recoveries performed
while materializing embedded Outlook messages in the root Email's Problems. [ADR 0041](0041-email-source-inspection-and-problems.md#problems-and-immutable-input-identity)
preserves child source references, original identities and qualified locations. The issue tracks implementation and delivery separately.

The accepted 8 November [#974](https://github.com/bbottema/simple-java-mail/issues/974) correction keeps missing Outlook dates absent while preserving readable message content and the existing client-submit/source-date selection. [ADR 0035](0035-tolerant-reading-and-strict-production.md) owns interpretation; ADRs 0036/0041 retain snapshot and source-evidence ownership.

The accepted [#975](https://github.com/bbottema/simple-java-mail/issues/975) change retires #201's fabricated Outlook From address. [ADR 0041](0041-email-source-inspection-and-problems.md) keeps missing sender facts unavailable and retains source evidence; outgoing validation and deliberate sender/default configuration remain separate.

The accepted [#488](https://github.com/bbottema/simple-java-mail/issues/488) cache follow-up selects an eligible idle Mailer during capacity eviction, including when an older entry is still constructing. [ADR 0019](0019-local-cli-daemon.md) preserves active leases, pending construction, shutdown and close-once ownership. The issues track implementation and delivery separately from these accepted decisions.

The accepted 8 November [#967](https://github.com/bbottema/simple-java-mail/issues/967) follow-up keeps unused SMTP credentials and pool
registration inactive when CustomMailer owns delivery, including with optional batch support. [ADR 0038](0038-connection-configuration-conflicts.md#inactive-oauth-settings-with-custommailer-accepted-8-november-2026)
owns the inactive-route boundary. The [#726](https://github.com/bbottema/simple-java-mail/issues/726) follow-up closes a simple batch's
acquired transport after lifecycle setup failure while preserving primary/suppressed failures and cancellation-through-close ordering;
[ADR 0015](0015-execution-views-and-transport-pooling.md#simple-batch-setup-cleanup-accepted-8-november-2026) owns that cleanup boundary.
Both issues track implementation and delivery separately from the accepted decisions.

The accepted 8 November [#973](https://github.com/bbottema/simple-java-mail/issues/973) correction preserves interrupted automatic-image
reads during composition and conversion, retaining required-read causes while ordinary optional misses and socket timeouts keep their
existing behavior. ADRs [0035](0035-tolerant-reading-and-strict-production.md) and [0036](0036-structural-message-snapshots-and-borrowed-content.md)
own cancellation, acquired-stream cleanup and image-pass atomicity; the issue tracks implementation and delivery.

The accepted 8 November [#704](https://github.com/bbottema/simple-java-mail/issues/704) follow-up keeps contradictory OpenPGP multipart
subtype/protocol pairs UNKNOWN across ordinary/exact import and optional-module presence or absence. [ADR 0008](0008-minimal-mime-structures-and-protection-order.md)
owns those unestablished facts without changing correctly paired envelope processing or ordinary non-OpenPGP recognition.

The accepted [#788](https://github.com/bbottema/simple-java-mail/issues/788) follow-up keeps Session diagnostic formatting inert when
DEBUG is disabled and describes opaque application objects safely when enabled. [ADR 0004](0004-configuration-provenance-diagnostics.md#opaque-session-values-and-disabled-logging-accepted-7-november-2026)
owns this automatic-rendering behavior without changing provider configuration or explicit property access.

The accepted [#972](https://github.com/bbottema/simple-java-mail/issues/972) correction makes malformed HTML image URLs follow the existing
required/optional resolution choice even when a valid URL base is configured. [ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md#optional-malformed-image-sources-accepted-7-november-2026)
owns source-resolution behavior; ADR 0003 retains selected-base validation before content access.

The accepted 7 November [#961](https://github.com/bbottema/simple-java-mail/issues/961) Sender follow-up retains one source-linked
observation when an actual address grammar failure falls back to Sender. [ADR 0035](0035-tolerant-reading-and-strict-production.md#observations-for-a-selected-sender-fallback-accepted-7-november-2026)
keeps selected-source recovery and provider authority; [ADR 0041](0041-email-source-inspection-and-problems.md#problems-and-immutable-input-identity)
owns the observation and original source identity. Unused Sender fields do not gain a new inspection pass.

The accepted 7 November [independent-file clarification under #704](0008-minimal-mime-structures-and-protection-order.md#independent-smime-files-after-opening-openpgp-mail-accepted-7-november-2026)
keeps supported S/MIME attachment interpretation and requested decryption available after OpenPGP exposes readable content. Parent
protection facts, original files and bytes retain their owners; ADRs 0035/0040/0041 preserve interpretation, promotion and source observations.
The issue tracks this unreleased incoming-protection follow-up.

The accepted 7 November OpenPGP follow-ups under [#704](https://github.com/bbottema/simple-java-mail/issues/704) require interpretable
declarations before concluding that protection is absent, and avoid OpenPGP serialization of ordinary non-OpenPGP MIME input.
[ADR 0008](0008-minimal-mime-structures-and-protection-order.md#openpgp-declaration-validity-and-unused-content-accepted-7-november-2026)
owns recognition and protection facts; ADRs 0035/0036/0041 retain source evidence, cancellation and selected-content read ownership.
The issue tracks implementation and delivery of these unreleased feature refinements.

The accepted [#704](https://github.com/bbottema/simple-java-mail/issues/704) and [#822](https://github.com/bbottema/simple-java-mail/issues/822)
declaration-read follow-ups keep unrecognized S/MIME facts unknown, preserve the ordinary source-read observation and propagate typed
interruption even during unavailable inspection. [ADR 0008](0008-minimal-mime-structures-and-protection-order.md#smime-declaration-read-failures-accepted-7-november-2026)
owns the protection facts; ADRs 0035 and 0041 retain their cancellation, source-evidence and ownership roles.

The accepted [#488](https://github.com/bbottema/simple-java-mail/issues/488) validation follow-up keeps full
governed MIME preparation separate from sending-resource construction.
[ADR 0014](0014-send-time-rehearsal.md#cli-preparation-without-sending-resources-accepted-7-november-2026) owns the
shared preparation path,
[ADR 0019](0019-local-cli-daemon.md#validation-reuses-only-ready-mailers-accepted-7-november-2026) limits daemon
reuse to ready compatible Mailers, and
[ADR 0018](0018-cli-from-builder-contracts.md#internal-validation-entry-point-accepted-7-november-2026) keeps the
execution adapter outside generated options.

The accepted [#971](https://github.com/bbottema/simple-java-mail/issues/971) correction keeps generated image Content-IDs ASCII across
JVM locales. [ADR 0008](0008-minimal-mime-structures-and-protection-order.md#locale-independent-generated-image-identifiers-accepted-7-november-2026)
owns this generation rule; explicit IDs and strict UTF-8 transport requirements retain their existing roles.

The accepted #961 optional-field recovery follow-up keeps unreadable address facts unavailable when no raw fallback exists, retaining
their Problems and readable neighbors without weakening typed recipient invariants. ADRs [0035](0035-tolerant-reading-and-strict-production.md#optional-field-recovery-without-source-text-accepted-7-november-2026)
and [0041](0041-email-source-inspection-and-problems.md) govern this existing unreleased inspection contract.

The accepted 7 November follow-ups under [#969](https://github.com/bbottema/simple-java-mail/issues/969) and
[#704](https://github.com/bbottema/simple-java-mail/issues/704) make construction effects explicit and keep signed-only Outlook verification
outcomes consistent. ADRs [0039](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026) and [0015](0015-execution-views-and-transport-pooling.md) own
complete Session application/restoration and provisional whole-route allowances; [ADR 0008](0008-minimal-mime-structures-and-protection-order.md#signed-only-outlook-verification-outcomes-accepted-7-november-2026)
preserves processing ERROR separately from INVALID while retaining readable content. The owning issues track implementation and delivery.

The 7 November [supplied-Session cleanup clarification](0039-explicit-configuration-resolution.md#supplied-session-failure-cleanup-accepted-7-november-2026)
under [#969](https://github.com/bbottema/simple-java-mail/issues/969) retains exclusive ownership through failed-construction cleanup and
restoration. [ADR 0015](0015-execution-views-and-transport-pooling.md#caller-supplied-session-baseline) keeps the ownership boundary; the
issue tracks implementation and delivery of this unreleased integration follow-up.

The 5 November [Session integration follow-up](0039-explicit-configuration-resolution.md#passive-session-capture-and-construction-order-accepted-5-november-2026)
under [#969](https://github.com/bbottema/simple-java-mail/issues/969) makes capture data-only and assembles properties before owned Session
creation. [ADR 0038](0038-connection-configuration-conflicts.md#explicit-protocol-and-provider-selection-accepted-5-november-2026) owns
explicit protocol interpretation, provider-owned OAuth usernames and standard provider-selector conflicts;
[ADR 0015](0015-execution-views-and-transport-pooling.md#native-session-state-and-initialization-accepted-5-november-2026) preserves native
Session state and resource ownership. These decisions are accepted; #969 tracks implementation and delivery.

For project setup and contributor or maintainer workflows, start with [Developing and maintaining Simple Java Mail](../CONTRIBUTING.md).

These records explain API and architecture decisions that should survive individual features and refactors. Read the relevant accepted decision before changing the public API. Each record links its implementation and evidence; the [topic index below](#find-documentation-by-topic) connects architectural decisions with their supporting guides and concurrency details.

The 6 November review accepts refusing invalid lock-file paths before acquisition under [#488](https://github.com/bbottema/simple-java-mail/issues/488),
preserving typed interruption during optional delivery-report processing under [#763](https://github.com/bbottema/simple-java-mail/issues/763), and
retaining acquired report prefixes with source-linked observations under [#961](https://github.com/bbottema/simple-java-mail/issues/961).
ADRs [0019](0019-local-cli-daemon.md#lock-file-acquisition-safety-accepted-6-november-2026),
[0035](0035-tolerant-reading-and-strict-production.md#failure-and-security-boundaries) and
[0041](0041-email-source-inspection-and-problems.md#captured-content-and-read-ownership) own these existing unreleased feature boundaries.
The issues track implementation and delivery; acceptance alone does not claim completion.

The accepted 5 November [registration-owned authentication decision](0015-execution-views-and-transport-pooling.md#authentication-belongs-to-a-pool-registration-accepted-5-november-2026)
and [current credential selection](0039-explicit-configuration-resolution.md#current-oauth-credentials-on-a-pool-registration-accepted-5-november-2026)
under [#967](https://github.com/bbottema/simple-java-mail/issues/967) replace copied pool OAuth aliases with an explicit supplier or
ordinary Session authentication on the selected registration. Existing application APIs and legacy direct-pool entry points retain their contracts.

The 5 November [daemon path clarification](0019-local-cli-daemon.md#consistent-state-and-socket-paths-accepted-5-november-2026)
under [#488](https://github.com/bbottema/simple-java-mail/issues/488) keeps relative state roots supported while deriving client and child
runtime paths from the same normalized inputs. Endpoint and private-state validation retain their existing authority.

The 5 November [independent-attachment clarification](0008-minimal-mime-structures-and-protection-order.md#independent-attachments-after-detached-signature-unwrapping-accepted-5-november-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704) keeps supported child processing available after a detached S/MIME signature is opened.
Original resources, parent signature facts and source evidence retain their owners; ADRs 0035 and 0040 keep attachment interpretation separate from content promotion.

The 5 November [explicit forward-removal clarification](0002-email-defaults-and-overrides.md#explicitly-clearing-a-forwarded-message-accepted-5-november-2026)
under [#968](https://github.com/bbottema/simple-java-mail/issues/968) keeps copied forwards intact by default and adds a local clear operation.
Borrowed content, other message choices and ordinary template fallback retain their existing ownership.

The 5 November [protocol-owned OAuth username clarification](0038-connection-configuration-conflicts.md#protocol-owned-oauth-usernames-accepted-5-november-2026)
under [#966](https://github.com/bbottema/simple-java-mail/issues/966) preserves the selected provider's normal username resolution for pooled
connections. Inactive protocol settings remain intact, and the compatible correction belongs to SMTP Connection Pool #38.

An accepted decision is not a claim that its implementation is complete. Each record distinguishes the chosen design from existing behavior and follow-up work. If the project changes direction, add a superseding decision and link the records rather than rewriting the original rationale.

The 2 November review accepts safe binary encoding before S/MIME signing and empty OpenPGP content headers under #704, representation-preserving reply snapshots under #950, optional disposition/name recovery under #953, effective single-part root bodies under #954, managed anonymous IPv6 under #726, resolved proxy port bounds and partial setup cleanup under #955, standalone scheduling-Error retirement under #956, entry timing across handler factories under #800, and facts-only single-part Outlook decryption inspection under #704. See ADRs [0007](0007-provider-neutral-mime-boundary.md), [0008](0008-minimal-mime-structures-and-protection-order.md), [0010](0010-authenticated-socks-bridge.md), [0016](0016-bounded-async-admission-and-shutdown.md), [0026](0026-actual-send-diagnostics.md), [0034](0034-optional-opentelemetry-integration.md), [0035](0035-tolerant-reading-and-strict-production.md), [0036](0036-structural-message-snapshots-and-borrowed-content.md), [0038](0038-connection-configuration-conflicts.md) and [0039](0039-explicit-configuration-resolution.md). The issues distinguish accepted decisions from implementation and delivery.

The 2 November rehearsal follow-up under #709 keeps validation and previews available after sending closes, using independent receiver-owned MIME settings. [ADR 0014](0014-send-time-rehearsal.md#preparation-outlives-sending-resources-accepted-2-november-2026) owns preparation policy and [ADR 0016](0016-bounded-async-admission-and-shutdown.md#independent-offline-preparation-accepted-2-november-2026) preserves its separation from send draining. The issue tracks delivery for unreleased 10.0.0.

The selected 2 November follow-ups preserve startup-log targets before refusing unsafe daemon paths under [#488](https://github.com/bbottema/simple-java-mail/issues/488), clarify returned-message ownership and eager signing for the manual DKIM helper under [#855](https://github.com/bbottema/simple-java-mail/issues/855), and validate supplied-Session OAuth2 credentials from effective authentication settings rather than an old strategy marker under [#958](https://github.com/bbottema/simple-java-mail/issues/958). ADRs [0019](0019-local-cli-daemon.md), [0008](0008-minimal-mime-structures-and-protection-order.md) and [0039](0039-explicit-configuration-resolution.md) own these decisions; the issues track implementation and delivery.

The 2 November text-body follow-up under [#959](https://github.com/bbottema/simple-java-mail/issues/959) reads provider-returned plain-text and HTML streams with the ordinary handler's MIME charset aliases and default, while retaining acquired-stream cleanup and conversion causes. ADRs [0035](0035-tolerant-reading-and-strict-production.md) and [0036](0036-structural-message-snapshots-and-borrowed-content.md) own interpretation and resource lifetime; the issue tracks delivery.

The 3 November clarification in [ADR 0008](0008-minimal-mime-structures-and-protection-order.md#message-id-selection-for-existing-mime-protection-clarified-3-november-2026) makes the existing S/MIME helper Message-ID rule explicit: active protection follows the Email argument's configured ID or generates a new one, while a no-op retains the original message. Copy/import defaults and runtime behavior remain unchanged.

The 3 November [ADR 0040](0040-retained-protected-content-merging.md) consolidates the bounded legacy retained-content merge, its historical fixes and field ownership. Its [10 November amendment](0040-retained-protected-content-merging.md#one-logical-readable-email-accepted-10-november-2026) supersedes that heuristic/control API with one logical readable Email, per-value source/protection, passive child access and explicit interpreted/original forwarding. The related amendments in ADRs 0006/0008/0013/0031/0035/0036/0037/0041 preserve module, output, copy and original-retention ownership. [#961](https://github.com/bbottema/simple-java-mail/issues/961) tracks the approved unreleased continuation's implementation and delivery.

The 3 November [inspection cross-reference](0035-tolerant-reading-and-strict-production.md#email-as-an-inspection-model) in ADR 0035 restates existing decisions in ADRs 0013/0008 and the original tolerant-reading record, including #609/#614's Outlook metadata. [ADR 0041](0041-email-source-inspection-and-problems.md), clarified on 4 November, records the source-content, root Problem and non-Email artifact-result contracts under [#961](https://github.com/bbottema/simple-java-mail/issues/961). Retained originals do not require a Problem; whole-Email optional-module restoration remains separate under #965.

The 5 November review accepts preserving import failures in combined static MSG artifact conversion and readable neighbors around malformed
independent signed attachments under [#961](https://github.com/bbottema/simple-java-mail/issues/961), application passphrase-provider exceptions
under [#704](https://github.com/bbottema/simple-java-mail/issues/704), and regular-file checks before daemon state-file permission changes under
[#488](https://github.com/bbottema/simple-java-mail/issues/488). ADRs [0041](0041-email-source-inspection-and-problems.md),
[0008](0008-minimal-mime-structures-and-protection-order.md) and [0019](0019-local-cli-daemon.md) own the decisions; the existing feature issues
track implementation and delivery for unreleased 10.0.0.

| Record | Decision | Status | Implementation |
| --- | --- | --- | --- |
| [0001](0001-email-configuration-scopes-and-inheritance.md) | Put S/MIME, DKIM, and DSN settings at the message, transaction, or recipient scope where they make sense. | Accepted, 2026-09-16; unified lenient mailbox interpretation clarification accepted 2026-10-21 | Recipient-level DSN and automatic ORCPT accepted for unreleased 10.0.0. Address-list parsing consistency implemented under [#824](https://github.com/bbottema/simple-java-mail/issues/824) for unreleased 10.0.0. |
| [0002](0002-email-defaults-and-overrides.md) | Reuse Email as the defaults/overrides template and resolve that policy through the selected Mailer's governance. | Accepted, 2026-09-16; calendar value clarification accepted 2026-10-22 | DKIM consolidation implemented for unreleased 10.0.0; clustered selected-Mailer correction implemented and accepted under #757 for unreleased 10.0.0. Calendar whole-value resolution is tracked under #852. |
| [0003](0003-immutable-configuration-snapshots.md) | Resolve ordered sources once into an immutable factory-owned configuration. | Accepted, retrospective; named-failover extension accepted, 2026-10-07 | Original decision implemented for unreleased 10.0.0; named-failover extension implemented and accepted under #755 for unreleased 10.0.0. |
| [0004](0004-configuration-provenance-diagnostics.md) | Capture redacted value provenance while resolving configuration. | Accepted, retrospective | Implemented for unreleased 10.0.0; not live Mailer diagnostics. |
| [0005](0005-spring-integration-and-boot-compatibility.md) | Share manual/Boot construction and support Boot generations through one integration. | Accepted, retrospective | Implemented for unreleased 10.0.0. |
| [0006](0006-optional-modules.md) | Isolate optional features behind core contracts; permit typed adaptation of existing foreign instances without moving configuration into modules. | Accepted, retrospective; input-boundary clarification, 2026-10-16 | Longstanding loading design; typed OpenTelemetry adaptation implemented and reviewed under #762 for unreleased 10.0.0. |
| [0007](0007-provider-neutral-mime-boundary.md) | Separate finalized MIME content from provider-specific submission. | Accepted, retrospective | Implemented for unreleased 10.0.0. |
| [0008](0008-minimal-mime-structures-and-protection-order.md) | Select minimal MIME structures, protect content deliberately, and expose interpreted source facts through Email. | Accepted, retrospective; source-facts addendum accepted 2026-10-16; unavailable S/MIME inspection and recipient-triggered protection conflict clarifications accepted 2026-10-21 | Longstanding MIME/protection design; delivery-report interpretation implemented, verified and accepted under #763 for unreleased 10.0.0. Unavailable inspection under [#822](https://github.com/bbottema/simple-java-mail/issues/822) and build-time protection validation under [#704](https://github.com/bbottema/simple-java-mail/issues/704) are implemented for unreleased 10.0.0. |
| [0009](0009-nullability-and-cli-optionality.md) | Separate Java nullability, build instrumentation and CLI argument optionality. | Accepted, retrospective | Instrumenter retained but disabled by default; CLI optionality is explicit. |
| [0010](0010-authenticated-socks-bridge.md) | Historical local SOCKS bridge and its listener/setup/forwarding lifetimes. | Superseded by ADR 0043, 2026-11-06 | Historical rationale and protocol corrections; the bridge and its settings are retired under #922. |
| [0011](0011-transport-neutral-submission-outcomes.md) | Preserve provider-neutral submission facts and uncertain final acceptance; choose exception contracts by operation/resource ownership. | Accepted, retrospective; attachment I/O idiom accepted 2026-10-21 | Implemented for unreleased 10.0.0, including the reviewed attachment I/O revision under [#821](https://github.com/bbottema/simple-java-mail/issues/821). Richer tracking remains distinct from delivery. |
| [0012](0012-terminal-send-observation.md) | Observe one whole-attempt terminal outcome through the Mailer. | Accepted, retrospective | Implemented for unreleased 10.0.0. |
| [0013](0013-exact-eml-submission.md) | Treat finalized EML bytes as authoritative while retaining normal send infrastructure. | Accepted, retrospective | Implemented for unreleased 10.0.0. |
| [0014](0014-send-time-rehearsal.md) | Rehearse a message locally or inspect its delivery envelope before rendering content. | Envelope preview accepted 2026-12-27. Further amendments accepted 2026-12-29. | Rehearsal implemented. [Envelope previews](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content) implemented for 10.0.0 under [#1001](https://github.com/bbottema/simple-java-mail/issues/1001). [Shutdown snapshots](0014-send-time-rehearsal.md#session-settings-during-shutdown) and [group resolution](0014-send-time-rehearsal.md#resolving-a-group-for-delivery) implemented. |
| [0015](0015-execution-views-and-transport-pooling.md) | Choose execution mode explicitly while keeping transport pooling independent. | Accepted, retrospective | Longstanding pooling. The 10.0.0 execution views supersede earlier entry points. [Pool time across rate waits](0015-execution-views-and-transport-pooling.md#how-pool-time-counts) accepted 2026-12-23 and implemented under #989. |
| [0016](0016-bounded-async-admission-and-shutdown.md) | Bound owned async admission, drain accepted work and separate cleanup from caller completion views. | Accepted retrospectively. Standalone clarification accepted 2026-10-22. Amendments accepted 2026-12-29. | Implemented for unreleased 10.0.0, including standalone shutdown isolation and self-wait protection under [#826](https://github.com/bbottema/simple-java-mail/issues/826) and [#827](https://github.com/bbottema/simple-java-mail/issues/827). [Mailer shutdown ownership](0016-bounded-async-admission-and-shutdown.md#one-owner-for-mailer-shutdown) and [check pickup](0016-bounded-async-admission-and-shutdown.md#who-may-start-a-connection-check) refinements implemented. [Starting the cancellation reporter](0016-bounded-async-admission-and-shutdown.md#starting-the-completion-worker-after-cancellation) accepted 2026-12-31. |
| [0017](0017-deadlines-and-physical-cancellation.md) | Give deadlines and cancellation resource-aware, protocol-aware meaning. | Accepted, retrospective; established SOCKS disposal extension accepted 2026-10-29 | Implemented for supported 10.0.0 integrations. ADR 0043 owns physical disposal of established authenticated SOCKS connections under #922. |
| [0018](0018-cli-from-builder-contracts.md) | Generate CLI options and startup metadata from builder contracts and Javadocs. | Accepted, retrospective | Longstanding generation with compatibility and cache refinements. |
| [0019](0019-local-cli-daemon.md) | Reuse CLI/Mailer state through an opt-in authenticated local daemon. | Accepted, retrospective. [Daemon coordination](0019-local-cli-daemon.md#verify-daemon-coordination-separately-from-mail-execution) accepted 2026-12-29. | Daemon and [coordination checks](../concurrency/16-cli-daemon.md) implemented for 10.0.0. |
| [0020](0020-dedicated-smtp-connection-diagnostics.md) | Inspect SMTP connections and recipient replies through dedicated diagnostics. | Amendment accepted 2026-12-27. [Inspection completion](0020-dedicated-smtp-connection-diagnostics.md#one-diagnostic-connection-per-inspected-route) clarified 2026-12-29. | Connection probes implemented. [Fluent probes and recipient checks](0020-dedicated-smtp-connection-diagnostics.md#checking-recipients-before-upload) implemented for 10.0.0 under [#1002](https://github.com/bbottema/simple-java-mail/issues/1002). [Preserving interruption across cleanup](0020-dedicated-smtp-connection-diagnostics.md#remembering-an-interruption-across-routes) accepted 2026-12-29 and implemented. [Individual interruption flags](0020-dedicated-smtp-connection-diagnostics.md#which-check-was-interrupted) accepted 2026-12-31. |
| [0021](0021-mandatory-starttls-configuration-consistency.md) | Reject extra properties that contradict a mandatory STARTTLS strategy. | Accepted, retrospective | Implemented for unreleased 10.0.0. |
| [0022](0022-dsn-identifiers-belong-to-send-attempts.md) | Generate ENVID per send attempt and report it outside MIME content. | Accepted, 2026-09-17 | Accepted for unreleased 10.0.0. |
| [0023](0023-per-message-requiretls.md) | Keep onward REQUIRETLS on Email, separate from connection TLS, and reject sends that cannot honor it. | Accepted, 2026-09-17 | Implemented and accepted for unreleased 10.0.0 under #741. |
| [0024](0024-builder-interfaces-are-not-extension-spis.md) | Treat all builder interfaces as library-owned API contracts, not extension SPIs. | Accepted, 2026-09-18 | Existing architectural intent recorded as project policy. |
| [0025](0025-factory-scoped-locked-configuration.md) | Keep opt-in locked configuration on the factory snapshot and reject conflicting customization. | Accepted, 2026-09-29; delegated-send addendum accepted, 2026-10-07 | Original decision implemented for unreleased 10.0.0 under #740; failover addendum implemented and accepted under #755 for unreleased 10.0.0. |
| [0026](0026-actual-send-diagnostics.md) | Explain actual sends through explicit terminal measurements without exposing transport lifecycle. | Accepted, 2026-09-29 | Implemented and accepted for unreleased 10.0.0 under #750. |
| [0027](0027-factory-scoped-sending-limits.md) | Configure message and recipient sending limits with optional factory-scoped allowance sharing. | Accepted, 2026-09-30 | Implemented under #751 for 10.0.0. [Rate order after a missed claim](0027-factory-scoped-sending-limits.md#when-the-selected-pool-fills-up) accepted 2026-12-23. The limiter checks eligibility at grant time under #989. |
| [0028](0028-per-email-recipient-rejection-handling.md) | Choose per email whether to continue submission after a recipient rejection, preserving partial-failure results. | Accepted, 2026-10-05 | Implemented and accepted for unreleased 10.0.0 under #754. |
| [0029](0029-smtp-submission-failover.md) | Pair a primary's failover/policy, honor nested cross-factory failover Mailers, independent templates and scoped locks, and support named definitions with supplied/private ownership inside one logical send. | Accepted 2026-10-07. SMTP/SOCKS clarification 2026-11-02. [Failure evidence and retained ownership](0029-smtp-submission-failover.md#failure-evidence-and-retained-ownership) accepted 2026-12-21. | Implemented under #755 and #922 for unreleased 10.0.0. Supporting pool integrations are published. The 21 December amendment is implemented under #989. [Batch recovery on contention](0029-smtp-submission-failover.md#recovery-between-batch-emails) was accepted 2026-12-23 and implemented under #989. [Concurrent evidence during initial routing](0029-smtp-submission-failover.md#when-another-send-learns-something-new) accepted 2026-12-31. |
| [0030](0030-safe-bounded-mail-send-retries.md) | Retry only safely replayable temporary full-envelope refusals on the same selected Mailer, with stable content, bounded waiting and one final outcome. | Accepted, 2026-10-12 | Implemented for 10.0.0 under #756. |
| [0031](0031-public-api-and-internal-construction.md) | Separate core API from implementation, keep result construction internal, distinguish typed foreign-instance adaptation, and separate passive inspection from value validation. | Accepted, 2026-10-13; adapter clarification, 2026-10-16; validation-boundary clarification, 2026-10-21; required-choice clarification, 2026-10-22 | Grouped DSN construction/inspection correction implemented under [#783](https://github.com/bbottema/simple-java-mail/issues/783); required S/MIME input alignment under [#833](https://github.com/bbottema/simple-java-mail/issues/833), both for unreleased 10.0.0. Other implementation status remains topic-specific. |
| [0032](0032-live-mail-send-progress.md) | Observe bounded live progress separately from authoritative terminal results. | Accepted, 2026-10-14 | Implemented and accepted for unreleased 10.0.0 under #760. |
| [0033](0033-detailed-mail-send-progress.md) | Attribute supported setup and SMTP stages to their live email observation, with coarse provider fallback. | Accepted, 2026-10-14 | Implemented and accepted for unreleased 10.0.0 under #761. |
| [0034](0034-optional-opentelemetry-integration.md) | Use typed adaptation for supplied OpenTelemetry instances, core/main configuration and authoritative send telemetry with locked privacy settings. | Accepted, 2026-10-15; adapter revision, 2026-10-16 | Implemented, verified locally and reviewed for unreleased 10.0.0; #762. |
| [0035](0035-tolerant-reading-and-strict-production.md) | Preserve available source information and offer truthful interpreted facts through Email; keep outgoing production and exact/protected boundaries distinct. | Accepted, 2026-10-17 | Established import philosophy; verify recovery and existing source-metadata access before extending the API. |
| [0036](0036-structural-message-snapshots-and-borrowed-content.md) | Own message metadata while borrowing external content; distinguish managed reads from caller-owned streams and keep stronger exact/retry byte boundaries separate. | Accepted, 2026-10-18; attachment access revision accepted 2026-10-21 | Attachment access revision implemented and reviewed for unreleased 10.0.0 under [#821](https://github.com/bbottema/simple-java-mail/issues/821). |
| [0037](0037-repeatable-email-completion.md) | Further complete composed Email on every pass, adding only missing template values while retaining supplied duplicates, conservative resource identity and mandatory locks. | Accepted, 2026-10-21 | Implemented and reviewed locally for unreleased 10.0.0; [#768](https://github.com/bbottema/simple-java-mail/issues/768) tracks delivery. |
| [0038](0038-connection-configuration-conflicts.md) | Compare explicit connection declarations at construction, with strict defaults and an advanced deliberate-override policy. | Accepted, 2026-10-24 | Implemented for unreleased 10.0.0 under [#867](https://github.com/bbottema/simple-java-mail/issues/867). |
| [0039](0039-explicit-configuration-resolution.md) | Share typed logical setting identities and retained declarations, with feature-owned rules and a whole-Mailer validated construction boundary. | Accepted, 2026-10-25 | Complete layered adoption and logical-identity/whole-Mailer preparation accepted 2026-10-26 and implemented under [#867](https://github.com/bbottema/simple-java-mail/issues/867). |
| [0040](0040-retained-protected-content-merging.md) | Preserve legacy decision history; select one logical readable message and deliberate interpreted/original reuse under its dated amendment. | Accepted, 2026-11-03; amended 2026-11-10 | Calendar projection under #960 is delivered; the approved #961 continuation replaces the legacy merge. The owning issue tracks implementation and delivery. |
| [0041](0041-email-source-inspection-and-problems.md) | Inspect normal content, actual processing Problems and captured history; retain complete acquired original input under its dated amendment. | Accepted, 2026-11-03; amended 2026-11-10 | Source/content/result foundation implemented for unreleased 10.0.0; [#961](https://github.com/bbottema/simple-java-mail/issues/961) owns its approved selected-value/original-retention continuation. Whole-Email portability remains deferred to #965. |
| [0042](0042-optional-import-limits.md) | Bound received-mail import with one reusable optional configuration group and an allowance owned by each import. | Accepted, 2026-11-09 | Implemented for unreleased 10.0.0 under [#978](https://github.com/bbottema/simple-java-mail/issues/978). |
| [0043](0043-direct-authenticated-socks-sockets.md) | Connect directly to authenticated SOCKS proxies using the Angus transport hook and retire the local bridge and its configuration. | Accepted, 2026-10-30. Bridge removal accepted, 2026-11-06. | Integrated for unreleased 10.0.0 under [#922](https://github.com/bbottema/simple-java-mail/issues/922). Adoption of a compatible final Angus dependency is pending. |
| [0044](0044-durable-mail-queue-handoff.md) | Share a plain Java mail worker with Spring while the application owns its queue, acknowledgements and recovery. | Accepted, decisions agreed 2026-12-09. | Implemented for 10.0.0 under [#988](https://github.com/bbottema/simple-java-mail/issues/988). |
| [0045](0045-capacity-signals-for-pull-based-dispatch.md) | Check for room through `mailer.capacity()`. Register one signal or grant callback per listener, or reserve directly through `mailer.async()`. | Accepted 2026-12-12. Capacity view agreed 2026-12-13. Pool condition on grants agreed 2026-12-14. Amended by [0047](0047-predictable-mail-execution.md). | Implemented for 10.0.0 under [#989](https://github.com/bbottema/simple-java-mail/issues/989), including the amendment. |
| [0046](0046-finalizing-mail-for-queued-submission.md) | Pair a full rehearsal’s finished content with its SMTP envelope as an exact Email. Preserve the same delivery requirements when storing the two parts separately. | Accepted 2026-12-13. | Implemented for 10.0.0 under [#989](https://github.com/bbottema/simple-java-mail/issues/989). [Restoring grouped delivery addresses](0046-finalizing-mail-for-queued-submission.md#persisting-the-envelope-independently-of-the-content) clarified 2026-12-29 and implemented. |
| [0047](0047-predictable-mail-execution.md) | Each operation coordinates its execution, shares admission and delegates routing. Check handoffs with TLA+, TLC and Java conformance tests. | Accepted 2026-12-16. [Ownership rationale](0047-predictable-mail-execution.md#why-these-boundaries) accepted 2026-12-20. [Worker startup across sends and retries](0047-predictable-mail-execution.md#check-worker-startup-together-with-sends-and-retries) accepted 2026-12-29. | Implemented for 10.0.0 under [#989](https://github.com/bbottema/simple-java-mail/issues/989). The [reference harness](../../tools/mail-execution/README.md#reference-coverage) checks [shared decisions](../../tools/mail-execution/README.md#when-owners-share-a-decision), [pool progress](0047-predictable-mail-execution.md#progress-when-borrowing-a-connection) and [listener turns](0047-predictable-mail-execution.md#published-room-on-a-listeners-turn). The [startup checks](../../tools/mail-execution/README.md#who-owns-a-turn-before-submission) include retries. [Reusable Java contracts](0047-predictable-mail-execution.md#exercise-the-same-promise-through-different-java-operations) accepted 2026-12-29 and implemented. [Independent promise checks](0047-predictable-mail-execution.md#check-promises-independently) accepted 2026-12-30. |
| [0048](0048-tls-public-key-pinning.md) | Pin the SMTP relay's public key, inspect the result through a probe and rotate keys by replacing the Mailer. | Accepted 2027-01-01. | Implemented for 10.0.0 under [#1006](https://github.com/bbottema/simple-java-mail/issues/1006). |

The 22 October API review clarifies [role-less visible recipients](0001-email-configuration-scopes-and-inheritance.md#role-less-visible-recipients-accepted-22-october-2026) under #829, [unique pool aliases](0003-immutable-configuration-snapshots.md#unique-pool-cluster-aliases-accepted-22-october-2026) under #830, [provider failure facts](0011-transport-neutral-submission-outcomes.md#provider-failure-facts-accepted-22-october-2026) under #710/#832, [managed key-material reads](0011-transport-neutral-submission-outcomes.md#managed-key-material-reads-accepted-22-october-2026) under #834, and [parser-opened streams](0036-structural-message-snapshots-and-borrowed-content.md#parser-opened-content-streams-accepted-22-october-2026) under #828. These decisions target unreleased 10.0.0; their issues track delivery.

The 1 November [Maven-managed CLI metadata decision](0018-cli-from-builder-contracts.md#maven-managed-metadata-accepted-1-november-2026) separates persistent local build reuse, fresh release generation and read-only end-user loading.

The 1 November [shared HTML attribute interpretation](0036-structural-message-snapshots-and-borrowed-content.md#shared-html-attribute-interpretation-accepted-1-november-2026)
under [#952](https://github.com/bbottema/simple-java-mail/issues/952) decodes image-source attributes once while preserving literal filenames and
[complete CID identities](0035-tolerant-reading-and-strict-production.md#representation-specific-resource-identities-accepted-1-november-2026).
[ADR 0006](0006-optional-modules.md#shared-cid-interpretation-during-outlook-conversion-accepted-1-november-2026) retains the optional Outlook module's
construction responsibility through the existing internal conversion bridge. The correction targets unreleased 10.0.0.

The [imported custom-header order clarification](0035-tolerant-reading-and-strict-production.md#imported-custom-header-order-accepted-31-october-2026)
under [#934](https://github.com/bbottema/simple-java-mail/issues/934) keeps differently capitalized occurrences in one logical header with their
distinct values in source order. It targets unreleased 10.0.0 and leaves exact/protected source bytes under their existing contracts.

The 31 October follow-up preserves [explicitly empty imported bodies](0035-tolerant-reading-and-strict-production.md#explicitly-empty-imported-bodies-accepted-31-october-2026)
under [#935](https://github.com/bbottema/simple-java-mail/issues/935), keeps signature inspection unknown for [unopened nested S/MIME ciphertext](0008-minimal-mime-structures-and-protection-order.md#nested-encrypted-content-accepted-31-october-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704), and limits named CLI security-file reads to the [selected failover route](0019-local-cli-daemon.md#selected-named-mailer-profiles-accepted-31-october-2026)
under [#488](https://github.com/bbottema/simple-java-mail/issues/488). These corrections target unreleased 10.0.0; their issues track delivery.

The [inherited fixed OAuth2 token clarification](0039-explicit-configuration-resolution.md#inherited-fixed-oauth2-token-activation-accepted-1-november-2026)
accepted on 1 November under [#938](https://github.com/bbottema/simple-java-mail/issues/938) carries provider-visible String lookup through
connection activation while preserving the direct `simplejavamail.oauth2.token` entry and caller defaults. Token-provider objects retain
their direct, lazy lookup. It targets unreleased 10.0.0.

The 1 November review clarifies reliable AUTH-stage outage classification under [#755](https://github.com/bbottema/simple-java-mail/issues/755)
in [ADR 0029](0029-smtp-submission-failover.md), first-header-boundary recognition for OpenPGP input under
[#704](https://github.com/bbottema/simple-java-mail/issues/704) in [ADR 0035](0035-tolerant-reading-and-strict-production.md),
immutable restoration of legacy DKIM exclusions under [#941](https://github.com/bbottema/simple-java-mail/issues/941)
in [ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md), and provider-consistent probe ports under
[#733](https://github.com/bbottema/simple-java-mail/issues/733) in [ADR 0020](0020-dedicated-smtp-connection-diagnostics.md).
These corrections target unreleased 10.0.0; their issues track delivery.

The 1 November [batch-source cancellation clarification](0017-deadlines-and-physical-cancellation.md) under
[#726](https://github.com/bbottema/simple-java-mail/issues/726) observes a known stop before another lazy iterator callback.
Completed email outcomes remain intact, while cancellation from the final observer cancels the batch without an exhaustion probe.
It targets unreleased 10.0.0 and retains cooperative limits for callbacks already running.

The 1 November [exact EML inspection clarification](0013-exact-eml-submission.md) under
[#713](https://github.com/bbottema/simple-java-mail/issues/713) automatically populates existing protection getters with established facts
or UNKNOWN under [ADR 0008](0008-minimal-mime-structures-and-protection-order.md). Read-only incoming inspection leaves the original parsed
view and authoritative bytes unchanged; outgoing transformations remain bypassed. It targets unreleased 10.0.0.

The 31 October follow-up extends [managed key-material reads](0011-transport-neutral-submission-outcomes.md#managed-key-material-reads-accepted-22-october-2026)
with atomic file replacement under #926: a failed read, preparation or close keeps the builder's earlier configuration.

The [captured TLS identity setting](0015-execution-views-and-transport-pooling.md#captured-tls-identity-setting-accepted-30-october-2026)
clarification under [#925](https://github.com/bbottema/simple-java-mail/issues/925) replaces primitive inspection with nullable construction data.
Unspecified settings retain caller-Session authority without guessing provider policy. This targets unreleased 10.0.0.

ADR 0001 determines **where a setting belongs**; ADR 0002 determines **how reusable Email policy is represented and applied**. Their existing follow-up work remains explicit. The retrospective records explain established choices without approving unrelated behavior changes.

Further accepted 22 October corrections apply required certificate arguments under [ADR 0031](0031-public-api-and-internal-construction.md#required-choices-and-explicit-removal-accepted-22-october-2026)
to recipient/group setters (#835), preserve each repeated CLI builder call under [ADR 0018](0018-cli-from-builder-contracts.md#preserve-each-supplied-builder-call-accepted-22-october-2026)
(#836), and retain unnamed attachments with absent Content-Type under [ADR 0035](0035-tolerant-reading-and-strict-production.md) (#837).
These repairs are implemented for unreleased 10.0.0; their issues record development-branch delivery.

The subsequent [Return-Path clarification](0035-tolerant-reading-and-strict-production.md#uninterpretable-imported-return-path-accepted-22-october-2026)
under #838 preserves unusable imported source headers while leaving an unestablished bounce recipient absent. It is accepted for implementation
across MIME/EML and Outlook and implemented/reviewed locally for unreleased 10.0.0; caller-built recipients retain their separate lenient contract.

The [OpenPGP unavailable-inspection decision](0008-minimal-mime-structures-and-protection-order.md#unavailable-openpgp-inspection-accepted-22-october-2026)
under #704 uses UNKNOWN for facts that could not be inspected, retaining missing-key and genuine
cryptographic-failure results. It is implemented for unreleased 10.0.0, separately from the completed S/MIME correction under #822.

The [OpenPGP recipient-key replacement clarification](0031-public-api-and-internal-construction.md#openpgp-recipient-key-replacement-accepted-22-october-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704) applies required-input preservation and passive inspection
consistently to additive and replacement setters, while retaining detached snapshots and complete-value validation. It is
implemented for unreleased 10.0.0; the issue tracks review and delivery.

The [independent socket-timeout decision](0003-immutable-configuration-snapshots.md#independent-socket-timeout-choices-accepted-22-october-2026)
accepted on 22 October 2026 under [#845](https://github.com/bbottema/simple-java-mail/issues/845) retains the common convenience setter,
adds per-operation choices and corrects raw-property precedence. [ADR 0015](0015-execution-views-and-transport-pooling.md#independent-socket-timeout-resolution-accepted-22-october-2026)
owns supplied-Session inspection and resource boundaries; [ADR 0025](0025-factory-scoped-locked-configuration.md#socket-timeout-lock-scope-accepted-22-october-2026)
defines individual versus shared lock scope. These decisions target unreleased 10.0.0; the issue tracks implementation and delivery.

The [required S/MIME builder-material clarification](0031-public-api-and-internal-construction.md#required-material-inside-smime-configuration-builders-accepted-22-october-2026)
accepted on 22 October 2026 under [#853](https://github.com/bbottema/simple-java-mail/issues/853) extends rejection before mutation
to nested key-store and certificate setters. It preserves algorithm preferences, completed-value construction and optional-module ownership.
This correction targets unreleased 10.0.0; the issue tracks delivery.

The [unopened S/MIME ciphertext clarification](0008-minimal-mime-structures-and-protection-order.md#unopened-smime-ciphertext-accepted-23-october-2026),
accepted on 23 October 2026 under [#704](https://github.com/bbottema/simple-java-mail/issues/704), retains missing-key and decryption-failure
results while leaving an uninspected inner signature unknown. Successful decryption retains its established fact through later verification
errors. Implemented under #704 for unreleased 10.0.0.

The [MIME transfer-encoding comment clarification](0035-tolerant-reading-and-strict-production.md#mime-transfer-encoding-comments-accepted-23-october-2026),
accepted on 23 October 2026 under [#856](https://github.com/bbottema/simple-java-mail/issues/856), delegates valid comments to Jakarta Mail
before typed encoding interpretation while retaining existing failure and authoritative-byte boundaries. It targets unreleased 10.0.0;
the issue records delivery of the implementation.

The [referenced inline-resource metadata clarification](0036-structural-message-snapshots-and-borrowed-content.md#referenced-inline-resource-metadata-accepted-23-october-2026),
accepted on 23 October 2026 under [#857](https://github.com/bbottema/simple-java-mail/issues/857), retains description and ordinary encoding
metadata through import and reuse without changing decoded bytes, identity or resource ownership. The correction is implemented for
unreleased 10.0.0.

The [failed automatic-image resolution clarification](0036-structural-message-snapshots-and-borrowed-content.md#failed-automatic-image-resolution-accepted-23-october-2026),
accepted on 23 October 2026 under [#858](https://github.com/bbottema/simple-java-mail/issues/858), applies generated images and rewritten HTML
together after a successful resolution pass, retaining the prior builder state when required resolution fails. The correction is implemented
for unreleased 10.0.0; the issue tracks delivery.

The [quoted automatic-image source clarification](0036-structural-message-snapshots-and-borrowed-content.md#quoted-automatic-image-sources-accepted-27-october-2026),
accepted on 27 October 2026 under [#871](https://github.com/bbottema/simple-java-mail/issues/871), requires matching attribute delimiters
without truncating opposite quotes from source locations. Resolver settings, containment and failed-pass behavior retain their existing roles.
It targets unreleased 10.0.0; the issue tracks implementation and delivery.

The 28 October follow-up accepts [S/MIME media-type capitalization](0008-minimal-mime-structures-and-protection-order.md#smime-media-type-capitalization-accepted-28-october-2026)
under #884, [HTML character references in CID attributes](0035-tolerant-reading-and-strict-production.md#html-character-references-in-cid-attributes-accepted-28-october-2026)
under #885 (including separate `srcset` URL candidates under #893), [delivery-report date comments](0035-tolerant-reading-and-strict-production.md#trailing-comments-in-delivery-report-dates-accepted-28-october-2026)
under #763, [existing CID schemes during automatic resolution](0036-structural-message-snapshots-and-borrowed-content.md#existing-cid-schemes-during-automatic-resolution-accepted-28-october-2026)
under #887, [inline argument-file comments](0019-local-cli-daemon.md#inline-argument-file-comments-accepted-28-october-2026) under #488,
and [daemon selector help ordering](0018-cli-from-builder-contracts.md#daemon-selectors-follow-help-ordering-accepted-28-october-2026) under #488.
These corrections are implemented for unreleased 10.0.0; their issues track development-branch delivery.

The subsequent 28 October review accepts [S/MIME parameter capitalization](0008-minimal-mime-structures-and-protection-order.md#smime-parameter-capitalization-accepted-28-october-2026)
under [#890](https://github.com/bbottema/simple-java-mail/issues/890) and
[unreferenced inline occurrences with repeated Content-IDs](0035-tolerant-reading-and-strict-production.md#unreferenced-inline-resources-with-repeated-content-ids-accepted-28-october-2026)
under [#891](https://github.com/bbottema/simple-java-mail/issues/891). The accepted boundaries preserve original protected bytes, eager/lazy
ownership, unknown S/MIME values and the existing selection for HTML-referenced duplicate IDs. Both corrections are implemented for unreleased
10.0.0; their issues track development-branch delivery.

The [missing reply-body alternative decision](0008-minimal-mime-structures-and-protection-order.md#missing-reply-body-alternatives-accepted-28-october-2026),
accepted under [#894](https://github.com/bbottema/simple-java-mail/issues/894), generates a missing quote once while priming a reply.
Existing body alternatives remain independent, and the conversion stays small and internal to reply composition using the existing HTML dependency.
The issue tracks implementation and delivery for unreleased 10.0.0.

The 28 October review applies [required Mailer input rejection](0031-public-api-and-internal-construction.md#required-mailer-inputs-accepted-28-october-2026)
under [#895](https://github.com/bbottema/simple-java-mail/issues/895) and [literal daemon selector values](0018-cli-from-builder-contracts.md#daemon-selector-spellings-inside-values-accepted-28-october-2026)
under [#488](https://github.com/bbottema/simple-java-mail/issues/488). Both corrections are implemented for unreleased 10.0.0; their issues record development-branch delivery.

The 29 October follow-up applies [required body-fragment rejection](0031-public-api-and-internal-construction.md#required-body-augmentation-fragments-accepted-29-october-2026)
under [#919](https://github.com/bbottema/simple-java-mail/issues/919). String append/prepend calls reject null before changing a draft, while empty
fragments and explicitly nullable body replacements retain their behavior. This separate validation correction targets unreleased 10.0.0.

The 28 October follow-up accepts [actual automatic-image source attributes](0036-structural-message-snapshots-and-borrowed-content.md#actual-automatic-image-source-attributes-accepted-28-october-2026)
under [#897](https://github.com/bbottema/simple-java-mail/issues/897), preserving quoted preceding attributes while selecting the real image source.
The [CLI value-spelling clarification](0018-cli-from-builder-contracts.md#cli-option-value-spelling-clarified-28-october-2026) under
[#726](https://github.com/bbottema/simple-java-mail/issues/726) keeps examples aligned with existing separate option/value tokens.
Both corrections are implemented for unreleased 10.0.0; their issues record development-branch delivery.

## Find documentation by topic

The 1 November [CLI default-file eligibility clarification](0039-explicit-configuration-resolution.md#cli-fingerprints-follow-default-selection-accepted-1-november-2026)
under [#488](https://github.com/bbottema/simple-java-mail/issues/488) aligns reuse-profile file reads with effective Email defaults and mandatory
requirements. The correction is implemented for unreleased 10.0.0; the issue tracks delivery.

The 1 November [readable composed-reply clarification](0008-minimal-mime-structures-and-protection-order.md#readable-composed-replies-accepted-1-november-2026)
under [#950](https://github.com/bbottema/simple-java-mail/issues/950) separates quoting readable content from applying outgoing protection.
Normal source/reply protection, governance and exact/received-source authority remain intact; the issue tracks unreleased 10.0.0 delivery.

The 1 November [independent-cleanup clarification](0011-transport-neutral-submission-outcomes.md#independent-cleanup-after-a-late-stop-accepted-1-november-2026)
under [#726](https://github.com/bbottema/simple-java-mail/issues/726) preserves independent close/release failures after a late stop together with
already captured acceptance facts. Expected physical-abort socket errors remain provider-owned; no API, receipt status or retry rule changes.

The 1 November review accepted [missing Outlook attachment-type recovery](0035-tolerant-reading-and-strict-production.md#missing-outlook-attachment-types-accepted-1-november-2026)
under [#946](https://github.com/bbottema/simple-java-mail/issues/946), [finalized S/MIME body encodings](0007-provider-neutral-mime-boundary.md#finalized-smime-body-encodings-accepted-1-november-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704), and [ordered Outlook receipt occurrences](0035-tolerant-reading-and-strict-production.md#ordered-outlook-receipt-occurrences-accepted-1-november-2026)
under [#812](https://github.com/bbottema/simple-java-mail/issues/812). These decisions target unreleased 10.0.0; their issues track delivery.

This index replaces the retired mechanisms catalog. Architectural choices and constraints live in the records; build procedures, implementation checklists, and detailed state transitions live in the guides linked from the [contributor and maintainer entry](../CONTRIBUTING.md). One mechanism can embody several decisions, so shared decisions are linked rather than duplicated.

| Topic | Architectural decisions and supporting documentation |
| --- | --- |
| Message reuse, metadata immutability and borrowed content | [0036](0036-structural-message-snapshots-and-borrowed-content.md): detached metadata, copied value arrays and serialization guarantees without eager content I/O. |
| Email and attachment equality | [0036](0036-structural-message-snapshots-and-borrowed-content.md#email-equality-idiom-clarified-28-october-2026): selective represented-value comparison with established normalization and metadata-only resource matching. Copying a field does not automatically put it in equality; template completion has separate identity rules under [0037](0037-repeatable-email-completion.md#match-complete-recipients-and-conservatively-identify-resources). |
| Imported related images and escaped Content-ID references | [0008](0008-minimal-mime-structures-and-protection-order.md#disposition-free-related-images-accepted-28-october-2026) avoids duplicate attachment registration for referenced, disposition-free related images under #881. [0035](0035-tolerant-reading-and-strict-production.md#escaped-content-id-references-accepted-28-october-2026) interprets escaped CID references under #882 without changing source HTML or content identities. Explicit attachment behavior remains intact. |
| Calendar content stream acquisition | [0036](0036-structural-message-snapshots-and-borrowed-content.md#parser-opened-content-streams-accepted-22-october-2026) owns acquired streams through failure; #883 resolves unsupported charsets before acquisition while retaining the conversion failure. |
| Attachment reads, raw streams and exception ownership | [0011](0011-transport-neutral-submission-outcomes.md#exception-idiom-for-owned-operations-and-raw-resources) defines the exception idiom; [0036](0036-structural-message-snapshots-and-borrowed-content.md#attachment-access-and-stream-ownership) applies it to `MailException` convenience reads and caller-owned `openStream()` I/O. Implemented and reviewed for unreleased 10.0.0 under #821. |
| Attachment Content-Type parameters and filenames | [0035](0035-tolerant-reading-and-strict-production.md#attachment-content-type-parameters-accepted-22-october-2026) preserves valid parameters with safe production and existing fallback; [0036](0036-structural-message-snapshots-and-borrowed-content.md#attachment-type-metadata-accepted-22-october-2026) keeps eager/lazy metadata equivalent without changing bytes or resource ownership. Accepted under #842 for unreleased 10.0.0. |
| Explicit child multipart attachments | [0008](0008-minimal-mime-structures-and-protection-order.md#explicit-child-multipart-attachments-accepted-22-october-2026) and [0035](0035-tolerant-reading-and-strict-production.md#explicit-multipart-attachment-boundaries-accepted-22-october-2026) preserve an explicitly attached child container as one resource while retaining effective-root and ordinary body traversal; [0036](0036-structural-message-snapshots-and-borrowed-content.md#multipart-attachment-content-ownership-accepted-22-october-2026) retains eager/lazy content ownership. Accepted under #849 for unreleased 10.0.0. |
| S/MIME protection of an existing MIME message | [0008](0008-minimal-mime-structures-and-protection-order.md#protecting-an-existing-mime-message-accepted-22-october-2026) keeps the supplied MIME input, independent signing/encryption, recipient certificate fallback and per-stage finalization; [0006](0006-optional-modules.md) requires the module only for an active request. Accepted under #850 for unreleased 10.0.0. |
| Repeated completion and template collection identity | [0037](0037-repeatable-email-completion.md): stable additive template merging, preserved caller occurrences, conservative attachment identity and unconditional applicable locks; extends [0002](0002-email-defaults-and-overrides.md). |
| Calendar template values and suppression | [0002](0002-email-defaults-and-overrides.md#calendar-method-and-text-form-one-value-accepted-22-october-2026) keeps a source's calendar method/text together; either selector excludes that whole template contribution while preserving the submitted calendar, exact stored exclusions and separate transfer encoding. Accepted under #852 for unreleased 10.0.0. |
| Tolerant MIME/EML/Outlook import and partial source facts | [0035](0035-tolerant-reading-and-strict-production.md): recover unambiguous information, explain incomplete interpretation and preserve outgoing/security boundaries; source-fact ownership follows [0008](0008-minimal-mime-structures-and-protection-order.md). |
| Optional Email import limits | [0042](0042-optional-import-limits.md): one reusable configuration group, captured factory defaults and locks, per-import input/part/depth allowance, best-effort observations and honest native/source boundaries. Implementation is tracked under [#978](https://github.com/bbottema/simple-java-mail/issues/978). |
| Imported sent dates | [0035](0035-tolerant-reading-and-strict-production.md#imported-sent-date-interpretation-accepted-27-october-2026) leaves impossible dates and unknown/missing timezones unavailable while retaining unambiguous legacy syntax and readable mail. [0013](0013-exact-eml-submission.md) preserves exact source bytes; ordinary composition retains generated-date fallback. Accepted under #870 for unreleased 10.0.0. |
| Imported calendar method recognition | [0035](0035-tolerant-reading-and-strict-production.md#calendar-method-interpretation-accepted-22-october-2026) applies case-insensitive MIME/body method recognition and genuine parameter identity while retaining header priority, existing recovery and original calendar text. Accepted under #851 for unreleased 10.0.0. |
| Imported receipt-header name recognition | [0035](0035-tolerant-reading-and-strict-production.md#receipt-header-name-recognition-accepted-22-october-2026) applies case-insensitive field identity to root receipt destinations while preserving value interpretation and original source boundaries; [0001](0001-email-configuration-scopes-and-inheritance.md) owns their plural notification scope. Accepted under #846 for unreleased 10.0.0. |
| Present empty custom headers and nullable metadata | [0035](0035-tolerant-reading-and-strict-production.md#present-empty-custom-headers-accepted-22-october-2026) interprets null as a present empty field at ordinary production boundaries; [0036](0036-structural-message-snapshots-and-borrowed-content.md#nullable-custom-header-metadata-accepted-22-october-2026) preserves actual null metadata during inspection, copying and serialization. Accepted under #848 for unreleased 10.0.0. |
| Root message headers and child MIME metadata | [0008](0008-minimal-mime-structures-and-protection-order.md#root-message-and-child-header-ownership-accepted-22-october-2026) and [0035](0035-tolerant-reading-and-strict-production.md#misplaced-child-headers-accepted-22-october-2026): only the effective root supplies Email headers, bounce and receipt destinations; misplaced child fields do not reject readable mail. Accepted under #840 for unreleased 10.0.0. |
| Optional OpenTelemetry traces and metrics | [0034](0034-optional-opentelemetry-integration.md) covers typed SDK adaptation, activation, completion and privacy. The [ownership guide](../concurrency/13-mail-send-telemetry.md) maps current behavior and regression coverage. |
| Live send progress and observation IDs | [0032](0032-live-mail-send-progress.md), detailed provider stages [0033](0033-detailed-mail-send-progress.md), terminal results [0012](0012-terminal-send-observation.md), measurements [0026](0026-actual-send-diagnostics.md), and [dispatcher and provider ownership](../concurrency/12-live-send-progress.md). |
| API expansion | [0001](0001-email-configuration-scopes-and-inheritance.md), [0002](0002-email-defaults-and-overrides.md), [0003](0003-immutable-configuration-snapshots.md), [0005](0005-spring-integration-and-boot-compatibility.md), [0018](0018-cli-from-builder-contracts.md), [0024](0024-builder-interfaces-are-not-extension-spis.md), [0025](0025-factory-scoped-locked-configuration.md), [0027](0027-factory-scoped-sending-limits.md), [0028](0028-per-email-recipient-rejection-handling.md); implementation coverage belongs to the [workflow](../API_EXPANSION_WORKFLOW.md). |
| Builder interface ownership | [0024](0024-builder-interfaces-are-not-extension-spis.md), with generated CLI consequences in [0018](0018-cli-from-builder-contracts.md). |
| Public API gap analysis and repair rounds | [Review workflow](../API_REVIEW_WORKFLOW.md): maintainer design and execution gates, ADR decisions, open issue tracking, delegated repairs, integrated review and synchronized documentation/migration guidance. |
| Rejected recipient identity replacements | [0031](0031-public-api-and-internal-construction.md#rejected-recipient-identity-replacements-accepted-27-october-2026) prepares a complete replacement before changing one operation's name/address choices; separate accepted setters retain their effects. Existing leniency and metadata remain under their feature owners. Accepted under #873 for unreleased 10.0.0. |
| Public API, module ownership, internal construction and builders | [0031](0031-public-api-and-internal-construction.md): core contracts versus main/optional implementations, read-only result APIs, internal assembly, supported provider SPIs and no telescoping constructors; apply the [API workflow](../API_EXPANSION_WORKFLOW.md#public-api-versus-internal-cross-module-types). |
| Completed PKCS12 configuration | [0031](0031-public-api-and-internal-construction.md#completed-pkcs12-choices-accepted-27-october-2026) requires all four choices at construction while retaining empty passwords and passive builder inspection. [0006](0006-optional-modules.md) keeps cryptographic validation with the S/MIME operation. Accepted under #872 for unreleased 10.0.0. |
| Optional-feature inputs and typed foreign-instance adapters | [0006](0006-optional-modules.md#choose-the-input-boundary-for-the-caller-accepted-2026-10-16): plain data, accepted foundational types and application-owned foreign instances; [0031](0031-public-api-and-internal-construction.md) defines ownership and [0034](0034-optional-opentelemetry-integration.md) applies the typed-adapter exception. |
| Immutable configuration snapshots | [0003](0003-immutable-configuration-snapshots.md), with factory-scoped locks in [0025](0025-factory-scoped-locked-configuration.md). Its named-failover extension preserves snapshot loading and resource-free factory ownership for [0029](0029-smtp-submission-failover.md); the #755 implementation is accepted for unreleased 10.0.0. |
| Session capture, initialization and transport selection | [0039](0039-explicit-configuration-resolution.md#passive-session-capture-and-construction-order-accepted-5-november-2026) captures properties/debug as data and supplies completed properties at owned construction; [0038](0038-connection-configuration-conflicts.md#explicit-protocol-and-provider-selection-accepted-5-november-2026) owns explicit protocol interpretation, OAuth usernames and provider-selector conflicts; [0015](0015-execution-views-and-transport-pooling.md#native-session-state-and-initialization-accepted-5-november-2026) preserves native ownership. Accepted under #969; implementation and delivery are tracked there. |
| Connect, read and write socket timeouts | [0003](0003-immutable-configuration-snapshots.md#independent-socket-timeout-choices-accepted-22-october-2026): common convenience, individual choices, raw-property precedence and inherited fallbacks; [0015](0015-execution-views-and-transport-pooling.md#independent-socket-timeout-resolution-accepted-22-october-2026) preserves supplied Session settings and effective inspection; [0025](0025-factory-scoped-locked-configuration.md#socket-timeout-lock-scope-accepted-22-october-2026) scopes locks. |
| Fail-fast inherited configuration and passive builder inspection | [0003](0003-immutable-configuration-snapshots.md#fail-fast-validation-and-passive-inspection) separates source resolution, inherited-rule validation and stored-choice inspection; [0027](0027-factory-scoped-sending-limits.md#inherited-rate-rules-fail-fast) records the complete rate-rule example and [0031](0031-public-api-and-internal-construction.md#inspect-incomplete-configuration-without-building-it) owns passive getters. The [Email image-resolution clarification](0003-immutable-configuration-snapshots.md#email-image-resolution-validation-accepted-2-november-2026) selects `buildEmail()` for effective image settings; accepted 2 November 2026, implemented under #957 for unreleased 10.0.0. |
| Factory-scoped configuration locks | [0025](0025-factory-scoped-locked-configuration.md), implemented for unreleased 10.0.0 under #740. Its delegated-send addendum defines the lock contract for [0029](0029-smtp-submission-failover.md)'s approved failover routes. |
| Factory-scoped sending limits | [0027](0027-factory-scoped-sending-limits.md): configurable message/recipient rates, optional spreading and named allowance groups; the [sending-limit concurrency map](../concurrency/09-sending-limits.md) describes the local #751 implementation. Cross-application coordination remains separate research under [#753](https://github.com/bbottema/simple-java-mail/issues/753). |
| Configuration provenance diagnostics | [0004](0004-configuration-provenance-diagnostics.md), with locked-value provenance obligations in [0025](0025-factory-scoped-locked-configuration.md). |
| Spring Boot auto-configuration | [0005](0005-spring-integration-and-boot-compatibility.md), including [explicit Java telemetry activation](0005-spring-integration-and-boot-compatibility.md#explicit-java-activation-accepted-22-october-2026); [0034](0034-optional-opentelemetry-integration.md) keeps activation and integration selection independent. Locked-property loading and metadata remain in [0025](0025-factory-scoped-locked-configuration.md). |
| DKIM sender and signing-domain capitalization | [0006](0006-optional-modules.md#dkim-identity-domain-comparison-accepted-22-october-2026): compare same-domain/subdomain identity rules without changing caller spelling or DNS key restrictions; [0001](0001-email-configuration-scopes-and-inheritance.md) and [0008](0008-minimal-mime-structures-and-protection-order.md) retain message scope and protection order. |
| Complete incoming OpenPGP signatures | [0008](0008-minimal-mime-structures-and-protection-order.md#complete-incoming-openpgp-signature-results-accepted-28-october-2026) and [0031](0031-public-api-and-internal-construction.md#individual-openpgp-result-inspection-accepted-28-october-2026): core-owned per-occurrence facts, conservative complete summary, one-result shortcuts and independent decryption. Implemented under [#704](https://github.com/bbottema/simple-java-mail/issues/704); older selected-only snapshots do not establish completeness. |
| Incoming OpenPGP transfer encoding | [0008](0008-minimal-mime-structures-and-protection-order.md#transfer-encoding-on-incoming-openpgp-parts-accepted-28-october-2026): decode signature/ciphertext payloads through Jakarta Mail while retaining the first signed entity, original EML and existing failure/ownership contracts. Implemented under [#704](https://github.com/bbottema/simple-java-mail/issues/704) for unreleased 10.0.0. |
| Shared upstream DKIM engine | [0008](0008-minimal-mime-structures-and-protection-order.md#shared-upstream-dkim-engine-accepted-23-october-2026): upstream owns signing semantics; SJM owns finalized MIME and protection ordering. Preserve legacy callers and an Angus-free SJM path under [#855](https://github.com/bbottema/simple-java-mail/issues/855). |
| Dynamic module loading | [0006](0006-optional-modules.md), including [factory-owned S/MIME key reuse and configurable entry capacity](0006-optional-modules.md#factory-owned-smime-key-reuse); provider discovery and MIME separation in [0007](0007-provider-neutral-mime-boundary.md). [0034](0034-optional-opentelemetry-integration.md) loads a stateless telemetry module while keeping supplied configuration and SDKs outside the shared cache. |
| CLI generation from builder Javadocs | [0018](0018-cli-from-builder-contracts.md), including ordered builder occurrences, literal values versus help options, [removed-option ordering](0018-cli-from-builder-contracts.md#removed-execution-options-follow-help-ordering-accepted-27-october-2026) (#734) and [retired spellings used as values](0018-cli-from-builder-contracts.md#retired-execution-spellings-as-literal-values-accepted-27-october-2026) (#734), with explicit optionality in [0009](0009-nullability-and-cli-optionality.md) and the [generation procedure](../DEVELOPMENT.md#generated-cli-metadata). |
| Optional local CLI daemon | [0019](0019-local-cli-daemon.md), including [bounded standalone shutdown](0019-local-cli-daemon.md#bounded-standalone-process-shutdown-accepted-30-october-2026) (#488), [complete startup configuration](0019-local-cli-daemon.md#complete-startup-configuration-accepted-28-october-2026) (#488), [one argument-file expansion at the caller boundary](0019-local-cli-daemon.md#expand-argument-files-once-accepted-27-october-2026) (#488), [the Mailer handoff](0047-predictable-mail-execution.md#where-the-cli-daemon-meets-the-mailer) and [process-mode checks](../DEVELOPMENT.md#exercising-cli-process-modes). |
| Mandatory STARTTLS configuration consistency | [0021](0021-mandatory-starttls-configuration-consistency.md) covers the construction guard, opportunistic behavior and regression coverage. |
| SMTP relay public-key pinning | [0048](0048-tls-public-key-pinning.md) covers mandatory TLS checks, [independent pin locks](0048-tls-public-key-pinning.md#keep-the-pin-lock-independent-of-trust-and-hostname-locks), [failover after a mismatch](0048-tls-public-key-pinning.md#apply-each-destinations-pins-and-the-existing-certificate-failure-policy), [probe results](0048-tls-public-key-pinning.md#report-the-observed-key-and-the-pin-check-separately) and [key rotation](0048-tls-public-key-pinning.md#rotate-keys-by-replacing-the-mailer). |
| Managed Angus connection resources | [0015](0015-execution-views-and-transport-pooling.md), [0017](0017-deadlines-and-physical-cancellation.md), [0020](0020-dedicated-smtp-connection-diagnostics.md) and [0021](0021-mandatory-starttls-configuration-consistency.md); custom-factory cleanup, shared write-timeout ownership and regression landmarks are mapped in the [concurrency guide](../concurrency/07-angus-transport-abort.md). |
| Per-message onward REQUIRETLS | [0023](0023-per-message-requiretls.md), applying Email scope and governance from [0001](0001-email-configuration-scopes-and-inheritance.md) and [0002](0002-email-defaults-and-overrides.md). |
| Dedicated SMTP connection and recipient diagnostics | [0020](0020-dedicated-smtp-connection-diagnostics.md#checking-recipients-before-upload) covers the fluent probe API, dedicated connections and partial findings. It also owns [individual interruption flags](0020-dedicated-smtp-connection-diagnostics.md#which-check-was-interrupted) and [interruption during cleanup](0020-dedicated-smtp-connection-diagnostics.md#remembering-an-interruption-across-routes). [0025](0025-factory-scoped-locked-configuration.md#message-locks-and-targeted-diagnostics) explains how Email and explicit diagnostic inputs differ. |
| Inspect delivery across a cluster or failover chain | [0029](0029-smtp-submission-failover.md#inspecting-configured-delivery-routes) defines the routes a preview or explicit all-route probe inspects and why a later send can differ. |
| Connection checks inside a settings callback | [0016](0016-bounded-async-admission-and-shutdown.md#checks-during-route-capture) covers route capture and [live settings copies](0014-send-time-rehearsal.md#session-settings-during-shutdown), including offline previews. |
| Shutdown and preparation | [0016](0016-bounded-async-admission-and-shutdown.md#one-owner-for-mailer-shutdown) owns cleanup initiation and [connection check pickup](0016-bounded-async-admission-and-shutdown.md#who-may-start-a-connection-check). [0014](0014-send-time-rehearsal.md#session-settings-during-shutdown) owns the preparation settings retained on close. |
| Async send and batch connection pooling | [0015](0015-execution-views-and-transport-pooling.md) and [0016](0016-bounded-async-admission-and-shutdown.md); [executor admission](../concurrency/03-executor-admission.md) and [pool claims/leases](../concurrency/06-pool-claims-and-leases.md) describe current state machines. Sending limits and selected-configuration ownership are recorded in [0027](0027-factory-scoped-sending-limits.md). |
| Concurrent execution, ownership and model checking | [0047](0047-predictable-mail-execution.md) defines [who decides each transition](0047-predictable-mail-execution.md#2-give-each-decision-one-owner), [how to check safety and progress](0047-predictable-mail-execution.md#11-check-both-safety-and-progress) and [how to compare Java with the model](0047-predictable-mail-execution.md#13-check-observable-java-behavior-against-the-accepted-specification) before [simplifying state](0047-predictable-mail-execution.md#15-establish-conformance-before-simplifying-state). Review [changes outside the wait inventory](0047-predictable-mail-execution.md#discover-changes-outside-the-wait-inventory) too. |
| Testing a shared promise across Java APIs | [0047](0047-predictable-mail-execution.md#exercise-the-same-promise-through-different-java-operations) explains how to reuse behavioral checks and [measure what they detect](0047-predictable-mail-execution.md#measuring-what-the-checks-detect). [Check promises independently](0047-predictable-mail-execution.md#check-promises-independently) against the [minimum property list](../../tools/mail-execution/obligations.py). |
| SMTP submission failover and nested failover Mailers | [0029](0029-smtp-submission-failover.md), the [implementation architecture](../failover/architecture.md), and [regression coverage](../failover/architecture.md#10-regression-evidence-and-maintenance-verification) describe configuration and ownership. Failover covers classified connection failures before submission. |
| Safe mail-send retries | [0030](0030-safe-bounded-mail-send-retries.md): implemented for 10.0.0 under #756. Full-envelope temporary-failure evidence from [0011](0011-transport-neutral-submission-outcomes.md), initial routing from [0029](0029-smtp-submission-failover.md), one final outcome from [0012](0012-terminal-send-observation.md), and selected allowance charging from [0027](0027-factory-scoped-sending-limits.md). |
| Total deadlines and physical abort | [0017](0017-deadlines-and-physical-cancellation.md), with outcome and callback boundaries in [0011](0011-transport-neutral-submission-outcomes.md) and [0012](0012-terminal-send-observation.md); see the [concurrency collection](../concurrency/README.md) for transitions and races. |
| Transport-neutral submission outcomes | [0011](0011-transport-neutral-submission-outcomes.md), supported by [0007](0007-provider-neutral-mime-boundary.md). Opt-in retry eligibility is recorded separately in [0030](0030-safe-bounded-mail-send-retries.md); retry guidance alone does not initiate replay. |
| Recipient-rejection handling | [0028](0028-per-email-recipient-rejection-handling.md): per-email continuation choice under [#754](https://github.com/bbottema/simple-java-mail/issues/754), reusing governance from [0002](0002-email-defaults-and-overrides.md) and unchanged receipt/failure semantics from [0011](0011-transport-neutral-submission-outcomes.md); see the [provider-boundary guide](../concurrency/07-angus-transport-abort.md#per-email-recipient-rejection-handling). |
| Per-Mailer terminal send observation and actual-send timings | [0012](0012-terminal-send-observation.md) and [0026](0026-actual-send-diagnostics.md), with separate rate-limit wait reporting in [0027](0027-factory-scoped-sending-limits.md). Retry history and one final logical-send outcome follow [0030](0030-safe-bounded-mail-send-retries.md). |
| Exact EML submission | [0013](0013-exact-eml-submission.md) governs exact content. [0046](0046-finalizing-mail-for-queued-submission.md) covers creating it from a rehearsal. |
| Durable mail queues, editable and exact EML workers, Spring messaging | [0044](0044-durable-mail-queue-handoff.md) defines producer, preparer, worker and queue responsibilities, including [custom gateway handoff](0044-durable-mail-queue-handoff.md#keep-delivery-instructions-with-a-custom-handoff). [0046](0046-finalizing-mail-for-queued-submission.md) preserves the approved message and its delivery envelope together. |
| Mailer capacity, direct reservations and pull-based mail dispatch | [0045](0045-capacity-signals-for-pull-based-dispatch.md) covers [notifications and grants](0045-capacity-signals-for-pull-based-dispatch.md#when-to-invite-the-next-job) and [reserving a single send](0045-capacity-signals-for-pull-based-dispatch.md#reserving-admission). [0047](0047-predictable-mail-execution.md) defines fair offers, FIFO admission and [completed retirement](0047-predictable-mail-execution.md#9-make-completed-retirement-meaningful). |
| DSN envelope identifiers | [0022](0022-dsn-identifiers-belong-to-send-attempts.md) covers per-attempt identifiers. [0001](0001-email-configuration-scopes-and-inheritance.md) covers recipient-level options and provider support. |
| Interpreting received delivery reports; integration rather than workflow ownership | [0008](0008-minimal-mime-structures-and-protection-order.md#interpreted-mail-facts-remain-part-of-email-accepted-2026-10-16), supported by [0006](0006-optional-modules.md) and [0031](0031-public-api-and-internal-construction.md). Feature #763 and Docker integration patterns #764 remain independently trackable. |
| Content inspection and provider-discovery performance | [Initial audit](../research/smtp-performance/initial-audit-results.md), [inspection optimization](../research/smtp-performance/inspection-optimization-results.md), and [discovery results and final decision](../research/smtp-performance/provider-discovery-results.md), with retained measurements and the [manual harness](../../tools/performance/README.md). |
| SMTP conformance and fault injection | [Runner, scenario matrix and evidence format](../../tools/smtp-conformance/README.md). The [maintainer workflow](../MAINTAINER_WORKFLOW.md#6-verify) defines the release gate. |
| Authenticated SOCKS sockets | [0043](0043-direct-authenticated-socks-sockets.md) and [socket ownership](../concurrency/14-authenticated-socks-bridge.md); [0010](0010-authenticated-socks-bridge.md) preserves the superseded bridge design. |
| Smart MIME structure selection and protection | [0008](0008-minimal-mime-structures-and-protection-order.md), with the finalized-content boundary in [0007](0007-provider-neutral-mime-boundary.md). |
| Send-time validation, rehearsal and envelope preview | [0014](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content) distinguishes local envelope resolution from message preparation. [0046](0046-finalizing-mail-for-queued-submission.md#delivery-instructions-at-each-stage) covers retaining a full rehearsal for submission. |
| Counting SMTP recipients | [0014](0014-send-time-rehearsal.md#one-entry-per-smtp-mailbox) defines ordered mailbox occurrences and [how a named group contributes its members](0014-send-time-rehearsal.md#resolving-a-group-for-delivery). [0027](0027-factory-scoped-sending-limits.md#count-attempted-submissions) covers the cost of sending to those recipients. |
| Runtime non-null instrumentation | [0009](0009-nullability-and-cli-optionality.md), including why current default builds disable it. |
| Related: config defaults/overrides and Spring property mapping | [0001](0001-email-configuration-scopes-and-inheritance.md)–[0005](0005-spring-integration-and-boot-compatibility.md); opt-in restrictions in [0025](0025-factory-scoped-locked-configuration.md). |
| Outlook/EML conversion, resource naming and parse-side classification | [0006](0006-optional-modules.md), [0008](0008-minimal-mime-structures-and-protection-order.md), [0013](0013-exact-eml-submission.md) and the [conversion guide](https://www.simplejavamail.org/email-conversion.html#resource-representation-boundaries). |
| Related: transport strategy properties | [0007](0007-provider-neutral-mime-boundary.md) and [0021](0021-mandatory-starttls-configuration-consistency.md), including Session ownership and TLS-policy boundaries. |

## Evidence and status conventions

Active implementation plans live under `docs/plans/` and are retired after their useful decisions, procedures and research have been incorporated into these maintained resources. GitHub issues and Git history retain implementation history; historical plan citations use fixed commits rather than an archive folder. CLI package publication remains separate under [#708](https://github.com/bbottema/simple-java-mail/issues/708).

The extraction was recorded on 16 September 2026 against `codex/10.0.0` at `a4eda9e6557b1a2fb61a7ced60163b80075bc00b`, including the visible uncommitted ENVID work. It covers unreleased mechanisms as requested; being implemented on this branch does not mean being released.

Records link historical commits and live GitHub issues/comments, then identify the relevant current source and existing tests. A dated issue requirement or explanatory commit is evidence of recorded motivation. Code establishes behavior and supports architectural interpretation; it does not prove an undocumented original intention. Alternatives are identified as historical choices where supported, or as retrospective tradeoff analysis. The recording date is not an invented original decision date.

Local implementation and live issue text can differ. In particular, an open issue or stale progress paragraph does not erase a verified commit, while an accepted plan does not prove implementation. ENVID, ORCPT and per-recipient NOTIFY were subsequently accepted for unreleased 10.0.0; negotiated PIPELINING/CHUNKING are not promoted from roadmap to completed mechanisms. Deferred alternatives remain in the linked plans/issues instead of becoming newly accepted ADRs.

This pass added documentation and checked its references; it did not rerun the Java suites cited as existing evidence. Future changes in architectural direction should add a superseding record and link the affected decisions.


The 23 October review applies [ADR 0031's paired-backoff rule](0031-public-api-and-internal-construction.md#paired-backoff-choices-accepted-23-october-2026) to rejected required-cap replacements under [#859](https://github.com/bbottema/simple-java-mail/issues/859), and [ADR 0008's locale-independent image metadata rule](0008-minimal-mime-structures-and-protection-order.md#locale-independent-image-metadata-accepted-23-october-2026) to classpath guessing and URL fallback under [#860](https://github.com/bbottema/simple-java-mail/issues/860). Both corrections target unreleased 10.0.0; their issues track delivery.


The 23 October follow-up accepts [optional generic header recovery](0035-tolerant-reading-and-strict-production.md#undecodable-optional-root-header-text-accepted-23-october-2026) under [#861](https://github.com/bbottema/simple-java-mail/issues/861) and [Outlook receipt parity](0035-tolerant-reading-and-strict-production.md#outlook-receipt-route-parity-accepted-23-october-2026) under [#863](https://github.com/bbottema/simple-java-mail/issues/863). It also clarifies [interpreted sender-address locks](0025-factory-scoped-locked-configuration.md#interpreted-sender-address-locks-accepted-23-october-2026) under [#740](https://github.com/bbottema/simple-java-mail/issues/740), [OpenPGP receive drafts](0031-public-api-and-internal-construction.md#openpgp-receive-decryption-drafts-accepted-23-october-2026) under [#704](https://github.com/bbottema/simple-java-mail/issues/704), [local pre-provider preparation](0011-transport-neutral-submission-outcomes.md#local-preparation-before-provider-entry-accepted-23-october-2026) and [terminal agreement](0012-terminal-send-observation.md#local-preparation-failure-agreement-accepted-23-october-2026) under [#865](https://github.com/bbottema/simple-java-mail/issues/865), and [explicit connection clears](0003-immutable-configuration-snapshots.md#explicit-connection-clears-over-raw-overlays-accepted-23-october-2026) under [#800](https://github.com/bbottema/simple-java-mail/issues/800). These decisions target unreleased 10.0.0; their issues own implementation and delivery status.

The [connection conflict policy in ADR 0038](0038-connection-configuration-conflicts.md), accepted on 24 October 2026 under [#867](https://github.com/bbottema/simple-java-mail/issues/867), adds strict construction-time comparison of explicit connection declarations, an advanced override mode and coherent raw/typed proxy composition. Implemented for unreleased 10.0.0; this decision supersedes conflicting ordinary connection-precedence wording in the related records.

The [26 October extension of ADR 0039](0039-explicit-configuration-resolution.md#complete-layered-adoption-accepted-26-october-2026) adopts all layered Email/Mailer configuration consumers while preserving source-loading, feature-owned merge rules, mandatory restrictions and public contracts. #867 tracks delivery of this implemented expansion.

The 29 October review accepts [literal imported filenames](0035-tolerant-reading-and-strict-production.md#literal-imported-filenames-accepted-29-october-2026) under [#899](https://github.com/bbottema/simple-java-mail/issues/899) and [#916](https://github.com/bbottema/simple-java-mail/issues/916). Decode filenames without applying Content-ID bracket removal or mistaking a supplied `UnknownAttachment` name for absent metadata; actual IDs and existing missing-name fallbacks retain their interpretation.

The [delivery-report Action clarification](0035-tolerant-reading-and-strict-production.md#comments-in-delivery-report-actions-accepted-29-october-2026) under [#763](https://github.com/bbottema/simple-java-mail/issues/763) reads one recognized action while ignoring valid external comments. Malformed or competing tokens and the existing duplicate-field rules retain unavailable facts and warnings; source content stays unchanged.

The [received Content-ID comment clarification](0035-tolerant-reading-and-strict-production.md#external-comments-on-imported-content-ids-accepted-29-october-2026) under [#920](https://github.com/bbottema/simple-java-mail/issues/920) ignores valid external comments and folding whitespace when interpreting resource identity. Case-sensitive core spelling, filenames, resource occurrence rules and exact/protected source bytes remain unchanged; malformed or competing framing retains its existing fallback.

The subsequent 29 October feature review accepts [SOCKS authentication secrecy and complete replies](0010-authenticated-socks-bridge.md#authentication-logging-and-reply-boundaries-accepted-29-october-2026)
under #901/#902, attempt-specific final retry receipts under [ADR 0011](0011-transport-neutral-submission-outcomes.md) (#756),
opaque signed content inside encrypted S/MIME under [ADR 0008](0008-minimal-mime-structures-and-protection-order.md) (#905),
atomic shared S/MIME key loading under [ADR 0006](0006-optional-modules.md) (#906), numeric delivery-report timezone-hour bounds
under [ADR 0035](0035-tolerant-reading-and-strict-production.md) (#763), and required calendar inputs under
[ADR 0031](0031-public-api-and-internal-construction.md) (#904). The issues track implementation and delivery for unreleased 10.0.0.
ConfigLoader required-reference maintenance applies the same existing input-boundary rule without changing source-reading timing.
The maintainer subsequently accepted transparent established SOCKS forwarding under [ADR 0010](0010-authenticated-socks-bridge.md) (#907):
remove the accidental bridge-side timeout while retaining client timeout and pool lifetime ownership. Pending remote setup is handled separately under #909.

The next accepted 29 October follow-up distinguishes typed delivery overrides from expert raw recipient headers under
[ADR 0014](0014-send-time-rehearsal.md) and [ADR 0002](0002-email-defaults-and-overrides.md) (#908).
[ADR 0010](0010-authenticated-socks-bridge.md) and [ADR 0017](0017-deadlines-and-physical-cancellation.md) own per-tunnel pending socket
ownership and propagation of client closure through authenticated SOCKS setup (#909). These corrections preserve existing validation modes,
mandatory locks, client timeout authority and established pooled connection lifetimes; the issues track delivery for unreleased 10.0.0.

The subsequent SOCKS review accepts [destination and frame boundaries in ADR 0010](0010-authenticated-socks-bridge.md#socks-destination-and-frame-boundaries-accepted-29-october-2026)
under #910–#913: carry IPv4/IPv6 and unresolved domain destinations, use a provider-compatible IPv4 loopback hop, reject incomplete or malformed
CONNECT replies, and validate effective username/password lengths in UTF-8 octets before connection effects. Public configuration and the
separately tracked pending setup ownership remain intact; the issues track delivery for unreleased 10.0.0.

The maintainer also accepted bounded daemon control/reply separation under [ADR 0019](0019-local-cli-daemon.md) (#488), preserving authenticated
admission, retained request identities, accepted work and bounded shutdown. [ADR 0035](0035-tolerant-reading-and-strict-production.md) (#914)
applies existing raw address preservation after a MIME/EML grammar failure, keeping successful interpretation, ordinary outgoing validation,
content failures and exact-source boundaries unchanged. Both corrections target unreleased 10.0.0; their issues track delivery.

The retained detached-signature clarification in [ADR 0008](0008-minimal-mime-structures-and-protection-order.md#retained-detached-signed-content-after-decryption-accepted-29-october-2026)
and [ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md) preserves signed MIME containers in generated decrypted Outlook MSG EML and
retained S/MIME views, independently of readable-content merging. [#918](https://github.com/bbottema/simple-java-mail/issues/918) tracks this
restoration for unreleased 10.0.0; opaque signature handling and original-source ownership keep their existing contracts.

The [received-identifier clarification in ADR 0022](0022-dsn-identifiers-belong-to-send-attempts.md#received-identifier-preservation-accepted-29-october-2026)
preserves reported ENVID spelling and distinguishes different repeated values under the original [#763](https://github.com/bbottema/simple-java-mail/issues/763).
Ordinary header unfolding and existing leading-whitespace handling remain in place; no API or outgoing policy changes.


The [authenticated SOCKS capacity decision](0010-authenticated-socks-bridge.md#setup-capacity-is-separate-from-established-forwarding-accepted-29-october-2026) under [#921](https://github.com/bbottema/simple-java-mail/issues/921) separates bounded setup admission from established forwarding. A reserved forwarding path precedes CONNECT success, explicit ownership transfer releases the setup worker, and overload retires only the new peer. [ADR 0015](0015-execution-views-and-transport-pooling.md#authenticated-proxy-setup-capacity-accepted-29-october-2026) retains the distinction from application executors and transport pools. Client timeouts and the existing established-write observation limit remain unchanged.

The [local anonymous greeting/request clarification](0010-authenticated-socks-bridge.md#local-anonymous-greeting-and-request-validation-accepted-29-october-2026)
selects method 00 only when offered and rejects invalid CONNECT version/reserved framing before remote effects. This issue-free internal
hardening preserves supported Angus/JDK traffic, per-peer cleanup and existing bridge ownership without adding methods or configuration.

The [OpenPGP module-path clarification in ADR 0006](0006-optional-modules.md#openpgp-on-the-java-module-path-accepted-29-october-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704) grants the common loader qualified implementation access and resolves the
existing Kotlin runtime dependency when OpenPGP is selected. Public APIs, ordinary classpath behavior and optional-feature boundaries stay intact.

The 31 October review accepts [parameterized S/MIME attachment recognition in ADR 0035](0035-tolerant-reading-and-strict-production.md#parameterized-smime-attachments-accepted-31-october-2026)
under [#927](https://github.com/bbottema/simple-java-mail/issues/927), [help before mail configuration in ADR 0018](0018-cli-from-builder-contracts.md#help-before-mail-configuration-accepted-31-october-2026)
under [#488](https://github.com/bbottema/simple-java-mail/issues/488), and [collection-valued header-map inputs in ADR 0031](0031-public-api-and-internal-construction.md#collection-valued-header-maps-accepted-31-october-2026)
under [#929](https://github.com/bbottema/simple-java-mail/issues/929). Implemented for unreleased 10.0.0; their issues track delivery.

The maintainer also accepted [ordered plural-recipient results in ADR 0001](0001-email-configuration-scopes-and-inheritance.md#ordered-plural-recipient-results-accepted-31-october-2026)
under [#930](https://github.com/bbottema/simple-java-mail/issues/930): return List from the plural builder while retaining ordered consuming
APIs, snapshots and existing SMTP grouping. Implemented for unreleased 10.0.0; the issue tracks delivery and the deliberate return-descriptor change.

The same review accepts [retained S/MIME artifact types in ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md#retained-smime-artifact-types-accepted-31-october-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704), [distinct detached-signature attachment occurrences in ADR 0008](0008-minimal-mime-structures-and-protection-order.md#detached-smime-attachment-occurrences-accepted-31-october-2026)
under [#704](https://github.com/bbottema/simple-java-mail/issues/704), and [required DKIM identity replacements in ADR 0031](0031-public-api-and-internal-construction.md#required-dkim-identity-replacements-accepted-31-october-2026)
under [#933](https://github.com/bbottema/simple-java-mail/issues/933). These preserve type metadata, distinct source occurrences and previous
builder choices after rejected null input, respectively. They target unreleased 10.0.0; their issues track implementation and delivery.

The 1 November 2026 feature follow-ups clarify [actual OpenPGP decryption evidence in ADR 0008](0008-minimal-mime-structures-and-protection-order.md#complete-incoming-openpgp-signature-results-accepted-28-october-2026)
under #704; [daemon startup, selected-key identity and request directories in ADR 0019](0019-local-cli-daemon.md) under #488, #488 and #488;
[explicit failed-route ports in ADR 0026](0026-actual-send-diagnostics.md#connection-failover-and-executor-side-preparation) under #755;
[protected header boundaries and calendar charsets in ADR 0035](0035-tolerant-reading-and-strict-production.md#first-protected-mime-header-boundary-accepted-1-november-2026)
under #704 and #945; and [explicit edits after copying in ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md#explicit-edits-after-copying-accepted-1-november-2026)
under #786. Existing feature issues retain the unreleased follow-up work; #945 separately tracks a declared-charset bug present in released 9.3.9.
The issues distinguish accepted decisions from implementation and delivery.
