# ADR 0046 — Keep approved content and its delivery envelope together

- Status — Accepted
- Decision date — 2026-12-13
- Target — 10.0.0

## Context

An application may need to show exactly which invoice it approved before a worker sends it. Sending the original draft later can generate another Message-ID, signature or MIME boundary. Storing only the finished EML loses delivery instructions. An archive recipient may be absent from every visible header, and the same address can occur twice with different notification preferences.

In the [Polar Meridian dispatcher](../../simplejavamail.org/src/assets/journal/articles/polar-meridian/examples/PolarMeridianDispatcher.java), reconstructing the delivery options by hand lost both explicit choices for handling a rejected recipient. That mapping belongs with the library that prepares the envelope. The application still decides which messages require retention, where to store them and whether a later send is appropriate.

## Decision

Use the existing [exact Email](0013-exact-eml-submission.md) as the hand-off after a [full rehearsal](0014-send-time-rehearsal.md). The Integration Toolbox can consume a rehearsal the application has inspected or ask one Mailer to perform it once. A base preview cannot qualify because it skips protection and size checks. Finalization performs no SMTP submission, queue write or admission.

The rendered bytes determine the content. For a composed message, finish an unterminated last line with the CRLF that SMTP would supply and check the resulting size against the captured limit. Reject bare CR or LF. An exact source retains every byte. Reject a top-level Bcc, Resent-Bcc or Content-Length header before turning a rehearsal into queued mail. Exact submission would expose those fields, and stripping them could change signed content. Direct exact import retains its existing contract.

The prepared envelope determines delivery. Preserve the ordered recipients, individual notification preferences, shared DSN settings, fixed envelope ID, mandatory DSN requirement, onward TLS requirement and all three [recipient rejection choices](0028-per-email-recipient-rejection-handling.md). An unset sender leaves the usual provider choice open. A workflow requiring a fixed sender must check for it. Automatic [envelope identifiers](0022-dsn-identifiers-belong-to-send-attempts.md) still belong to actual submissions.

### Delivery instructions at each stage

