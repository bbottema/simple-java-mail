# ADR 0013: Keep finalized EML authoritative within the ordinary Email API

- Status: Accepted; retrospective record of implemented behavior
- Decision recorded: 2026-09-16; not the original introduction date
- Explicit-completion boundary clarified: 2026-10-21
- Applies to: Unreleased 10.0.0 exact EML construction, conversion and submission
- Implementation baseline: `codex/10.0.0` at `a4eda9e6`; pending ENVID additions are separate
- Related decisions: [ADR 0002: Governance](0002-email-defaults-and-overrides.md), [ADR 0011: Submission outcomes](0011-transport-neutral-submission-outcomes.md), [ADR 0014: Rehearsal](0014-send-time-rehearsal.md)

## Retained original forwarding and interpreted output (accepted 10 November 2026)

Under [#961](https://github.com/bbottema/simple-java-mail/issues/961), complete captured raw input can be retained on an ordinary
interpreted Email through `getInspection().getOriginalMessage()`. `forwardingOriginal(Email)` attaches those actual EML/MSG bytes in a
new outer message. It is not an exact relay and cannot silently reconstruct an unavailable original. `forwarding(Email)` instead renders
the current represented fields and usable resources, including edits and successful incoming decryption. Reading a materialized child
does not change its attachment payload. A private inner subject must not leak into the new outer subject.

Preserving a child's original file does not restore an enclosing parent's encryption. If that original was extracted from confidential
parent content, the new original-forwarding helper carries the appropriate outgoing protection requirement. A child's own body encryption
does not cover ancestor-private outer headers, and a signature provides no confidentiality. Use outgoing encryption or the existing
conversion-local permission for a deliberate one-export handoff; actual original bytes/format remain authoritative. Generated carrier
metadata stays neutral when confidential, independently of the unchanged historical metadata exposed by the original getter. An intact
root encrypted original remains a distinct case when the new outer message repeats no confidential values.

Exact Email continues using its authoritative EML source and separately chosen envelope. The richer case-insensitive parsed-header and
shared protection inspection views do not activate reconstructed header filtering, helper requirements or a historical Problems send gate
for exact relay. Incoming family/field facts now use the shared `getInspection()` entry point; the older flattened getters described in
this record's historical implementation notes are superseded. Incoming inspection remains passive and supplies no implicit outgoing credentials. The output requirement described in
[ADR 0008](0008-minimal-mime-structures-and-protection-order.md#confidential-content-at-final-output-accepted-10-november-2026) belongs
to new helpers that automatically reuse confidential material, not every parsed/copied Email or authoritative exact source.

## Context

Parsing an EML file into a composed Email and sending it again is a reconstruction. Simple Java Mail selects an appropriate MIME structure and can generate new boundaries, dates and identifiers. This is useful for editing but cannot preserve an archived or externally signed message. An upstream DKIM or S/MIME signature may fail even when the reconstructed mail looks equivalent.

Callers with finalized RFC 822 bytes still need the Mailer's pooling, proxying, batching, observers and submission receipts. They also need an SMTP envelope independent of visible headers: Bcc recipients may be absent from the message, and relay destinations can intentionally differ from To/Cc.

## Decision

Keep `Email` as the public message type. `startingFromExactEml(...)` returns a constrained `ExactEmailBuilder` that accepts explicit envelope recipients, an optional envelope sender and supported envelope delivery options. It does not expose ordinary composition methods. The resulting Email works through the existing sending and rehearsal APIs.

Make the input bytes the sole authority for MIME content. The parsed Email getters are an inspection view; they are not the recipe used to reconstruct the message. Internally, `InternalEmail` owns an `EmailSource`: composed sources apply governance and render MIME, while `ExactEmlSource` returns a `FinalizedMimeMessage` from copied bytes and declares `PRESERVE_ALL_BYTES`. Keep this distinction at the source boundary rather than scattering exact/composed checks through every send mode.

[ADR 0035](0035-tolerant-reading-and-strict-production.md) permits recovery in that inspection view without changing authoritative bytes.
Tolerant reading does not relax this explicit submission mode's validation, content-preservation or transport-safety requirements.

[ADR 0041](0041-email-source-inspection-and-problems.md) adds enumerable source evidence, selectively retained original content and root
processing observations to that inspection view. Their getters/copying do not alter authoritative EML bytes, trigger another interpretation
or retroactively replace a problem's original input identity. The optional non-Email artifact-result API does not relax exact-byte ownership.

The [10 November complete-input amendment](0041-email-source-inspection-and-problems.md#complete-original-input-and-selected-value-inspection-accepted-10-november-2026)
extends that earlier selective-retention decision: fully acquired actual raw EML/MSG is retained automatically, without inventing file
originals for MIME/native reader objects or promoting incomplete prefixes. Its shared inspection entry point supersedes the old flattened
protection getter names in this record's historical notes.

Exact submission bypasses Email defaults/overrides, composed-message validation, embedded-resource resolution and outgoing DKIM/S/MIME/OpenPGP transformations. Content that is already final must not silently acquire headers, signatures or encryption. Envelope invariants and the configured maximum byte size still apply. Copying an exact Email through the ordinary composition builder intentionally creates a composed source and relinquishes the preservation contract.

That copy also makes no promise that signatures already applied to the source remain valid; copying does not automatically strip or re-sign them.
Use the original exact Email for unchanged resubmission. When constructing a different envelope, start the existing exact builder from the
application's authoritative finalized input and supply its envelope explicitly. This clarifies the existing boundary without adding a copy mode
or requiring a new public message type.

Explicitly calling `EmailGovernance.produceEmailApplyingDefaultsAndOverrides(exactEmail)` likewise creates a new composed Email from the
parsed view, using ordinary defaults, overrides, suppression and applicable locks. The supplied exact Email remains unchanged; the composed
result does not guarantee the original EML bytes or the validity of existing signatures. This boundary was clarified on 21 October 2026:
requesting composition is distinct from sending, rehearsing or exporting the original exact Email through its authoritative-byte source path.

[ADR 0028](0028-per-email-recipient-rejection-handling.md) records the explicit recipient-rejection choice on ExactEmailBuilder under #754.
It is envelope metadata only: ordinary templates remain bypassed, compatible factory locks still apply, and authoritative bytes are unchanged.

Require explicit envelope recipients; do not infer them from parsed To/Cc/Bcc. Each configured value is one mailbox, repeated calls append and duplicate occurrences remain. The optional explicit sender is an envelope choice, not a request to rewrite From. When omitted, the provider derives its default; omission is not a separate guarantee of an SMTP null reverse path.

## Automatic incoming protection inspection (accepted 1 November 2026)

Building an exact Email automatically populates its existing S/MIME and OpenPGP inspection getters. Reuse the feature-owned incoming
inspection, retaining precise outcomes it establishes, including valid or invalid signatures, missing keys and actual failures. A recognizable
outer declaration can establish a signed or encrypted mode, while unestablished verification or decryption remains UNKNOWN. Missing optional
modules do not by themselves prevent exact relay; the existing header-only recognition supplies truthful unavailable results. The clarification
targets unreleased 10.0.0 under [#713](https://github.com/bbottema/simple-java-mail/issues/713).

A PKCS7 application envelope with a missing or unsupported `smime-type` does not establish its signed/encrypted kind. If available processing
only applies a legacy header/default guess without opening or verifying its structure, exact inspection retains UNKNOWN mode, verification and
decryption rather than promoting assumed signing or a missing decryption key into established facts. Keep the original parameters and bytes.

No receive-key input, inspection switch or new public result is added. Exact construction supplies no incoming keys and must not borrow a
factory's outgoing signing material. A self-contained S/MIME signature may be verifiable from its embedded certificate; this does not establish
signer ownership or application trust. Callers use ordinary conversion to choose receive keys or obtain an editable, opened content view.

Keep inspection separate from applying its readable-content output. Exact Email retains its existing raw parsed body, headers and attachments;
the original EML remains its sole export, rehearsal and send authority. Do not apply ordinary conversion's attachment decryption, nested Email
construction, automatic image resolution, templates or outgoing protection. Required MIME/content failures and unrelated programming failures
retain their error boundaries. Clearly plain input is identified without loading optional protection handlers or making another full source copy.

Inspection runs during build, rather than during the constructor's existing delivery-report parsing or later getter reads. Repeated builds
produce their own snapshots; original-byte ownership, caller-stream ownership, canonical exact-input validation, copying and supported
serialization retain their established contracts.
Java graph restoration still requires the producer's result classes and modules; keep the original EML when relay must remain independent of
optional inspection modules.

When a signed exact envelope is uninspected because its optional module is absent, its inner encryption remains UNKNOWN rather than being
declared absent. When available S/MIME inspection verifies an outer signature but exposes clearly declared, unopened inner PKCS7 ciphertext,
the feature-owned exact-inspection hook reports SIGNED_ENCRYPTED and combines the inner UNKNOWN facts with established outer results using
the existing conservative ordering. Thus an outer VALID result does not prove all represented signatures valid, while INVALID or ERROR remains
more severe than UNKNOWN. Decryption remains UNKNOWN and the original outer bytes and signer metadata are retained. This adds no recursive
decryption, key selection or broader ordinary-import processing; [ADR 0008](0008-minimal-mime-structures-and-protection-order.md) owns the
protection interpretation and aggregation rules.

## Recorded rationale and evidence

- [#460](https://github.com/bbottema/simple-java-mail/issues/460), 2023, reports upstream DKIM failure after EML reconstruction changes MIME boundaries. The [maintainer's architectural explanation](https://github.com/bbottema/simple-java-mail/issues/460#issuecomment-1532548653) distinguishes composing suitable MIME from relaying an original message and proposes a separate relay entry point. This is the direct historical predecessor, not a claim that the eventual API used that proposed method name.
- [#706](https://github.com/bbottema/simple-java-mail/issues/706) records exact-byte preservation through `FinalizedMimeMessage` for detached S/MIME verification. It establishes the reusable byte-preservation foundation, rather than a general sending API.
- [#713](https://github.com/bbottema/simple-java-mail/issues/713) records the transport reuse, explicit-envelope and no-reconstruction requirements. It explicitly requires clear failure when a provider cannot preserve bytes and identifies raw byte length as the appropriate size boundary.
- [Commit `77002b8e`](https://github.com/bbottema/simple-java-mail/commit/77002b8e3de0532c2b5698bfa4d206a1bc94b8d9), 2026-08-27, implements the feature. The [implementation comment](https://github.com/bbottema/simple-java-mail/issues/713#issuecomment-5440994893) settles the public shape: Email remains canonical, getters expose the parsed message, and copied EML bytes remain authoritative through the existing APIs.

The source-strategy rationale is an architectural interpretation of the checked-in [EmailSource](../../modules/simple-java-mail/src/main/java/org/simplejavamail/email/internal/EmailSource.java), [ExactEmlSource](../../modules/simple-java-mail/src/main/java/org/simplejavamail/email/internal/ExactEmlSource.java) and [ComposedEmailSource](../../modules/simple-java-mail/src/main/java/org/simplejavamail/email/internal/ComposedEmailSource.java). No separate historical discussion was found that explicitly compares this implementation pattern with every alternative below.

## Input and transport boundaries

[Finalizing a full rehearsal for a queue](0046-finalizing-mail-for-queued-submission.md) is a separate creation path. It can finish the last line of a composed message before establishing exact content and rejects unsafe outbound headers. The direct exact builder still requires complete input and preserves every supplied header.

Envelope choices can be cleared without rewriting authoritative content. Clearing recipients requires a new explicit envelope before building;
clearing the sender restores the existing provider fallback, not an empty SMTP reverse path. Structural ownership follows
[ADR 0036](0036-structural-message-snapshots-and-borrowed-content.md).

Copy byte-array input. Consume InputStream input immediately but leave that caller-owned stream open. Require nonempty input, canonical CRLF line endings, a terminating CRLF and successful Jakarta Mail parsing. These are preservation and usability checks, not a promise of exhaustive RFC validation. Do not require a visible From, recipient, Date, Subject, body or Message-ID, and never synthesize a missing Message-ID.

The generated CLI exposes the byte-array construction overload; its existing converter reads the argument from a file. It does not expose the caller-owned InputStream overload. Existing third-party adapters default to `NORMAL` content support until they opt in to stronger requirements; the deprecated boolean `PreparedMail` API remains a compatibility shim.

Declare preservation capability explicitly through `PreparedMail`/`ContentRequirement`. The bundled Angus adapter supports exact messages by suppressing save/rewrite behavior, disabling 8-bit rewriting and delegating serialization to the authoritative message. Exact serialization includes headers normally excluded by the provider, including Bcc and Content-Length. An adapter that has not opted into the required preservation capability must fail before submission; do not quietly downgrade to generic transport sending.

This ADR chooses the source authority and public API boundary. The provider adapter and protected-content boundary applies more broadly than exact EML. A compatibility rejection does not itself damage a pooled connection, so the normal transport runner can release that healthy lease for a subsequent compatible message. A CustomMailer receives the same Email and finalized MimeMessage and owns preservation after that delegation boundary.

## Alternatives and consequences

These comparisons are retrospective analysis; the relay-MimeMessage proposal and reconstruction problem are explicitly recorded in the historical discussion.

- **Parse and rebuild Email while preserving selected headers or boundaries:** cannot establish full preservation because other headers, encodings, ordering, dates or protected bytes can change. A parsed view is useful, but cannot replace the authoritative source.
- **Introduce another public sendable message type and duplicate send overloads:** separates the concepts clearly but expands every execution, batch, observer and custom-mailer surface. A constrained construction mode plus internal source strategy preserves the ordinary Email pipeline.
- **Accept a mutable MimeMessage as the sole public authority:** would require new ownership and mutation rules across asynchronous and pooled calls. Copied bytes give a stable source and defensive ownership.
- **Infer recipients from headers:** cannot represent hidden recipients or deliberate relay routing reliably. Explicit envelope data makes that choice reviewable.
- **Normalize line endings or strip Bcc automatically:** would be convenient but contradict exact submission. Reject unusable input and leave preparation of a safe outbound representation to the caller.

The caller gains byte-preserving submission but assumes responsibility for the already-final outbound content. Existing Bcc/Resent-Bcc, content metadata and signatures are preserved even when their presence is undesirable. Automatic exact preparation does not apply a Mailer's ordinary content templates. The API stores copied EML in memory; it is not a streaming spool or durable queue.

## Implementation limits and verification landmarks

[ADR 0030](0030-safe-bounded-mail-send-retries.md) records the retry extension implemented under #756. Replay retains the same
prepared bytes, envelope requirements and provider options, not reconstruct exact EML or regenerate protected content. Its private
snapshot ownership does not turn this API into a durable spool.

[ADR 0025](0025-factory-scoped-locked-configuration.md) adds an explicit exception to the ordinary governance bypass: factory locks are still
checked. Compatible envelope requirements and matching readable headers preserve the authoritative byte array. Content or signing requirements
that cannot be established without rewriting are rejected, not silently ignored. Operational settings under `defaults.*` do not become content locks.

[ExactEmailBuilderImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/converter/internal/ExactEmailBuilderImpl.java), [ExactEmlValidator](../../modules/simple-java-mail/src/main/java/org/simplejavamail/email/internal/ExactEmlValidator.java) and [AngusMailTransportAdapter](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusMailTransportAdapter.java) implement these boundaries. Rehearsal retains the original bytes in both modes; full rehearsal additionally checks their raw size. The CLI's byte-array argument uses its existing file converter, rather than introducing a second submission engine.

Pending ENVID work in the working tree extends envelope metadata. It does not authorize MIME mutation or ordinary template application during exact preparation. This record does not claim broader DSN recipient support, automatic delivery correlation or support from adapters that have not opted into preservation.

Existing regression landmarks are [ExactEmailBuilderTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/email/internal/ExactEmailBuilderTest.java) and [ExactEmailSendingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/ExactEmailSendingTest.java). The documentation pass verified the implementation paths and historical references without rerunning Java tests.
