# ADR 0014: Rehearse governed send preparation without SMTP

- Status: Accepted
- Decision recorded: 2026-09-16; not the original introduction date
- Applies to: 10.0.0 validation, rehearsal and delivery envelope inspection
- Implementation baseline: `codex/10.0.0` at `a4eda9e6`
- [Envelope inspection](#preview-delivery-before-preparing-content) accepted 27 December 2026. Implemented under [#1001](https://github.com/bbottema/simple-java-mail/issues/1001).
- [Session settings during shutdown](#session-settings-during-shutdown) and [group resolution](#resolving-a-group-for-delivery) accepted 29 December 2026. Implemented for 10.0.0.
- Related decisions: [ADR 0002: Governance](0002-email-defaults-and-overrides.md), [ADR 0013: Exact EML](0013-exact-eml-submission.md)

## Context

An Email draft can omit a From address that the chosen Mailer supplies through defaults. Validating only the draft can therefore reject a message that would send successfully. Conversely, address-only validation can accept a message whose MIME conversion, requested security processing or final encoded size will fail.

Applications also need to inspect, preview or archive what this Mailer would prepare without opening SMTP. Returning only success/failure discards useful prepared facts and forces callers to reproduce governance or conversion themselves.

## Decision

### CLI preparation without sending resources (accepted 7 November 2026)

CLI validation uses the same governed preparation as `Mailer.validate` and rehearsal, but does not need to construct a sending Mailer.
Resolve and validate the selected configuration, then prepare the primary message through the shared MIME/security/size pipeline with
an independently owned MIME Session. Preserve defaults, overrides, locks, warnings, exact EML, provider encoding settings and content ownership.
Configuration validation stays passive about transports and authentication callbacks; ordinary content and key processing keep their existing work.

A ready profile-compatible daemon Mailer may supply that preparation through its existing validation operation. A cold, pending, failed or
retiring profile instead uses transient preparation without publishing a sending entry or waiting for SMTP startup. Neither case starts
sending workers, SMTP connections, allowance registrations or connection pools for validation. Existing daemon pool activity remains independent.
The later send path still constructs its normal owned route and activates configured resources.

Keep batch support available to the process. The exception is scoped to CLI validation's preparation path, without changing configured pool
sizes, logging mode or module availability. [#488](https://github.com/bbottema/simple-java-mail/issues/488) owns CLI routing and lifetime under
[ADR 0019](0019-local-cli-daemon.md#validation-reuses-only-ready-mailers-accepted-7-november-2026); #688/#709 retain preparation semantics.

### Preparation outlives sending resources (accepted 2 November 2026)

Closing a Mailer releases sending resources while rehearsal and validation remain available through that Mailer's own preparation rules. Full/base modes and exact EML share this lifetime. Preparation takes no send place. Only a reader still copying the live settings can delay release of that Session. Once it has a private copy, even a long rehearsal can finish after the Session changes owners.

Give each preparation a stable receiver-owned context before invoking application content or security code. While open, preserve effective supplied Session authority. When shutdown starts, retain an independent preparation view for calls during/after closing; another owner of the sending Session cannot replace its size, governance or MIME configuration. Capture metadata only, without attachment/key reads or transport work. Public getSession() retains the sending Session's identity; borrowed content keeps its existing ownership and stability requirements.

The preparation context owns its property containers and inherited String view while borrowing opaque delegates by identity. Its MIME-only Session carries no sending converter/owner registration and produces no Session-bootstrap debug output. Ordinary metadata-capture failure is retained as a preparation failure rather than selecting a later Session owner; initiating sending cleanup remains independent, including when a fatal capture Error propagates.

Preserve current validation/failure, security/size, exact-byte and returned-snapshot contracts. This adds no public setting or send observations. #709 tracks implementation and delivery for unreleased 10.0.0.

Make `Mailer.rehearse(email)` a no-SMTP execution of the Mailer's preparation rules and return an immutable `MailRehearsal` snapshot. For composed Email, apply this Mailer's defaults/overrides, validate the effective Email, run the normal security/MIME pipeline, serialize once and check the size of those encoded bytes. Return the effective Email, defensive EML bytes, encoded size, effective Message-ID and explicit transport-envelope facts.

Detach the governed Email from the caller's draft before generated Message-ID propagation. Rehearsal may backfill the ID into its own effective Email, but must not change the caller's Email. The rendered EML is the authoritative output of this rehearsal; do not expose a mutable Jakarta Mail MimeMessage as the snapshot API.

`Mailer.validate(...)` delegates to rehearsal and discards the snapshot. The choice between the methods is whether the caller needs prepared output, not a difference in default validation depth. Calling both is redundant. Direct `EmailValidator` use remains a lower-level validation choice with a different scope.

Provide `rehearse(email, false)` and the matching validation overload for a deliberate base-MIME mode. It still applies governance and client checks, but skips security processing and final-size enforcement. Its bytes and size describe the base representation, not the secured message that a later send would produce. Full mode loads the requested optional DKIM, S/MIME and OpenPGP modules and exposes missing-module/security failures just as preparation should.

Share preparation rules with sending without calling public rehearsal from the send path. Sending validates the governed Email and converts it once when using the sending Session. Calling full rehearsal first inside every send would render/sign twice, perform unnecessary work and potentially produce two different generated representations.

#### Session settings during shutdown

A preview that holds the preparation lock while waiting for `Properties.clone()` can block shutdown. Meanwhile,
a callback inside `Properties.forEach()` can hold the properties lock and ask the Mailer to close.
If shutdown needs the preparation lock, neither thread can return, even when the callback never waits
on the future. Follow the [Mailer shutdown decision](0016-bounded-async-admission-and-shutdown.md#one-owner-for-mailer-shutdown)
to establish who will freeze the settings before shutdown invokes any callbacks.

Keep the current snapshot point. The initiating `closeAsync()` captures the settings or records the
capture failure before returning, even when accepted sends still have to drain. Deferring the copy to
the cleanup worker would let a later change to `mail.from` alter an earlier Mailer's rehearsal.
A caller joining a shutdown already in progress gets its own future without waiting for the copy.
Only completed cleanup releases the Session for another owner.

Keep caller-controlled property access outside the Mailer and preparation monitors. Coordinate the
choice of live or frozen settings with Session retirement so a racing preparation can never read a
replacement owner's settings. A preparation that already has its private copy can finish independently.
This rule also covers metadata capture by a delivery preview or an Email probe. Those operations keep
their own rules for whether a route is still available.

**Amended 30 December 2026.** While copying live settings, a supplied getter can hold a lock
needed by a connection check. Apply the [same-thread diagnostic restriction](0016-bounded-async-admission-and-shutdown.md#checks-during-route-capture)
to that copy, including the shutdown freeze. End it before continuing preparation with
private settings. A caller can still preview a draft without acquiring a connection or a send place.

### Typed delivery overrides and raw header control (accepted 29 October 2026)

**11 November 2026.** Explicit generic To/Cc/Bcc setters on a composed Email now populate the corresponding typed recipient fields.
Those values participate in the normal selected address validator, encoded-word and injection checks, warnings-only policy, and mandatory
locks. This supersedes the former raw-header mailbox-validation escape. The exact source still carries its original bytes and its separately
chosen envelope. [ADR 0035](0035-tolerant-reading-and-strict-production.md#readable-selected-headers-and-semantic-output-accepted-10-november-2026)
owns the received-header and reconstructed-output distinction.

Normal composed-message preparation validates typed `withOverrideReceivers` recipients with the selected Mailer's configured address validator,
encoded-word address protection and name/address injection scanning. Visible typed fields remain validated too. Apply this after ordinary
governance and applicable locks, retaining supplied order, duplicate occurrences and recipient metadata without reparsing or normalizing
the values on the draft. [Resolving a group for delivery](#resolving-a-group-for-delivery) is a separate operation.
Validation, rehearsal and sending share this boundary; warnings-only mode still reports ordinary findings without blocking preparation.

The earlier development contract allowed raw custom To/Cc/Bcc headers to bypass typed mailbox validation. It still applied general header injection
scanning and mandatory configuration locks to those choices. Clearing
the configurable address validator leaves the existing encoded-word and injection checks active, under the same blocking/warnings-only mode.
Exact EML retains its separate strict envelope validation and authoritative bytes, independently of the composed validator.

[#908](https://github.com/bbottema/simple-java-mail/issues/908) tracks this correction for unreleased 10.0.0. [ADR 0002](0002-email-defaults-and-overrides.md)
continues owning the templates and copied delivery choices; [ADR 0013](0013-exact-eml-submission.md) owns the exact-source boundary.

### Recipient addresses in a rehearsal (accepted 1 November 2026)

The [address-family clarification](0046-finalizing-mail-for-queued-submission.md#preserve-the-type-of-a-destination-15-december-2026) keeps non-SMTP destinations visible in the address-only preview. Asking for an SMTP delivery envelope requires an SMTP list, including after restoring a saved rehearsal.

The rehearsal's recipient list shows the addresses this Mailer would pass to the mail transport, in order. Under the 11 November header
authority clarification above, both ordinary recipient conveniences and explicit generic To/Cc/Bcc setters use typed interpretation and
expand group members. The earlier raw-header route could retain a group as one planned entry. If override receivers are supplied, the list
shows those instead of the recipients from the message headers. The returned list
cannot be changed.

Keep `getEnvelopeRecipients()` for an address-only view. For [queue finalization](0046-finalizing-mail-for-queued-submission.md), use `getDeliveryEnvelope().getRecipients()` as the single typed view of each prepared address and its notification preference in that same order. Take the preference from the transport envelope. Two occurrences can have the same address with different settings, so matching by address alone would lose information. Display names, header roles and certificates stay with the effective message.

The November decision described the addresses passed to the transport. A group supplied as a prepared recipient could still
appear as one entry. The [December amendment](#one-entry-per-smtp-mailbox) supersedes that part of the decision for both
rehearsal modes. Preserving named groups in message headers remains separate research under [#727](https://github.com/bbottema/simple-java-mail/issues/727).

Accepted 5 November 2026: logging-only receipts use this same prepared recipient boundary rather than reconstructing a different list from
typed Email recipients alone. Preserve prepared occurrence order and apply delivery overrides without another MIME
render. This does not change rehearsal or imply SMTP acceptance. [ADR 0011](0011-transport-neutral-submission-outcomes.md#prepared-recipient-intent-without-transport-evidence-accepted-5-november-2026)
and [#723](https://github.com/bbottema/simple-java-mail/issues/723) own the recipient-result correction.

### Preview delivery before preparing content

Accepted 27 December 2026 for [#1001](https://github.com/bbottema/simple-java-mail/issues/1001). Implemented for 10.0.0.

A statement addressed to one customer can cost two recipient places when Finance requires an archive copy. A dispatcher
can defer that statement before opening its attachments or signing it. Even base rehearsal renders the message, so give
the caller a separate way to inspect delivery instructions.

`Email.getRecipients()` describes the To, Cc and Bcc values on that Email. A Mailer can add a copy, redirect delivery
or enforce a locked destination. An exact Email can have an explicit delivery list unrelated to its headers.
Expose the intended SMTP delivery through the existing immutable [SmtpDeliveryEnvelope](0046-finalizing-mail-for-queued-submission.md#delivery-instructions-at-each-stage).
Preserve the explicit envelope sender, including absence when the provider chooses it, and all delivery instructions.

Resolve each composed draft with the relevant Mailer’s defaults, overrides, suppression and mandatory settings.
If a setting is locked, compare the effective value on that route, even when it is absent from the returned envelope.
For example, a locked selector needs the selected signing configuration, and an earlier Mailer’s locked subject
must agree with the selected Mailer’s subject override. A required S/MIME certificate must also be
compatible with the selected protection family. Detect a conflict with OpenPGP on the first route
as well as on later routes. These checks require no signing or encryption.
For exact mail, start with the supplied envelope and apply compatible locks. Inspect only the metadata needed to resolve
delivery. Skip attachment reads, image resolution, MIME rendering, signing, encryption, size checks and identifier
generation. A preview consumes no send admission, connection or sending allowance.

For composed recipients, use the same header writer and mailbox resolution as a send.
Keep mandatory private copies out of those headers and restore their original envelope
occurrences in order. Preview and allowance costing must agree with the final envelope
even when the header writer would change a private address.

`previewDeliveryRoutes(email)` reports each [configured route](0029-smtp-submission-failover.md#inspecting-configured-delivery-routes)
and any local problem resolving it. `previewDeliveryEnvelope(email)` returns a common envelope only when every captured
route resolves and agrees. Otherwise it throws an exception directing the caller to the route details.
An application that needs only the recipient count can still compare those counts across differing envelopes.

The snapshot holds no draft, borrowed content or live route. Rehearsal and sending resolve their own inputs again.
This keeps a slow approval or quota decision independent of resource lifetimes. Applications own any shared charge,
authorization and consistency across their configured routes. Only a full rehearsal qualifies for queue finalization.

[Route preview tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailDeliveryRoutePreviewTest.java)
exercise redirected invoices, mandatory copies, exact content and disagreeing failover destinations.

### One entry per SMTP mailbox

Count and expose each intended SMTP mailbox occurrence in delivery order. Expand an explicit address group into its
members and carry the group’s notification choice to each member. An empty group contributes zero and cannot
require per-recipient notification support. Reject ambiguous or nested groups when forming a delivery envelope
so restoring a snapshot cannot change the mailbox count. Preserve repeated
addresses and their individual choices. A server-managed list address counts once because the relay owns its expansion.
Keep the original message headers and exact bytes intact.

When a completed invoice supplies defaults or overrides, it can contain separate Bcc entries for the same
archive and auditor that the draft names in one group. Compare those copies before
[adding template recipients](0037-repeatable-email-completion.md#add-only-missing-template-collection-values). The invoice costs
three places for the buyer, archive and auditor. A deliberate second auditor in the draft still costs another place.

For the same resolved inputs, the address-only and typed SMTP rehearsal views, envelope preview, queue handoff,
[sending limits](0027-factory-scoped-sending-limits.md#count-attempted-submissions) and
[recipient probes](0020-dedicated-smtp-connection-diagnostics.md#checking-recipients-before-upload) must agree.
Callers can count the entries in `envelope.getRecipients()`. Report an unresolvable SMTP list explicitly. Preserve
the address-only inspection of non-SMTP destinations described above. A real submission can still supply different
[observed results](0011-transport-neutral-submission-outcomes.md#prepared-recipient-intent-without-transport-evidence-accepted-5-november-2026).

#### Resolving a group for delivery

An application can supply `Accounts: buyer@example.org, archive@example.org; (Finance)` as one typed
recipient. A trailing comment, space or tab must not turn its two members into one mailbox. When
Jakarta Mail recognizes one unambiguous named group, use its members. An empty group contributes
no mailboxes. Reject unnamed, nested, malformed or ambiguous groups when forming the delivery list.
Keep ordinary mailboxes intact, including punctuation inside a quoted local part.

For example, `Accounts: <buyer@example.org> auditor;` is missing a comma. A parser can return only
the buyer. The local name `auditor` contains no `@`, so counting those characters would miss the loss.
Check that parsing retained the address text, including local names, before accepting a list or a
single mailbox. Preserve malformed draft input for validation and reject it when restoring exact mail.

Use one interpretation of the delivery list for a given set of inputs. Keep each member's source
position and notification preference through archive matching, counting, preview, rehearsal,
[queue restoration](0046-finalizing-mail-for-queued-submission.md#persisting-the-envelope-independently-of-the-content),
probing and submission. A required copy satisfied by a group member must also appear in the actual
transport recipients. Expanding only the list used for reporting could leave the provider trying
to submit the whole group as one address.

Keep [builder interpretation](0001-email-configuration-scopes-and-inheritance.md#accepted-address-list-follow-up-20-october-2026)
and configured validation intact. The original typed values still undergo the selected checks.
Do not rewrite visible headers, modify exact bytes or relax single-mailbox inputs to accept lists.
Each operation resolves its own current inputs. A preview never fixes a later send's destination.

## Recorded rationale and evidence

- [#451](https://github.com/bbottema/simple-java-mail/issues/451), 2023, moved defaults and overrides to Mailer governance to support different server policies and avoid repeated expensive preparation at ordinary Email construction. This explains why validation of the raw draft is insufficient; it is not a historical claim that rehearsal already existed then.
- [#688](https://github.com/bbottema/simple-java-mail/issues/688) explicitly contrasts direct draft validation with the actual send path and gives the missing-From/default-From example. It asks whether to change `validate` or add a separate method. [Commit `c7e85c88`](https://github.com/bbottema/simple-java-mail/commit/c7e85c88aa92d358644478d6dc572caa7ca76596), 2026-08-24, chooses governed MIME rehearsal plus the security/size switch. The [implementation comment](https://github.com/bbottema/simple-java-mail/issues/688#issuecomment-5396901377) confirms no SMTP and an unchanged supplied Email.
- [#709](https://github.com/bbottema/simple-java-mail/issues/709) records the remaining problem: validation performs useful preparation and discards it. It explicitly calls for defensive bytes, immutable facts, no caller mutation and a snapshot rather than a promise of identical future output.
- [Commit `1b116cf3`](https://github.com/bbottema/simple-java-mail/commit/1b116cf3ff4febd58c7974ece66dde4454cac80b), 2026-08-26, returns the rehearsal result and routes validation through the same preparation. The [completion comment](https://github.com/bbottema/simple-java-mail/issues/709#issuecomment-5423637347) clarifies validate-versus-rehearse and the base-MIME switch.

The detachment and single-conversion behavior are directly verified in [MailerImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailerImpl.java) and [SessionBasedEmailToMimeMessageConverter](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SessionBasedEmailToMimeMessageConverter.java). The implementation avoids redundant rendering; interpreting that separation as prevention of duplicate signing/conversion is code-derived architectural reasoning, not an invented quotation from an earlier design meeting.

## Alternatives and consequences

The following comparisons are retrospective analysis, except for alternatives posed explicitly in #688/#709.

- **Keep Mailer validation limited to the raw Email:** preserves the old behavior but continues false rejection with Mailer defaults and misses MIME/security/size failures. Low-level validation remains available independently.
- **Add another full-preflight method while leaving `validate` unchanged:** reduces semantic migration but adds competing validation contracts to an already broad API. The chosen 10.0.0 behavior makes Mailer validation mean preparation through that Mailer.
- **Return a mutable MimeMessage:** exposes provider and mutation behavior through a preview API. Defensive bytes are a stable artifact with an unambiguous size and preserve provider independence of the result.
- **Validate twice or reuse a hidden cached preparation automatically:** repeated preparation costs work; hidden caching introduces lifetime, stale-input and ownership questions. Callers request a snapshot explicitly, while sending prepares normally.
- **Turn off all MIME work in the fast mode:** would no longer expose a usable base representation or its envelope facts. The selected switch skips security and final-size enforcement while retaining base MIME rendering.

Full validation becomes more expensive and can fail for missing requested security modules or oversized encoded content even when address validation succeeds. That is the intended alignment with send preparation. The base mode is useful when those costs are unwanted, but its successful result does not establish that full secured preparation will succeed.

## Implementation limits and current boundaries

Rehearsal uses the invoking Mailer's governance and pinned effective MIME settings. It does not select a cluster/failover destination, rehearse all routes, or promise
the selected member's eventual templates. [ADR 0029](0029-smtp-submission-failover.md) assigns actual-send governance to the selected destination;
an offline preview deliberately does not acquire that route. Snapshot ownership follows
[ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md).

Rehearsal does not acquire a Transport or pool lease, start a proxy, call a CustomMailer, produce a send observer outcome, or run normal Session/Email logging. It does not test credentials, connectivity, server capabilities or delivery. The no-network boundary here means no mail transport activity; configured content sources and application-provided data sources still have their own I/O behavior during MIME construction. Logging-only/custom-mailer configuration does not replace the normal preparation described by the snapshot.

For composed messages, a later send prepares again: dates, boundaries, Message-IDs and cryptographic output can differ. A rehearsal through this Mailer is not a frozen reservation of a pooled Session or future server transaction. The snapshot's envelope sender is the explicit override, or absent when a provider will derive its default. Do not claim it has predicted every provider choice.

For exact Email, ordinary templates and outgoing protection are bypassed. Applicable locks remain binding. Both rehearsal modes expose the unchanged authoritative bytes. Full mode adds the raw-size check. The normal exact source has no generated Message-ID to propagate. This exception follows source authority in ADR 0013.

The snapshot copies its byte array and recipient list, and its effective Email is the detached prepared view described by [MailRehearsal](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailRehearsal.java). It is not a promise to deep-copy arbitrary attachment/data-source resources or to make a later send byte-identical. Callers requiring an authoritative replay artifact can deliberately use exact EML construction with explicit envelope choices.

[MailerRehearsalTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailerRehearsalTest.java) is the existing regression landmark. This retrospective documentation pass did not rerun Java tests or claim new runtime verification.