Accepted 27 December 2026 for [#1001](https://github.com/bbottema/simple-java-mail/issues/1001). Implemented for 10.0.0.

Keep `SmtpDeliveryEnvelope` in the core Email API. Its meaning comes from the delivery instructions it holds.
The operation producing it determines what the application can conclude.

| Source | What the envelope describes |
| --- | --- |
| [Local preview](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content) | Intended delivery before rendering content, per route or common to all inspected routes. |
| Rehearsal | The addresses and options derived from this Mailer’s prepared message or explicit delivery list. |
| Exact Email | The delivery instructions supplied with the authoritative bytes. Applicable locks can still add a required address when sending. |

Use the [same mailbox occurrences](0014-send-time-rehearsal.md#one-entry-per-smtp-mailbox) for all three.
Only a full rehearsal can supply both prepared content and delivery instructions to finalization. A preview or
[relay check](0020-dedicated-smtp-connection-diagnostics.md#checking-recipients-before-upload) confers no approval
on a subsequent submission. Applications that need consistent destinations must configure each possible route accordingly.

### Persisting the envelope independently of the content

Accepted on 14 December 2026. A store can keep the EML and delivery fields separately. An application that reconstructed the public fields by hand could turn a mandatory delivery notification into a best-effort request. An SMTP server without DSN support could then accept a message the original Mailer required it to refuse.

Expose the same immutable `SmtpDeliveryEnvelope` on a rehearsal and on an exact Email. A composed draft has no resolved envelope until a Mailer prepares it. A rehearsal captures one immutable envelope and returns that same snapshot on every inspection. Read typed recipients through `getDeliveryEnvelope().getRecipients()`. Keep the address-only list and explicit sender available separately. Each recipient entry contains its transport address and notification choices. Display names, header roles and certificates stay with the message. Keep the explicit sender, shared SMTP options and the requirement to honor the notification request together. An application can serialize the snapshot or use its builder to reconstruct its own saved fields.

The exact Email builder replaces the complete envelope in one operation after checking all its addresses. The Integration Toolbox's exact preparer and worker restore through that same builder. The submitting Mailer's locks still apply. The provider SPI can omit per-occurrence data when everyone inherits the shared request, so that transport representation cannot serve as the complete delivery list in storage. The application owns the storage format, the association with the correct EML and authorization to use those destinations.

**Accepted 29 December 2026, implemented for 10.0.0.** Apply [the delivery group rule](0014-send-time-rehearsal.md#resolving-a-group-for-delivery)
when building or restoring a snapshot. A two-member group followed by a comment must reach the exact
builder as two mailboxes in order, even when the same mailbox also appears separately. Otherwise a
queue worker could reject an envelope that rehearsal counted as ready. Keep each occurrence's notification
choice and the exact builder's strict single-mailbox validation. The EML stays unchanged.

### Preserve the type of a destination (15 December 2026)

A Jakarta Mail news destination can have the same spelling as an SMTP mailbox. Keep the address-only preview readable, but refuse to construct an SMTP envelope or finalize from a mixed transport list. Remember that distinction across serialization. Use the actual explicit receivers when supplied. A Newsgroups header in the content then has no effect on SMTP delivery.

### Mandatory archive copies and protected content

An address set by `simplejavamail.locked.defaults.bcc.address` belongs in the delivery envelope. For a composed message, omit that mailbox from Bcc headers before signing or encryption, including when a caller also supplied the same Bcc address. Preserve each effective occurrence and its notification preferences. Validation and encryption still see the governed recipients and their certificates. A separate delivery list continues to determine the recipients, with any missing mandatory archive addresses added.

A visible To or Cc can satisfy one required copy. If an edit removes that address, restore the missing copy privately before validation and protection. Keep separately selected copies from an override, the draft and defaults in selection order, including different notification preferences for the same address. Reapplying a lock must not add another copy when an existing occurrence already satisfies it.

Match private mailboxes consistently during template selection, envelope completion, header omission
and restoration. Ignore surrounding whitespace and the case of the domain. Preserve the local part,
each deliberately supplied occurrence and its notification choice.

Use one ordered list of required occurrences for envelope completion and for a later copy. If the worker repeats an archive requirement, the matching carried occurrence retains its notification preference. If the worker requires two copies, match the carried copy to its own Bcc first. A second occurrence can then supply its own preference in delivery order. After protection, restore private recipients at their Bcc positions while keeping the final MIME recipients.

Use the same omission and restoration when resolving recipients for a [preview](0014-send-time-rehearsal.md)
or a sending limit. Passing a private copy through a temporary Bcc header can change its
address before the library matches it to its original notification choice.

Other Bcc addresses still produce a Bcc header and prevent finalization. A separately locked Bcc display name remains a content requirement that the exact send cannot honor. Never edit a signed result or an existing exact EML to satisfy these rules. [Factory-scoped locks](0025-factory-scoped-locked-configuration.md)

An untouched editable copy and an internal copy made to stage attachments, images or a forward carry the same immutable restrictions. Keep a copied archive address hidden until the caller explicitly replaces the Bcc list or clears the recipients. Keep the mandatory notification flag while a shared request exists. Removing that request on an editable copy clears the copied requirement. An exact builder requires explicit envelope replacement to drop it. Every subsequent Mailer still applies its own locks. [Copying](0036-structural-message-snapshots-and-borrowed-content.md#explicit-edits-after-copying-accepted-1-november-2026)

The library's own full rehearsal owns the final size check. An older snapshot without a recorded size policy can be used at its original size. If finishing the last line would add bytes, the application must rehearse again.

### Reusing an approved Email as a template (15 December 2026)

A billing application can materialize a Mailer's defaults and use that Email as a template on another Mailer. If the template supplies a mandatory delivery notification request, keep it mandatory. If it contributes a private archive mailbox, keep that mailbox out of Bcc headers. Otherwise the worker could send without required DSN support or expose an archive address when exporting the invoice.

Use the [selected configuration source](0039-explicit-configuration-resolution.md) for the shared request and [each selected Bcc occurrence](0037-repeatable-email-completion.md#locked-configuration-remains-binding) for the archive addresses. A suppressed field, a displaced request or a skipped duplicate contributes no restriction. An approved message submitted as the draft retains its own restrictions through completion. Locks on the sending route still apply independently.

For example, the submitted Bcc group already includes Finance and the auditor. An approved template lists them separately because its original Mailer required a private copy for Finance. [Match the group members individually](0037-repeatable-email-completion.md#match-complete-recipients-and-conservatively-identify-resources). If both match, the draft supplies both recipients. Redirecting that draft to a test mailbox sends only to that mailbox unless the draft or sending route independently requires an archive copy.

If another Mailer applies a locked Bcc display name to an approved archive recipient, update the recipient carried by its private delivery requirement too. A later Mailer can then select that completed Email as a template without exposing the archive address in the Bcc header or losing it from an explicit delivery list. Keep the address and notification preference of each required occurrence.

For example, a billing service can redirect a draft to a test mailbox with `withOverrideReceivers(...)`. If its completed template contributes an archive address, the delivery list includes the test mailbox and the archive. Keep the archive's own notification preference when adding it. A different occurrence of the same address in the draft can have a different preference. Each explicit occurrence satisfies one required occurrence of the same mailbox. Keep the supplied order and preferences, then append any remaining required occurrences. The Mailer resolves this list during preparation so validation, rate limiting, rehearsal and submission agree.

A custom sender can read `Email.isDeliveryStatusNotificationRequired()` on both exact and composed messages. A draft can carry this requirement even before it has a resolved delivery envelope. The callback must honor a mandatory request or reject the handoff. The sending factory still rejects `CustomMailer` when its own active locks require a transport it controls.

## Alternatives considered

- **Store the draft and prepare it later.** This remains useful for jobs that should apply current templates and signing settings. It cannot reproduce a version already inspected.
- **Return EML and infer delivery from the headers.** That would silently redirect mail sent through envelope overrides. Applications storing EML separately must also retain the envelope they need.
- **Introduce a queue-specific message or a second sending API.** Every sender already accepts an exact Email. A new type would require another conversion before using a worker, reservation or open connection.

## Consequences

Archive bytes from the finalized Email. They can be two bytes longer than the original preview. The exact message can outlive borrowed attachment sources and does not carry the draft's signing configuration. Finalization and storage both consume memory for the rendered content.

Rehearsal uses the Mailer the application selects. It does not choose or pin a later [cluster or failover destination](0029-smtp-submission-failover.md). Exact sends bypass ordinary templates and signing. The application must approve the content for all eligible destinations, and the submitting Mailer's [locks](0025-factory-scoped-locked-configuration.md), size and provider checks still apply. The [queue owner](0044-durable-mail-queue-handoff.md) handles persistence, acknowledgement and recovery.
