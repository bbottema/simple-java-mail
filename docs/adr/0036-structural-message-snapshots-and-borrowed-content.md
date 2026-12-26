# ADR 0036: Own message metadata while borrowing external content resources

- Status: Accepted
- Decision date: 2026-10-18
- Target: 10.0.0
- Attachment access revision: Accepted 21 October 2026; implemented and reviewed for unreleased 10.0.0 under [#821](https://github.com/bbottema/simple-java-mail/issues/821).

## Selected values, originals and helper requirements (accepted 10 November 2026)

The received-Email continuation of [#961](https://github.com/bbottema/simple-java-mail/issues/961) supersedes legacy retained-inner
merging with [logical selection](0040-retained-protected-content-merging.md#one-logical-readable-email-accepted-10-november-2026).
An unchanged copy preserves selected field/resource associations, immutable observations, complete captured originals and Problems.
An explicit replacement, even with equal content, becomes caller-supplied with unknown incoming protection. Clearing removes the current
association, not historical input. Resource occurrence edits must not match by filename, equality/hash or payload reads. Preserve the
existing selective represented-content equality purpose without comparing entire evidence graphs or reading content to compare evidence.

Completion retains the submitted draft's source/Problems/original history and unchanged selected associations too. Defaults/overrides
replacements become caller-supplied with unknown incoming protection; templates cannot donate history or consent. This explicitly
supersedes the blanket history-reset statements in this record's earlier completion clarification. Retained input verification never
attests to newly generated MIME. The [dated completion amendment](0037-repeatable-email-completion.md#preserve-helper-requirements-without-inheriting-consent-accepted-10-november-2026)
keeps historical evidence separate from outgoing policy and typed source-result projection.

Complete captured originals share safely owned storage across copies; distinct decoded representations can need distinct storage.
Supported snapshots preserve these core-owned facts and already materialized child views without parser/provider/ancestor references.
Missing facts in older snapshots remain uncaptured/unknown. Source getters do not freeze borrowed resources, and ordinary later reads keep
their existing failure/stream ownership. A parsed child can be edited independently; the parent payload changes only by explicit replacement.

Helper-derived confidentiality requirements and draft consent are separate internal draft state. Ordinary copies/snapshots preserve them.
Replacing text or resetting incoming facts cannot waive a requirement; explicitly clearing a reused component removes that contribution,
and clearing all such components can remove the derived requirement. A remaining HTML quote or confidential header still counts. A new
reply/forward operation makes its own safe-default/options decision rather than inheriting unrelated earlier consent. Conversion-local
permission affects only its conversion object and never the source draft or its later send.

### Selective equality with readable headers (clarified 10 November 2026)

The richer header read view does not add a second comparison of typed fields. Compare authored addresses, Message-ID, sent date and
notification choices through their existing typed comparands. In particular, visible and Reply-To recipient occurrence matching remains
order-insensitive even though the readable To/Cc/Bcc/Reply-To field strings preserve order. Additional semantic/authored headers, including
threading, and custom header values remain comparable with their per-name occurrence order; compare names case-insensitively.

MIME structure and received delivery/authentication history are not additional header comparands. This deliberately removes raw
Return-Path/authentication/obsolete-signature distinctions that could participate through the former additional-header map; the represented
Bounce-To value still participates normally. Unknown or malformed typed source text remains readable without adding a second raw-value
comparand. Standalone `name`, `filename` and `size` custom fields are not MIME producer headers and remain ordinary comparable choices.

The removed flattened incoming S/MIME/OpenPGP details are not replaced with comparison of their new inspection graphs or retained originals.
These are explicit target consequences of the coherent received-Email model, rather than a new general content or sending-equivalence
comparison. Outgoing signing/encryption choices and the established metadata-only resource/occurrence rules retain their comparands.
Core and reconstructed output share one finite header-role classification; output still applies its own explicit-authoring/typed-emission
rules. The historical parser recovery/exclusion classification remains a separate read concern.

### Parser-opened content streams (accepted 22 October 2026)

Eager MIME attachment extraction and calendar-stream interpretation own each stream they acquire while producing the converted value. Close those streams on success and failure. The later [best-effort recovery decision in ADR 0041](0041-email-source-inspection-and-problems.md#best-effort-recovery-and-outgoing-content) distinguishes recovered component observations from failures that still throw; conversion exceptions preserve original causes and suppressed close failures. A close failure after a complete read does not discard the acquired content. Borrowing the DataSource does not transfer ownership of a separately acquired stream to the application. Lazy extraction and caller-supplied top-level EML streams retain their existing contracts. [#828](https://github.com/bbottema/simple-java-mail/issues/828) tracks the original ownership decision; #961 owns the later recovery contract.

Calendar charset resolution happens before acquiring a content stream, so an unsupported or illegal charset cannot leave a stream outside the
reader's cleanup scope. Charset defaults remain unchanged; known interpretation failures follow ADR 0041's later recovery contract. Successful reads and I/O
failures retain their existing stream ownership; conversion exceptions retain original causes and suppressed close failures. Neither the DataSource nor a caller-supplied EML
stream becomes parser-owned. This clarification was accepted on 28 October 2026 under
[#883](https://github.com/bbottema/simple-java-mail/issues/883) for unreleased 10.0.0.

### Parser-acquired text body streams (accepted 2 November 2026)

Plain-text and HTML stream interpretation owns every body stream returned to the parser, just as calendar interpretation owns its acquired
stream. Include charset resolution within that stream's cleanup scope, so an unsupported declaration cannot leak a stream already opened by
the provider. Close on success and failure, preserve the original failure with suppressed close causes, and report a lone close failure after
a successful read. Already-decoded Strings acquire no new charset validation.

Neither the borrowed DataSource nor an application-supplied top-level EML stream becomes parser-owned. Attachment lazy/eager boundaries and
exact/protected source-byte ownership remain unchanged. [ADR 0035](0035-tolerant-reading-and-strict-production.md#stream-valued-plain-text-and-html-bodies-accepted-2-november-2026)
owns text interpretation; [#959](https://github.com/bbottema/simple-java-mail/issues/959) tracks this correction for 10.0.0.

## Context and decision drivers

Applications reuse builders, Email templates and even the same Email for concurrent sends. Changing a builder must not change an already built
message's recipients, headers or envelope. An unmodifiable wrapper around somebody else's list is insufficient: that owner can still change it.

Attachment content has a different boundary. Reading application-owned DataSources during construction would introduce I/O, allocation and new
failure timing. Structural immutability must not imply that arbitrary external content has been frozen. Exact EML and retry preparation already
provide stronger, deliberately separate byte-snapshot contracts.

## Preencoded reply snapshots (accepted 2 November 2026)

Readable reply preparation retains explicitly preencoded selected resources in owned snapshots with their matching bytes and preencoded markers. Ordinary resources retain ordinary snapshot/encoding semantics. This preserves decoded content without another output-encoding pass changing preencoded binary payloads. Close acquired streams, preserve source metadata/borrowed identities and leave unrelated resources unread. This completes unreleased #950. ADR 0007 separately owns safe pre-signature binary encoding without changing decoded bytes (#704); optional naming recovery remains metadata-only under ADR 0035 (#953).

## Decision

### Explicit edits after copying (accepted 1 November 2026)

The [queue finalization decision](0046-finalizing-mail-for-queued-submission.md#mandatory-archive-copies-and-protected-content) extends this rule to envelope-only archive addresses and mandatory delivery notifications. Staging content for conversion preserves both restrictions through the same copy path.

Copying supplies a new builder's starting values; subsequent builder operations are authoritative. Retained signed-content history must not
replace an explicit body or encoding choice, resurrect a cleared field/resource, or append old resources after the caller replaces the list.
An untouched copy retains the represented content, metadata, intentional resource occurrences and borrowed identities. Repeated copying must
not duplicate nested resources or read their content. Preserve original protection facts and bytes as history, without implying that edited
content retains an original signature's validity. Exact Email copying still starts ordinary composition, and template governance remains a
separate operation. This supersedes historical merge bookkeeping wherever it would override explicit edits, while preserving ordinary import
merge behavior. The maintainer approved this rule as follow-up work under [#786](https://github.com/bbottema/simple-java-mail/issues/786).

A copied separate view can explicitly opt into merging through the existing merge-reset operation. Integrate the retained inner content once
at that call so subsequent builder edits lead. Repeating the reset does not re-add represented resources, and disabling merging after content
has been materialized does not strip that visible content. Ordinary clear/replacement operations own those edits. Keep existing import-builder
merge timing separate from this editable-copy boundary.

### S/MIME header identity (clarified 26 October 2026)

When a retained signed-content Email is merged into its outer Email, compare header names case-insensitively. Preserve the established
exact-name precedence for every spelling: the inner header's complete value list replaces the outer list, while unrelated headers remain.
Keep the first display spelling and detach the merged metadata without modifying either source. Body and attachment merging retain their
existing import rules. Disabling the import merge preserves the separate views; copying and serialization preserve the resulting snapshot,
with later builder edits governed by the explicit-edit rule above.

This applies while the outer and inner sources are still distinguishable. Do not reinterpret older flat maps when restoring them; ordinary
template resolution retains the previous last-matching-entry fallback described by [ADR 0002](0002-email-defaults-and-overrides.md).
The merge does not establish signature validity or rewrite authoritative exact EML bytes. [#867](https://github.com/bbottema/simple-java-mail/issues/867)
tracks this repair alongside shared configuration resolution.

[ADR 0040](0040-retained-protected-content-merging.md) consolidates merge field ownership and import/copy transitions while retaining these snapshot, later-edit, header and resource-ownership rules.

The accepted ADR 0039 extension makes this ordering structural: capture keyed outer/inner declarations, resolve each logical header name,
then detach the selected lists into the message snapshot. Keep the source and eligibility facts until resolution; copying and serialization
preserve the resulting value without inventing lost provenance in older flat snapshots.

### Copy the structure the message owns

Email and recipient-group values own detached collection structures, including ordered recipient occurrences, attachment metadata, suppression
sets and both the header map and its value collections. Preserve ordering, duplicates and currently accepted values. Built values expose
unmodifiable owned collections; builder collection getters return detached copies that callers may modify without changing the builder.
Existing convenience getters that already return detached lists need not become unmodifiable.

[ADR 0037](0037-repeatable-email-completion.md) separately governs additive template merging: preserve supplied occurrences while avoiding
new equivalent template additions during repeated completion. It does not change local builder additions, structural copying, public
resource/Email equality or the borrowed-content boundary below.

As clarified on 21 October 2026, ordinary copying and supported serialization retain historical input facts: original protection results
and bytes, received delivery reports, decrypted-attachment inspection lists and retained S/MIME signed-content views. Merge bookkeeping is
internal and must not override subsequent builder edits under the accepted rule above.
Defaults/overrides completion instead resolves outgoing content and configuration under [ADR 0002](0002-email-defaults-and-overrides.md).
It is not a history-preserving copy operation. Content already represented in ordinary body, header and resource fields remains outgoing
content, and this boundary does not change equality, import interpretation, byte ownership or the supported serialized form.

[ADR 0041](0041-email-source-inspection-and-problems.md) applies the same boundary to source metadata and root processing observations.
Ordinary copies/serialization keep immutable origins and original header occurrences without another read, reclassification or accumulation.
They share selectively retained original content too; a source element does not borrow a live DataSource/parser callback or an ancestral Email.
Changing a copy's Message-ID or supplying replacement normal content never rewrites captured sources or Problems. Source getters only read
captured data, while whole-Email serialization keeps its separate normal-resource capture rule. Output completion starts its own history.

That final completion-reset statement is historical and superseded by the
[10 November amendment](#selected-values-originals-and-helper-requirements-accepted-10-november-2026): submitted history and unchanged
current associations now survive completion, while template replacements acquire caller-supplied/unknown current facts. The source graph
and its current protection observations are core-owned; whole-Email optional-module portability remains a separate boundary.

Optional import limits in [ADR 0042](0042-optional-import-limits.md) preserve this ownership boundary. An import can retain its acquired
prefix as incomplete evidence when a configured bound stops reading; no partial attachment becomes complete normal content. Its allowance
does not follow the resulting Email into later borrowed-resource reads, copying or outgoing preparation.

For an Outlook MSG containing a decrypted detached S/MIME signature, the retained generated EML owns the signed MIME entity and its signature material under
[ADR 0008](0008-minimal-mime-structures-and-protection-order.md#retained-detached-signed-content-after-decryption-accepted-29-october-2026).
Ordinary copying and serialization retain those bytes independently of the readable-content merge choice. A generated MSG-derived EML
does not become an exact original EML source. This restoration is tracked under [#918](https://github.com/bbottema/simple-java-mail/issues/918).

Recipient occurrences also matter when comparing Emails: equality must account for repeated entries and remain symmetric. Preserve the
established order-insensitive recipient comparison while distinguishing different occurrence counts; structural copying does not redefine that order rule.

The same occurrence rule applies to attachment and embedded-image lists: one attachment is not equal to two copies of it. Keep their existing
order-insensitive, metadata-based comparison without reading borrowed content. Equality also includes DKIM configuration, consistently with
the other message-signing configurations; an unsigned message is not equivalent to one configured for signing.
These are selected comparison rules under the [equality idiom below](#email-equality-idiom-clarified-28-october-2026), rather than a requirement
to compare every field that structural copying preserves.

Copying an Email preserves its delivery-recipient override independently from its visible recipients. Keep ordered occurrences and per-recipient
metadata, so a copy used for testing remains directed to the configured test inbox. Copying structure does not consume borrowed attachment content.

Copy mutable values such as dates and supplied byte arrays at the ownership boundary. A library-created byte-array DataSource must not borrow
the caller's original array. Do not expose owned mutable storage. This does not require cloning immutable Recipients or arbitrary certificates.

Deserialization restores these guarantees even when an older snapshot contains mutable collections or aliases elsewhere in its object graph.
Preserve supported field identities and serialization identifiers. Never normalize an internal Email subtype into a plain Email or lose its
authoritative source merely to copy collections.

#### Restored DKIM header exclusions (accepted 1 November 2026)

Restoring a DKIM configuration reestablishes detached, unmodifiable header-exclusion storage, including for released snapshots such as 9.1.8
that retained a mutable Set. An external reference to that old Set in the same serialized graph must not change the restored configuration
or an Email that uses it. Preserve absence separately from an empty Set and retain supplied entries literally, including historical null,
blank, whitespace-bearing or `From` entries. This is an ownership correction, not another signing-policy validation boundary.

Retain the configuration's runtime identity, other signing preferences, serialized field names and serial identifier. Do not replace its
object while restoring it or interpret key material. Existing construction, getters and the later DKIM module's validation keep their meanings.
[#941](https://github.com/bbottema/simple-java-mail/issues/941) tracks this correction for unreleased 10.0.0.

Java serialization retains the OpenPGP signing and encryption configuration of a composed Email, consistently with
the existing S/MIME snapshot contract. The immutable configuration values restore their construction invariants and
detach nested arrays/lists even when another object in the serialized graph refers to their storage. Signing material
includes the secret key ring and passphrase; encryption-only configuration holds recipient public key rings and cipher
preference. Treat snapshots containing signing material as sensitive, regardless of redacted automatic rendering.
Keep Email/InternalEmail serialized identities and the existing format: earlier snapshots remain readable, but omitted
OpenPGP configuration cannot be recovered. Serializing exact protected EML retains authoritative bytes and does not
apply new protection. This adds no persistent requirement marker, mandatory restoration step or general persistence policy.

The [OpenPGP replacement clarification](0031-public-api-and-internal-construction.md#openpgp-recipient-key-replacement-accepted-22-october-2026)
also applies ownership at collection replacement: prepare the complete detached list and nested arrays before changing the
builder. Rejecting missing input preserves the old selection; editing or clearing the builder cannot alter previously built
or restored configurations. Allowing unfinished builder bytes does not weaken immutable construction or deserialization.

### Email equality idiom (clarified 28 October 2026)

Preserve `Email.equals()` as the established, selective comparison of represented message values. It is useful for assertions about
constructed, copied and converted Emails. Its [2016 introduction](https://github.com/bbottema/simple-java-mail/commit/0d56314f2e9fbc712fa673fa5b0a470499dd86d5)
explicitly names JUnit error analysis as its purpose and already compares DataSource metadata without reading content. Later
[HTML newline normalization](https://github.com/bbottema/simple-java-mail/commit/f137f5e2f5b7eb09e3e9f11320990011ac3c04cf) and the
[specific occurrence/signing correction under #794](https://github.com/bbottema/simple-java-mail/issues/794) retain that selective idiom.
They do not establish a general rule that all stored fields must participate.

Keep the existing distinctions: visible, Reply-To and delivery-override recipient lists, and attachment/image lists, ignore order while
counting occurrences; HTML comparison normalizes line endings; attachment comparison uses metadata without opening or comparing its source
bytes. Selected message facts and signing choices participate, while global and per-property template-suppression choices do not.
Runtime types and retained source representations can also distinguish otherwise similar Emails. Structural ownership, copying and
serialization must still preserve data that equality omits.

Complete construction-choice equality and equivalent future sending behavior are different questions. Two otherwise equal drafts can
select different template suppression yet produce the same envelope when their selected Mailer has no relevant defaults, or different
envelopes when it has a default Bcc. Equality receives no selected-Mailer context. Likewise, equal resource metadata does not establish
equal attachment bytes. Do not use this comparison as proof of byte identity, interchangeable send requests or a delivery-deduplication key.

When adding a field, decide whether it belongs to this comparison's purpose and assess compatibility; copying a field is not sufficient
reason to add it to equality. Preserve the existing treatment of template suppression under this clarification. A change to that treatment
would need its own concrete use case and accepted comparison contract. [ADR 0037](0037-repeatable-email-completion.md#match-complete-recipients-and-conservatively-identify-resources)
continues to define resource matching for template completion independently. This clarification documents existing behavior and changes
neither equality/hash-code implementation nor serialization or source ownership.

### Referenced inline-resource metadata (accepted 23 October 2026)

Referenced inline resources retain their parsed `Content-Description` and recognized transfer encoding, consistently with ordinary
attachments. Eager and lazy import expose equivalent metadata, and existing copying, supported serialization and subsequent export carry it.
The imported source supplies decoded content: retain an ordinary output-encoding preference without declaring those bytes pre-encoded.

This clarification does not change content bytes, source-read timing, DataSource ownership, classification, occurrence order, filenames or
Content-IDs. Authoritative exact and protected representations keep their separate byte-preservation boundary. Public construction and
inspection remain the existing `AttachmentResource` API under [ADR 0031](0031-public-api-and-internal-construction.md#attachment-resource-construction).
The correction accepted under [#857](https://github.com/bbottema/simple-java-mail/issues/857) is implemented for unreleased 10.0.0.
[#856](https://github.com/bbottema/simple-java-mail/issues/856) separately owns encoding-comment interpretation.

### Attachment type metadata (accepted 22 October 2026)

An attachment's content-type parameters are metadata, including the character encoding needed to interpret its bytes. Preserve valid
parameters when materializing attachment data or wrapping a borrowed source with a name; choosing eager or lazy extraction does not choose
a different type description. Ordinary rendering retains safe non-naming parameters while applying SJM's selected filename. This changes
neither the content bytes nor ownership of an arbitrary DataSource, and adds no content read during metadata inspection, construction or copying.

[ADR 0035](0035-tolerant-reading-and-strict-production.md#attachment-content-type-parameters-accepted-22-october-2026) owns tolerant parsing,
safe production and malformed-input fallback. Existing copying and serialization carry the retained metadata; exact/protected source bytes
and stronger retry snapshots keep their own boundaries. This clarification is accepted under
[#842](https://github.com/bbottema/simple-java-mail/issues/842) for unreleased 10.0.0; its issue tracks implementation and delivery.

#### Retained S/MIME artifact types (accepted 31 October 2026)

The same metadata rule applies when top-level S/MIME preprocessing materializes a retained protected payload as an attachment. Carry its
complete valid Content-Type, including `smime-type` and extension parameters, rather than reducing it to the base media type. An opaque
signed artifact must still describe `signed-data` when reused independently; its bytes must not become classified as ciphertext merely
because the original owning Email is no longer available. Apply this to standard and legacy S/MIME media types without changing the
selected filename, content bytes, source ownership or existing artifact-retention policy. This clarification is accepted under
[#704](https://github.com/bbottema/simple-java-mail/issues/704) for unreleased 10.0.0.

### Multipart attachment content ownership (accepted 22 October 2026)

Explicitly attached child multipart entities use the existing attachment resource boundary: eager extraction reads and closes its acquired
stream, while lazy extraction retains the named DataSource for later access. Both expose one resource with equivalent type metadata, including
the boundary parameter required to interpret its bytes. Classification and metadata inspection do not traverse or read its children.

Ordinary copying keeps the existing structural/borrowed-content contract; stronger serialization, exact-message and retry snapshots retain their
own byte boundaries. Existing protection inspection may still require source reads before general parsing. This clarification is accepted under
[#849](https://github.com/bbottema/simple-java-mail/issues/849) for unreleased 10.0.0; its issue tracks implementation and delivery.
[ADR 0008](0008-minimal-mime-structures-and-protection-order.md#explicit-child-multipart-attachments-accepted-22-october-2026)
owns root/body interpretation and protection order.

### Nullable custom-header metadata (accepted 22 October 2026)

The existing header map retains actual null values supplied through the public builder, independently from explicit empty Strings.
Structural snapshots, getters, ordinary copying and supported serialization preserve those choices and their existing order/identity rules.
Do not normalize or discard metadata while copying. [ADR 0035](0035-tolerant-reading-and-strict-production.md#present-empty-custom-headers-accepted-22-october-2026)
defines their common present-empty meaning at ordinary validation/rendering boundaries, including imported empty headers. That production
interpretation does not mutate the Email or change exact/protected-byte preservation. The clarification is accepted under
[#848](https://github.com/bbottema/simple-java-mail/issues/848) for unreleased 10.0.0; its issue tracks implementation and delivery.

### Failed automatic-image resolution (accepted 23 October 2026)

An automatic-image resolution pass applies its generated resources and rewritten HTML together after the pass succeeds. If a required
source cannot be resolved, retain the builder's previous HTML and image resources so retrying an unchanged or corrected draft does not
accumulate unused generated images. Preserve explicitly supplied resources and their intentional occurrences.

Keep successful-build behavior, source-resolution order and settings, strict versus optional resolution, validation and lock ordering,
Content-IDs and source ownership. This is not a general promise to roll back every later Email construction failure or undo external I/O;
it does not introduce resource deduplication or change the separate template-completion contract in [ADR 0037](0037-repeatable-email-completion.md).
The decision was accepted under [#858](https://github.com/bbottema/simple-java-mail/issues/858) for unreleased 10.0.0. The correction is
implemented; the issue tracks delivery. Public methods remain unchanged.

### Optional malformed image sources (accepted 7 November 2026)

A malformed HTML image URL is an unresolved source whether or not a valid URL base is configured. The existing required/optional
resolution choice applies consistently: optional resolution retains that source in the HTML, while required resolution rejects the pass
and preserves its prior HTML and image resources. Other resolvable images keep their normal behavior and order.

This concerns source text in the HTML, not a selected configuration base. [ADR 0003](0003-immutable-configuration-snapshots.md#email-image-resolution-validation-accepted-2-november-2026)
still requires that active base to be valid before content access. Containment, locks, source selection, stream ownership and other I/O
failure behavior remain unchanged. [#972](https://github.com/bbottema/simple-java-mail/issues/972) tracks this correction to published 9.3.9
behavior in the dynamic-image feature introduced by #260; it adds no API or configuration setting.

### Interrupted automatic-image reads (accepted 8 November 2026)

An image-resolution interruption leaves the draft's HTML and image resources unchanged, including when an earlier source in the pass
was successfully resolved. Preserve already supplied image occurrences and close every stream acquired by URL/classpath loading.
If reading and closing both fail, retain the first failure with the cleanup failure suppressed; do not let cleanup replace the read
context. A required read failure retains its cause. The cancellation boundary belongs to [ADR 0035](0035-tolerant-reading-and-strict-production.md#automatic-image-interruption-accepted-8-november-2026).
[#973](https://github.com/bbottema/simple-java-mail/issues/973) applies it during ordinary composition and conversion while preserving
source order, containment, locks, borrowed file content and ordinary unresolved-source behavior. It adds no API or setting.

### Quoted automatic-image sources (accepted 27 October 2026)

An automatically resolved image source ends at the same quote that opened its HTML `src` attribute. The other quote is part of the
location: `src="it's.png"` selects `it's.png`, not a prefix file called `it`. Preserve both supported delimiter forms and the existing
named matcher groups, so the rewritten HTML retains its original delimiters around the complete generated Content-ID reference.

This correction keeps source-resolution order, opt-in settings, configured-base containment, required/optional resolution, repeated-source
handling and the failed-pass boundary above. It does not introduce general HTML parsing, entity decoding or a new malformed-HTML recovery
policy. The decision is accepted under [#871](https://github.com/bbottema/simple-java-mail/issues/871) for unreleased 10.0.0; implementation
and delivery are tracked by the issue.

### Actual automatic-image source attributes (accepted 28 October 2026)

Automatic resolution selects a quoted `src` attribute on an image tag. Text such as `src='decoy.png'` inside a preceding
quoted `alt` or other attribute is ordinary attribute content and must not select or rewrite a resource. A `>` inside such a
quoted value does not end the image tag. Preserve all markup outside the selected source and the existing named matcher groups.

This extends the delimiter-only decision above under [#897](https://github.com/bbottema/simple-java-mail/issues/897) for unreleased
10.0.0. Keep opt-in settings, file/classpath/URL resolution order, base containment, repeated-source handling, existing CID references
and failed-pass state unchanged. Entity decoding and a general malformed-HTML recovery policy remain outside this correction;
no new public API, HTML rewriting framework or dependency is introduced.

### Shared HTML attribute interpretation (accepted 1 November 2026)

Automatic image resolution and received CID matching share the existing HTML parser's interpretation of attribute values. Decode HTML
character references once at that boundary: `src="a&amp;b.png"` selects a location named `a&b.png`, while `src="a&amp;amp;b.png"` selects the
literal location `a&amp;b.png`. Keep tracked source spans so automatic embedding replaces only the selected quoted image-source value;
do not serialize a parsed DOM or rewrite unrelated markup. Each consumer retains its existing attribute and resource-selection policy.

This extends the deliberately limited entity-decoding scope of #871 and #897 under [#952](https://github.com/bbottema/simple-java-mail/issues/952).
Preserve resolution opt-ins and file/classpath/URL order, base containment after attribute interpretation, repeated-source behavior,
existing CID references, required/optional failures and the atomic failed-pass boundary. HTML decoding does not add URL percent decoding
to file locations or a second round of interpretation. CSS raw text keeps its own grammar.

The HTML boundary does not normalize stored filenames or Content-IDs. [ADR 0035](0035-tolerant-reading-and-strict-production.md#representation-specific-resource-identities-accepted-1-november-2026)
owns those separate representations. Ordinary copying, replies and conversion retain their resource-selection and eager/lazy ownership
contracts; authoritative exact/protected bytes remain unchanged. No public API, dependency or malformed-HTML recovery policy is added.

### Borrow external content deliberately

Ordinary construction does not read or deep-copy application-owned DataSources, forwarded MimeMessages, certificates or provider objects.
Keep their identity and existing lifetime obligations: applications keep borrowed content available and stable while an operation consumes it.
This does not promise thread safety for mutable borrowed resources.

The `withAttachment(Path)` and `withAttachment(String, Path)` conveniences follow this same boundary. They retain the path and expose
fresh read-only streams through `Files.newInputStream` when consumed; construction and copying do not check existence or read content.
They support non-default filesystems without `Path.toFile()`. The source filename uses Jakarta Activation's existing filename-based MIME
detection, independently of an optional display name. Applications keep the filesystem open and file content stable during consumption;
serialization still captures bytes through the established attachment snapshot mechanism. Missing/unreadable content fails at consumption.

Stronger byte boundaries remain explicit: [exact EML](0013-exact-eml-submission.md) owns copied authoritative input;
[rehearsal](0014-send-time-rehearsal.md) returns its own rendered bytes; [retry preparation](0030-safe-bounded-mail-send-retries.md) freezes the
content of that retry-enabled operation. Metadata copying does not silently perform any of these operations.

A convenience reader owns the streams it opens, even when reading from an application-supplied DataSource. It closes each stream,
including on failure. Direct stream-access methods instead return a caller-owned stream. Neither contract closes the DataSource itself
or eagerly consumes its content during message construction.

### Attachment access and stream ownership

Accepted 21 October 2026: make the exception contract follow the stream-ownership boundary, applying
[ADR 0011's exception idiom](0011-transport-neutral-submission-outcomes.md#exception-idiom-for-owned-operations-and-raw-resources).
The existing mixed behavior exposes unchecked opening failures but checked reading and closing failures from the same convenience call.
Callers should be able to handle the complete operation through one failure contract.

| Public operation | Failure contract | Stream ownership |
| --- | --- | --- |
| `readAllBytes()`, `readAllData()` and `readAllData(Charset)` | Known opening, reading and closing I/O failures use `MailException` with kind `PREPARATION`; these methods declare no checked `IOException`. | SJM opens and closes the stream for the complete read. |
| `openStream() throws IOException` | Opening uses checked `IOException`, and the returned ordinary `InputStream` retains its checked reading/closing contract. | The caller consumes and closes the returned stream. |

Replace `getDataSourceInputStream()` with `openStream()` without a compatibility alias in 10.0.0. The verb communicates acquisition and
potential I/O, while `getDataSource()` remains the borrowed DataSource accessor. Keep the original I/O cause and suppression chain when
normalizing a convenience-read failure; do not turn an arbitrary application runtime exception into an I/O failure.

Construction, metadata inspection and copying remain lazy. Neither read API closes the DataSource itself, and stronger serialization,
exact-message and retry snapshots retain their existing boundaries. The consistent ownership and failure model is preferred over retaining
the previous signatures. Implementation follows this accepted decision on the development branch; 10.0.0 remains unreleased.

## Existing CID schemes during automatic resolution (accepted 28 October 2026)

Skip existing CID references before file, classpath or URL image lookup regardless of scheme capitalization. `CID:logo` and `cId:logo`
have the same scheme as `cid:logo`, while the Content-ID itself retains its case-sensitive identity. Preserve source HTML and supplied
resources, and keep required-success policy for actual external lookups. This extends the URI interpretation in
[ADR 0035](0035-tolerant-reading-and-strict-production.md) to the existing automatic-resolution boundary under
[#887](https://github.com/bbottema/simple-java-mail/issues/887) for unreleased 10.0.0.

## Alternatives considered

- **Only wrap builder collections:** cheap, but earlier messages remain changeable through retained aliases.
- **Borrow mutable metadata and document caution:** makes template reuse and concurrency depend on invisible shared state.
- **Eagerly serialize every message:** freezes more content, but moves I/O and failures into construction and imposes the cost on everyone.
- **Deep-clone every input:** arbitrary DataSources, MimeMessages, certificates and application implementations cannot be copied reliably.

## Consequences and verification

Messages are safer to reuse. Metadata/array copying adds proportional allocation but no attachment reads, serialization passes or SMTP work.
Code that deliberately mutated returned collections or relied on builder changes leaking into earlier Emails must instead construct a replacement;
that released-behavior correction needs migration guidance. Documented internal generated facts such as Message-ID backfilling remain separate.

Verify constructor/getter/builder aliases, serialized graph aliases, ordered duplicates and concurrent reuse. Preserve borrowed-resource identity,
read counts and stronger exact/retry boundaries. Test commands and implementation progress belong in the plan, not this decision.

## Related decisions

- [0001](0001-email-configuration-scopes-and-inheritance.md) and [0002](0002-email-defaults-and-overrides.md): governance does not mutate sources.
- [0007](0007-provider-neutral-mime-boundary.md): borrowed content remains stable and repeatable during consumption.
- [0013](0013-exact-eml-submission.md), [0014](0014-send-time-rehearsal.md) and [0030](0030-safe-bounded-mail-send-retries.md): explicit content snapshots.
- [0031](0031-public-api-and-internal-construction.md): public reading, internal assembly and serialization boundaries.
- [0035](0035-tolerant-reading-and-strict-production.md): input recovery must not invent content or conceal required read failures.


## Plural notification snapshots (20 October 2026)

Notification destinations follow the same detached immutable metadata boundary as other mailbox lists. Preserve the old private scalar
field names/types solely for compatible singleton streams, and store new destination lists under distinct fields. Reading a supported older
Email upgrades its scalar destinations to singleton lists without changing request flags, serial identifiers or the forwarded-message format.
Current lists remain authoritative, including empty/deferred lists; do not substitute a legacy scalar for a present list or retain only a first
destination from a new plural value. This compatibility concerns reading older snapshots, not older readers understanding new multi-destination streams.
