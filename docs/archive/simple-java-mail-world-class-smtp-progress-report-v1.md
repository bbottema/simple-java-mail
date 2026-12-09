# Simple Java Mail 10.0.0 competitive progress report

> **Archived development history.** This companion follows SJM from the original survey to the 10.0.0 development branch. The [v2 research](../research/simple-java-mail-world-class-smtp-research-v2.md) is the baseline for current library comparisons and future growth assessments.

**8 December 2026. Simple Java Mail 10.0.0 has a credible claim to one of the strongest application-facing SMTP experiences.**
Its clearest advantage is helping an application decide what to do after a send fails. The receipt preserves what the relay
confirmed for each recipient, how certain submission was, and whether retrying could send someone a second copy.
MailKit remains the benchmark for protocol breadth. [SJM revision assessed](https://github.com/bbottema/simple-java-mail/commit/f3aa13691fa3d869de7328a05027fc1635506477)

The August study set the comparison criteria. The October survey and 18 October SJM assessment established the earlier baseline.
This December refresh compares MailKit 5.0.0's submission results, Nodemailer 10.6.4's operational features, Symfony Mailer's
failover and Messenger integration, and Vert.x Mail Client 5.2.3's PIPELINING. The wider field retains its October assessment.
The comparison draws on published contracts and source. Relative throughput still needs a matched cross-library benchmark.
[Original research](simple-java-mail-world-class-smtp-research-v1.pdf) · [October SJM baseline](https://github.com/bbottema/simple-java-mail/commit/53eeb9ab)

The SJM features assessed here are on the unreleased 10.0.0 branch. October brought live progress, optional OpenTelemetry,
incoming delivery reports and shared configuration resolution. November's received-message work added source inspection and
protection evidence for individual fields and attachments. The sections below retain the original scope and measurements for each.
[#760](https://github.com/bbottema/simple-java-mail/issues/760) · [#761](https://github.com/bbottema/simple-java-mail/issues/761) · [#762](https://github.com/bbottema/simple-java-mail/issues/762) · [#763](https://github.com/bbottema/simple-java-mail/issues/763) · [#867](https://github.com/bbottema/simple-java-mail/issues/867) · [#961](https://github.com/bbottema/simple-java-mail/issues/961)

## Comparison scope

The original comparison covers client-side SMTP submission and message construction across .NET, Java, Node.js, PHP, Rust, Go and Python. Its principal benchmarks are MailKit/MimeKit, Nodemailer, Symfony Mailer and Vert.x Mail Client, with lettre, go-mail, Python email/smtplib and aiosmtplib, and PHPMailer completing the wider comparison.

Hosted delivery APIs, inbound POP3/IMAP, full mail-transfer agents and direct-to-MX delivery remain outside this scope. Durable application queues can be useful integrations, but they are not the same capability as a robust SMTP client.

## Progress since the original comparison

The PDF described a broad and approachable library with important operational and protocol gaps. Several of those findings have since been addressed. The implementation and public contracts are summarized in the [10.0.0 release history](../../RELEASE_HISTORY.md); the [ADR index](../adr/README.md) explains the architectural choices and boundaries.

| Area | Implemented progress | Tracking |
| --- | --- | --- |
| Submission results | Ordered recipient results, SMTP replies, enhanced status codes, explicit partial or unknown acceptance, and conservative retry guidance. Missing provider facts remain missing. | [#710](https://github.com/bbottema/simple-java-mail/issues/710), [#723](https://github.com/bbottema/simple-java-mail/issues/723) |
| Recipient rejection handling | Per-email choice to continue for accepted recipients or withhold content after a known rejection, using defaults/overrides and locks. Partial acceptance still fails the operation and retains its receipt. | [#754](https://github.com/bbottema/simple-java-mail/issues/754) |
| Execution and overload | Explicit `sync()`/`async()` views, optional bounded async admission, saturation diagnostics and graceful draining. | [#734](https://github.com/bbottema/simple-java-mail/issues/734), [#725](https://github.com/bbottema/simple-java-mail/issues/725) |
| Connection failover and recovery | Opt-in relay failover with or without pooling, configurable connection attempts and primary rechecks, coordinated recovery, nested routes and bounded connection history. Failover stops at provider invocation; separately enabled safe retries remain on the selected destination. | [#755](https://github.com/bbottema/simple-java-mail/issues/755) |
| Safe mail-send retries | Opt-in finite attempts, delay/backoff/jitter, bounded replay memory and suspended work, unchanged message/envelope replay, and one final outcome with optional submission history. Retries stay on the selected destination and exclude partial/uncertain acceptance. | [#756](https://github.com/bbottema/simple-java-mail/issues/756) |
| Selected-Mailer ownership | Clustered sends use the selected member's Email templates, validation and message-security configuration, starting from the original Email. Duplicate live Session/Properties ownership is rejected; individual async preparation runs on executor execution. | [#757](https://github.com/bbottema/simple-java-mail/issues/757) |
| Cancellation and deadlines | Requests reach supported acquisition and transport paths, with fenced pooled leases and outcomes that retain uncertainty or already observed acceptance. | [#726](https://github.com/bbottema/simple-java-mail/issues/726) |
| Managed transport resources | The reviewed follow-up makes omitted custom-factory fallback fail closed, closes failed TLS handoffs, and shares write-timeout scheduling by owned Session and physical-connection lifetime. Existing custom-factory trust checks remain intact. | [#726](https://github.com/bbottema/simple-java-mail/issues/726), [#735](https://github.com/bbottema/simple-java-mail/issues/735), [#733](https://github.com/bbottema/simple-java-mail/issues/733) |
| Capability negotiation | Dedicated probes, per-message SMTPUTF8/8BITMIME decisions, verified-legacy compatibility opt-in, and SIZE checks against reliable advertised maxima. | [#733](https://github.com/bbottema/simple-java-mail/issues/733), [#742](https://github.com/bbottema/simple-java-mail/issues/742), [#748](https://github.com/bbottema/simple-java-mail/issues/748) |
| DSN and onward TLS | ENVID correlation, recipient/group NOTIFY preferences, automatic ORCPT from the actual envelope, and per-email REQUIRETLS with explicit unsupported behavior. | [#736](https://github.com/bbottema/simple-java-mail/issues/736), [#738](https://github.com/bbottema/simple-java-mail/issues/738), [#741](https://github.com/bbottema/simple-java-mail/issues/741) |
| Message integrity | Exact EML submission through the ordinary infrastructure, offline rehearsal, and independent checks of DKIM, S/MIME and OpenPGP content. | [#713](https://github.com/bbottema/simple-java-mail/issues/713), [#709](https://github.com/bbottema/simple-java-mail/issues/709), [#747](https://github.com/bbottema/simple-java-mail/issues/747) |
| Configuration and integration | Immutable snapshots, redacted value provenance, Spring/Boot integration, and factory-scoped configuration locks. | [#715](https://github.com/bbottema/simple-java-mail/issues/715), [#714](https://github.com/bbottema/simple-java-mail/issues/714), [#740](https://github.com/bbottema/simple-java-mail/issues/740) |
| Layered configuration reliability | Explicit choices and source provenance across Email/Mailer and optional consumers, default rejection of conflicting connection declarations, deliberate overrides, complete-route validation before owned resource allocation, and an executable supported-adapter inventory. Practical setup and advanced resolution guidance have separate documentation homes. | [#867](https://github.com/bbottema/simple-java-mail/issues/867) |
| Operating a mail workload | Measurements of actual sends, configurable message/recipient sending limits, and internal content-inspection/provider-discovery optimizations. | [#750](https://github.com/bbottema/simple-java-mail/issues/750), [#751](https://github.com/bbottema/simple-java-mail/issues/751), [#749](https://github.com/bbottema/simple-java-mail/issues/749) |
| Optional application telemetry | Typed adaptation of the application's SDK, ordinary Mailer/property configuration, request-linked logical/invocation spans, portable phase timings/failure location, useful duration histograms and sampling-independent metrics. Accepted for unreleased 10.0.0, with private-by-default endpoint reporting. | [#762](https://github.com/bbottema/simple-java-mail/issues/762) |
| Incoming delivery feedback | Structured DSN facts through the ordinary converted Email: ENVID, ordered recipient actions, checked status-code components, reported recipients/servers, typed diagnostics and dates. Optional mailbox/SMTP views avoid caller-side parsing without losing unfamiliar formats. Tolerant reading recovers clear formatting defects and retains completed facts after optional extraction fails, with warnings; ambiguous facts remain unavailable. Applications retain trust, correlation and business decisions. | [#763](https://github.com/bbottema/simple-java-mail/issues/763) |
| Received source inspection and conversion diagnostics (major feature) | One readable Email exposes selected protected content and passive child messages. Field/resource inspection binds protection and source evidence to the consumed value, with reusable approved-key requirements, complete acquired originals and explicit interpreted/original forwarding. Helper reuse carries outgoing confidentiality requirements. Actual Problems and optional artifact results retain the source/content foundation. Whole-Email optional-module restoration remains deferred. | [#961](https://github.com/bbottema/simple-java-mail/issues/961), [ADR 0041](../adr/0041-email-source-inspection-and-problems.md), deferred [#965](https://github.com/bbottema/simple-java-mail/issues/965) |
| Integration guidance | The completed Strategic Patterns guides and runnable examples show how applications use receipts, retries and protected messages in jobs, brokers and workflows. | [#764, completed](https://github.com/bbottema/simple-java-mail/issues/764#issuecomment-7528776823) |

These capabilities work together. An application can configure and rehearse mail, submit it through managed resources, inspect what SMTP accepted, and decide what to do after a failure without treating every exception as proof that nothing was sent.

An advertised extension in a probe is not evidence that Simple Java Mail implements that sending mode. In particular, PIPELINING and CHUNKING must not be counted as delivered capabilities merely because a server advertises them.

## What the recent additions contribute

### Connection failover and primary recovery

An application can configure a failover Mailer and policy instead of wrapping every send in its own connection-recovery loop. Under the default one-attempt policy, eligible B can take over immediately if A cannot provide a usable connection. Later sends reconsider A under the configured interval/backoff; a working B is not throttled by A's recheck schedule. One operation owns a due recheck, and stale or cancelled observations cannot overwrite newer recovery information.

This works for ordinary synchronous and asynchronous sends with or without pooling. Nested relationships share the initiating operation's deadline, cancellation and completion. A lazy batch can move its untouched remainder back to a recovered primary between emails; an explicitly retained open-connection callback stays pinned and runs once. Busy pools, executor pressure and sending-limit waits retain their normal behavior rather than being mistaken for outages.

The failover boundary is deliberately narrower than general delivery retry. Once provider or CustomMailer invocation begins, failover never replays the email through another destination. A separately enabled retry policy can repeat a known-safe temporary refusal on the same selected destination, never partial acceptance, a lost final reply or cleanup failure. Authentication and certificate-verification failures each require a separate failover opt-in; these permissions never disable the next destination's security checks.

Operational logs and optional bounded connection history explain failed, skipped and acquired destinations without requiring a separate listener. Named configuration, scoped locks and selected-destination sending limits use the same route ownership. Mail-send retry/backoff follows the separate contract in [ADR 0030](../adr/0030-safe-bounded-mail-send-retries.md), implemented under [#756](https://github.com/bbottema/simple-java-mail/issues/756). It does not expand failover's connection-only safety boundary.

See [ADR 0029](../adr/0029-smtp-submission-failover.md), the [maintained architecture](../failover/architecture.md) and its [regression map](../failover/architecture.md#10-regression-evidence-and-maintenance-verification). As checked on 2026-10-12, #755 is closed and Done on the 10.0.0 project board; Simple Java Mail 10.0.0 itself remains unreleased.

### Selected-Mailer configuration and ownership

The related #757 delivery fixes an existing clustered-send defect, not just a failover edge case. Invoking A while the pool selects B now applies B's ordinary defaults, overrides, validation and message-security configuration. Preparation starts from the original Email, so A's ordinary headers, sender or BCC do not contaminate B's submission. Applicable mandatory message locks still survive routing; a required archive recipient can coexist with B's own maintainer BCC.

This makes server-specific headers and other destination-specific behavior useful in practice, rather than merely configurable. The selected SMTP configuration also owns its credentials, Session and sending allowance, while the initiating Mailer retains execution, the observer and logical completion.

Two compatibility changes are recorded alongside the fix. Individual asynchronous preparation now runs on executor execution, so operational validation failures complete the returned handle exceptionally. A second live Mailer cannot claim the same Session or Properties and replace another owner's configuration; reuse by the same Mailer remains supported, and reassignment is possible after successful completed shutdown. These are documented behavioral changes, not additional protocol capabilities.

As checked on 2026-10-12, [#757](https://github.com/bbottema/simple-java-mail/issues/757) is closed and Done. Its regressions and ownership corrections are linked from the [failover documentation directory](../failover/README.md).

### Explicit configuration resolution and understandable setup

The completed [#867](https://github.com/bbottema/simple-java-mail/issues/867) journey is a **significant contribution to operational maturity and developer experience**. It makes an already broad configuration surface dependable when application code, deployment properties, supplied Sessions and Email templates meet. This strengthens the integrated SMTP framework proposition without adding a new SMTP extension.

The original proxy defect illustrates the value: a Mailer could describe one route while raw Jakarta Mail properties selected another, including an incoherent authenticated-proxy bridge. Supported explicit connection declarations now retain their origins until comparison. Disagreements fail before changing the supplied Session or allocating owned connection resources. Deliberate typed-Java overrides are available, unspecified members retain applicable values, and mandatory locks/TLS requirements remain binding.

The overhaul also brings the shared model to Email, Mailer, recipient, conversion, standalone batch and provider-owned fallback paths. Features retain their own rules: a subject selects one value, recipients can accumulate, a winning header replaces one complete list, and signing policies remain whole values. Logical identity prevents unrelated settings with the same Java type from competing. An immutable Mailer plan captures and checks the owned named route before construction; borrowed resources and later runtime checks retain their ownership boundaries. See [ADR 0039](../adr/0039-explicit-configuration-resolution.md) and the [connection contract](../adr/0038-connection-configuration-conflicts.md).

The maintenance gain is part of the contribution. The [configuration contract gate](../CONFIGURATION_CONTRACT_COVERAGE.md) requires both explicit inventory membership and successful behavioral evidence for supported public input routes, properties, aliases and consumer adapters. Independent rule models and actual-provider interpretation checks cover different responsibilities. Complete coverage of that finite inventory does not prove every possible value, opaque callback or unknown provider correct.

Documentation completes the usability side: the [practical Configuration guide](https://www.simplejavamail.org/configuration.html) keeps everyday setup approachable, while [Understanding SJM configuration](https://www.simplejavamail.org/understanding-configuration.html) explains the deeper behavior. Useful Javadocs remain the setting-level contract; source-aware conflicts and clearer validation remedies help users reconcile deployment and Java choices without exposing competing values.

Configuration conflicts now surface during construction, when applications can identify the competing declarations and choose a correction.
This changes behavior for callers who previously relied on silent overrides. The implementation and guidance are complete for the
10.0.0 development branch. [Implementation](https://github.com/bbottema/simple-java-mail/commit/e73c5432daa2ef740142a2e9c54a1fc4a42bbd2a) · [Configuration guidance](https://github.com/bbottema/simple-java-mail/commit/68d3af98cf6844ccb4f8ac7a55a325da02aad5ef) · [#867](https://github.com/bbottema/simple-java-mail/issues/867)

### Locked configuration

An application adopting centrally supplied configuration can customize ordinary settings without accidentally displacing selected fixed requirements. Locks reuse the existing property names and types, apply through the factory and its Mailers, and reject incompatible operations rather than silently ignoring a requirement or rewriting exact content.

This addresses configuration drift, not hostile application code. A deliberately independent configuration or transport remains possible. See [ADR 0025](../adr/0025-factory-scoped-locked-configuration.md).

### Measurements of actual sends

The existing observer now explains preparation, scheduling, deliberate rate waiting, connection acquisition, MIME preparation, submission and cleanup. Measured zero differs from work not measured. A produced acceptance receipt remains available to the observer if later cleanup fails.

This answers questions such as "Was this slow because it waited for a worker, a sending limit, a connection or the submission itself?" without another listener or a probe before every send. It does not pretend to separate DNS, TLS, authentication or each SMTP command. See [ADR 0026](../adr/0026-actual-send-diagnostics.md).

### Live progress and supported SMTP stages

Live progress answers a different question: "What is my email doing right now?" An application can register a progress observer alongside its
final-result observer, show waiting, preparation and submission work, and display available upload counts. One observation ID joins the updates
and final outcome across failover and retries without changing Message-ID or SMTP traffic. The dispatcher bounds pending reporting and does not
make sending wait for a slow dashboard. Upload completion still does not establish SMTP acceptance or final delivery.

This addresses the user-facing transfer-progress gap identified against MailKit, while joining it to SJM's existing rate limits, failover, retries
and result model. It does not close the protocol-efficiency gap or establish feature parity: managed Angus supplies detailed upload evidence;
other providers can remain coarse. The #761 extension adds safe categories for greeting, capability exchange, STARTTLS, authentication, sender/recipients
and DATA permission without debug transcripts. It attributes setup only to the email that caused it; reused/background/shared connections do not replay
historical work. This improves live explanations around an already integrated sending workflow, not protocol throughput or final-delivery guarantees.
Isolated DNS/TCP/proxy/implicit-TLS observations remain separate research. Packaged telemetry is the accepted #762 implementation below.
No competitor capabilities were re-researched for this local implementation update. See [ADR 0032](../adr/0032-live-mail-send-progress.md),
[ADR 0033](../adr/0033-detailed-mail-send-progress.md), and the [provider-hook research](../research/mail-send-progress-hooks.md).

### Optional OpenTelemetry integration

Applications can register their existing OpenTelemetry instance instead of rebuilding trace and metric adapters around callbacks, or enable
the optional module through factory properties using the application's global instance. Logical-send spans retain request parentage through
async work, failover and retries, while invocation children preserve failed intermediate attempts and
accepted submissions followed by cleanup failure. Counts and portable timings are recorded at authoritative lifecycle boundaries, not inferred
from lossy progress or an observer executor that may reject a callback.

The logical span now explains where that send spent its time, using the same eight portable measurements as result diagnostics, with the
primary failure's location when known. Duration histogram advice preserves sub-second distinctions and longer sending/retry waits; the
application still owns aggregation, collection/export intervals and sampling. Progress, final outcomes and telemetry remain independent
facilities with one observation ID for optional correlation, not three competing lifecycle owners.

This closes the comparison track's packaged application-observability gap: applications can connect SMTP work to existing operational tooling
without translating lossy callbacks or rebuilding retry/failover correlation. Its contribution is integrated operation/attempt semantics,
convenient factory configuration and explicit SDK ownership, not a claim to more SMTP extensions or uniquely available tracing. Endpoints are opt-in,
metric labels remain bounded, no message identities/content are exported, and SMTP bytes are unchanged. Agent coexistence follows public
OpenTelemetry guidance and is tested separately; lower-level spans from other instrumentation are not universally suppressed.

See [ADR 0034](../adr/0034-optional-opentelemetry-integration.md) and its
[OpenTelemetry source research](../research/762-opentelemetry-integration-research.md). No competitor capability was re-researched for this update.

### Message and recipient sending limits

Users can express their service's restrictions as counts over periods instead of coordinating sleeps across workers, Mailers and batches. Named groups share allowance within a factory, and optional spreading avoids bursts. Ordinary waits happen before borrowing a connection; dedicated batch/open-connection scopes retain their intentional shared connection.

These count local attempted provider submissions. They do not establish account-wide quota compliance across processes, persistent history, server-observed arrival timing or final delivery. See [ADR 0027](../adr/0027-factory-scoped-sending-limits.md) and the [sending-limit regression map](../concurrency/09-sending-limits.md#regression-evidence-and-limits).

### Received delivery feedback

The accepted #763 feature closes the gap between SMTP submission evidence and later machine-readable delivery feedback. A converted incoming Email
exposes its own immutable delivery-status report, without a second parsing entry point or application code that walks MIME/header blocks. The same
Email gateway already used for content and protection now supplies typed notification facts. It does not retroactively change the originally sent
Email or claim to be a receiving service, authenticated delivery proof, mailbox monitor or read-receipt tracker.

Competitively, this extends the existing construction/submission/diagnostics gateway into received delivery feedback, including typed conveniences and
tolerant recovery of imperfect notifications. DSN parsing itself is not unique to SJM. The advantage is the integrated Email API and preservation of
content/security boundaries, without requiring applications to assemble a separate parsing pipeline. No competitor research or cross-library
measurements were repeated for this addition; PIPELINING/CHUNKING remains a separate protocol track.

### Source inspection and recoverable conversion

The further overhaul agreed on 10 November 2026 is implemented for unreleased 10.0.0. Supported decryption supplies usable bodies and
files through the ordinary Email model. Independent attached messages keep their own materialized child views, and field/resource
inspection explains the source, derivation and protection of each selected value. A readable native fallback can coexist with a protected
alternative while retaining its own coverage. This extends the source/content/result foundation within the same feature. [#961](https://github.com/bbottema/simple-java-mail/issues/961)

Reusable `ProtectionRequirements` give an application a direct decision over its selected document or field. A qualifying signature binds
full verification, coverage and explicitly approved signing-key identity to one observation. Unmet and indeterminate outcomes retain
explanatory reasons. Applications own partner approval and process/hold decisions. The receiving use case, tactical partner-document
recipe and protected-partners application present that workflow together. Their contribution is the application of the same content and
evidence model. [Protected partner documents](../../tools/integration-patterns/protected-partners/README.md)

The overall advance is meaningful but moderate, with a larger direct gain for protected-mail usability and coherent reuse. It deepens
SJM's integrated client experience and reduces caller-side interpretation. Established competitors already offer the underlying content
protection operations. MimeKit documents decryption, signed-content extraction and individual signature verification. This comparison
credits the coordination of readable content, scoped evidence, requirements and deliberate reuse in SJM. [MimeKit's S/MIME guide](https://mimekit.net/docs/html/Working-With-SMime.htm)

Complete acquired EML/MSG input is retained automatically in its actual format. Independently transformed files retain their originals,
and reader-provided RTF remains available alongside selected HTML. Incomplete prefixes stay diagnostic evidence. Native/MIME reader
objects supply the useful facts they expose, with complete original-file access dependent on actual capture. Source identities and links
keep interpretation, read and protection Problems attached to the input that produced them. Expected transformations can leave Problems
empty. [Original-input ownership](../adr/0041-email-source-inspection-and-problems.md#complete-original-input-and-selected-value-inspection-accepted-10-november-2026)

Ordinary copies and supported snapshots preserve history and unchanged selected associations. Explicit replacements acquire caller-supplied
current facts, while retained originals remain historical input. Interpreted forwarding renders current usable content. Original forwarding
carries the actual retained bytes and format, including the confidentiality requirement when an extracted child lacks its parent's encryption.
Reply/forward helpers require suitable final outgoing protection for automatically reused confidential content, with explicit operation or
conversion-local consent and safe public subjects/carrier metadata. These boundaries make content reuse more deliberate. [Logical selection](../adr/0040-retained-protected-content-merging.md#one-logical-readable-email-accepted-10-november-2026)

Original retention has a measurable storage cost alongside decoded content. A bounded synthetic EML containing a 6 MiB binary document
retained one 8,609,827-byte raw archive and one 6,291,456-byte decoded resource, totaling 14,901,283 reachable payload bytes, about 14.21 MiB.
The original Email and twelve unchanged copies shared those two buffers. Restoring their shared serialization graph also retained two
buffers with the same total payload size. In the associated deferred-input exercise, copying and passive inspection kept the resource
unopened, and shared snapshot capture acquired it once. A parsed child's captured history retained its own original input. These observations
cover the sampled reachable payload arrays and their lifecycle. Object headers, String storage and peak temporary buffers have additional
costs. Raw evidence can contain confidential input and belongs behind deliberate application access.

Email remains the direct inspection result for usable, partial and source-only input. Optional artifact results carry newly observed
Problems and available sources with compatible MIME/EML outputs. They retain useful diagnostics when a completed output is refused or
unavailable. The current source and protection observations are core-owned. Other parts of a whole Email graph can still require optional
producer classes when restored. [Artifact results](../adr/0041-email-source-inspection-and-problems.md#diagnostic-results-for-non-email-artifacts),
[snapshot portability follow-up](https://github.com/bbottema/simple-java-mail/issues/965)

The earlier calendar-pairing correction under #960 is carried forward in logical selection. Released flat inspection and merge APIs need
semantic migration choices over current values, children and originals. The production OpenRewrite recipes and report companion remain
release work under #766, to be finished against the frozen 10.0.0 candidate. The November assessment covered message handling.
[Calendar ownership](../adr/0040-retained-protected-content-merging.md),
[migration tooling](https://github.com/bbottema/simple-java-mail/issues/766)

### Application integration

The Strategic Patterns review is complete. A developer can follow a committed order into an outbox, send the confirmation,
and see how the worker handles a partial or uncertain SMTP outcome. Other examples use event brokers, workflow engines and AWS.
SJM supplies the mail handling and the receipt. The application decides what to persist and when a job needs attention.
The guides will go live with the 10.0.0 website. [Runnable examples](../../tools/integration-patterns/README.md) · [Strategic Patterns](https://www.simplejavamail.org/strategic-patterns.html) · [Completed review](https://github.com/bbottema/simple-java-mail/issues/764#issuecomment-7528776823)

### Per-email recipient rejection handling

Applications can now choose what a recipient rejection means for that email without finding a provider-specific property. If Alice and Bob are
accepted at RCPT TO while Carol is rejected, `withSendingToAcceptedRecipients(true)` permits content submission to Alice and Bob;
`false` withholds content for everyone. Both behaviors retain failed completion when a recipient is rejected. A `PARTIALLY_ACCEPTED` receipt
means the server accepted the content for some recipients, not merely that their RCPT replies were positive.

This joins the input choice to the existing result model: an application can permit useful partial progress and still inspect who was accepted
before deciding whether to retry. Defaults, overrides and locks use the same Email setting; exact/protected content is not rewritten.
An unset choice preserves existing behavior. Requiring all recipients is not atomic delivery and cannot prevent later bounces.

Provider support remains explicit: a requested choice is honored or rejected before submission, and conflicting advanced Angus settings are
reported rather than silently weakening it. This closes an API-convenience gap, not a protocol-breadth gap. See
[ADR 0028](../adr/0028-per-email-recipient-rejection-handling.md) and the [provider-boundary guide](../concurrency/07-angus-transport-abort.md#per-email-recipient-rejection-handling).

### Managed transport resource ownership

The next characterization pass found two resource-management gaps and an unsafe default, rather than another missing public feature.
The local correction closes an already-connected socket when a custom SSL factory fails before handing its wrapper back to Angus. It also
shares one lazy write-timeout worker across an owned Session's physical connections, releasing it only after the last connection is disposed.
A healthy pool return or raw socket abort is not complete transport disposal. Failed setup, reconnects, private probes and selected clustered
Sessions use the same ownership boundary. Application-supplied schedulers remain application-owned.

Custom factory selection, explicit fallback choices and TLS decisions remain intact. Omitted fallback now fails closed instead of silently
switching factories. Caller-owned Sessions and alternate providers retain their existing ownership; custom factories do not acquire new
cancellation capabilities merely because their failure cleanup is protected. Class-based SSL factories use public entry points and respect
module exports.

This strengthens the operational experience without adding another timeout abstraction or claiming broader SMTP support. See the
[characterization and follow-up report](../research/SMTP_TRANSPORT_OWNERSHIP_CHARACTERIZATION.md) and
[Angus ownership guide](../concurrency/07-angus-transport-abort.md). These corrections are reviewed development-branch work,
not a published release or part of the earlier hosted conformance run.

Since the October assessment, the 10.0.0 branch has replaced its local authenticated SOCKS bridge with a direct socket to the remote proxy.
This gives cancellation a physical connection to close even when the proxy stops reading. The upstream hook has merged. The branch uses an
Angus snapshot, and production release depends on a compatible final Angus version containing that hook.
[#922](https://github.com/bbottema/simple-java-mail/issues/922) · [Angus PR #228](https://github.com/eclipse-ee4j/angus-mail/pull/228)

## Position against the principal competitors

The December comparison covers the four principal peers. The table pairs documented capabilities with a qualitative assessment of what an application developer gets from SJM.

| Benchmark | Documented strength | Assessment of Simple Java Mail 10.0.0 |
| --- | --- | --- |
| MailKit 5.0.0 and MimeKit for .NET | SMTP sends return `SmtpSendResult`, with accepted and rejected addresses, final reply text and status code. Per-send callbacks can inspect individual recipient replies. MailKit supports transfer progress, PIPELINING and BDAT. | MailKit leads on protocol breadth. SJM also reports live upload progress on managed Angus connections. Its receipts bring recipient replies, uncertain acceptance and the resulting retry guidance together. |
| Nodemailer 10.6.4 for Node.js | Its pool offers capacity notifications, rate limiting and a pending-message count. SMTP errors can carry a permanent/transient classification. Recognized Microsoft 365 and SES replies can also yield a server-assigned Message-ID. | SJM combines shared sending limits with a receipt that answers whether another submission risks a duplicate. The convenience of correlating a relay-assigned ID is a research opportunity for SJM. |
| Symfony Mailer for PHP | Composable failover and round-robin transports, with Messenger handling durable asynchronous work. | SJM handles relay connection failures and bounded retries of safely refused submissions. Its runnable Strategic Patterns show how a job system can persist work and act on the resulting receipt. |
| Vert.x Mail Client 5.2.3 for Java | Native asynchronous I/O, shared connection pools, dynamic credentials and PIPELINING enabled by default when the relay advertises it. | Vert.x can save round trips during a multi-recipient submission. SJM combines managed connections with message protection, recipient-level outcomes and recovery decisions. |

MailKit introduced the result contract in November. The default SMTP request still throws on a rejected recipient, and its per-send
callbacks let an application choose how to proceed. [MailKit release notes](https://github.com/jstedfast/MailKit/blob/5.0.0/ReleaseNotes.md) · [SMTP result](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendResult.cs) · [SMTP request](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendRequest.cs)

Nodemailer added its relay-ID, error and pool-count conveniences in 10.2.0. The relay-ID reader in 10.6.4 recognizes specific final
reply formats. An SJM user raised the same correlation problem in 2021. Research will determine which replies reliably identify the
recipient copy's Message-ID and when SJM should leave that value absent. [Nodemailer changelog](https://github.com/nodemailer/nodemailer/blob/v10.6.4/CHANGELOG.md) · [Relay-ID reader](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/server-message-id.ts) · [Original user request](https://github.com/bbottema/simple-java-mail/issues/336#issuecomment-920913700) · [SJM research #981](https://github.com/bbottema/simple-java-mail/issues/981)

Symfony can try the next transport after a send failure. SJM moves to the next relay after an eligible connection failure.
Once submission starts, its separate retry policy uses the receipt to decide if replay is safe. Vert.x uses its pool and negotiated PIPELINING
to serve applications that already use its event loop. [Symfony high availability](https://symfony.com/doc/current/mailer.html#high-availability) · [Symfony asynchronous sending](https://symfony.com/doc/current/mailer.html#sending-messages-async) · [Vert.x 5.2.3 mail client](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/asciidoc/index.adoc)

The wider field should not become a collection of weak comparison targets. For example, [lettre](https://docs.rs/lettre/latest/lettre/transport/smtp/struct.SmtpTransport.html) provides straightforward secure transport constructors, [go-mail](https://github.com/wneessen/go-mail) has considerable authentication and composition breadth, [aiosmtplib](https://aiosmtplib.readthedocs.io/en/stable/reference.html) exposes asynchronous SMTP and structured refusal errors, and [PHPMailer](https://github.com/PHPMailer/PHPMailer) supports common composition, SMTPUTF8 and signing needs. Core MIME, TLS, asynchronous sending and signing are not unique to SJM.

## Strongest areas of differentiation

The strongest candidate for leadership is explaining what happened and what an application can safely do afterward. SJM distinguishes a failed library operation from SMTP rejection, partial acceptance and uncertain acceptance; preserves recipient evidence; and supplies conservative retry guidance. This is more directly useful than requiring callers to assemble those conclusions from provider exception chains or server prose. It does not mean other libraries cannot be extended to provide similar behavior.

Consider an invoice addressed to Alice and Bob with sending to accepted recipients enabled. The relay rejects Bob, accepts Alice's address,
then drops the connection after the invoice uploads but before its final reply reaches the client. SJM preserves Bob's rejection and reports `UNKNOWN` for submission.
Alice may already have the invoice, so automatic replay stops. If the relay confirms acceptance and local cleanup subsequently fails,
SJM preserves the acceptance receipt. The application can distinguish those cases even though both operations failed.
[Submission receipt](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSubmissionReceipt.java) · [Retry decision](../adr/0030-safe-bounded-mail-send-retries.md)

Message integrity is another strong position. Exact EML, rehearsal and cryptographic protection use the ordinary sending infrastructure without casually rebuilding authoritative content. Cryptographic breadth alone is not unique: MimeKit also supports DKIM, S/MIME and OpenPGP. The useful distinction is preserving content while still providing managed execution and useful submission facts.

Configuration provenance, local locks, sending limits and actual-send diagnostics strengthen the experience after initial setup. They help applications answer which value won, why a customization was rejected, why a send waited, and whether cleanup failure occurred after SMTP acceptance. The integrated workflow is the differentiator, not a claim that no competitor has any individual feature.

Recipient-rejection handling now connects that operational experience to application intent. The application chooses whether partial progress is
allowed; receipts still explain what happened and prevent a successful subset from being mistaken for a successful whole operation.

Failover extends the same approach to outages. Routing, primary recovery, cancellation, selected message policy, sending limits and connection history work within one logical operation. The selected-member fix matters here: a failover relay can use its own required header, signing configuration or maintainer BCC without losing applicable mandatory message locks. The differentiator is coherent ownership and useful explanations around recovery, not failover alone.

## Remaining differences and limits

1. **Protocol efficiency remains the largest gap.** As of 8 December, Angus PR #220 is open. It pipelines `MAIL FROM` and `RCPT TO` when the relay advertises support. Content transfer remains sequential in that patch. SJM adoption and further CHUNKING work are tracked in #699. MailKit already supports negotiated PIPELINING and binary content through BDAT. [Angus PR #220](https://github.com/eclipse-ee4j/angus-mail/pull/220) · [SJM #699](https://github.com/bbottema/simple-java-mail/issues/699) · [MailKit SMTP implementation](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs)
2. **Diagnostics do not yet explain every protocol step.** Portable measurements and the accepted #760/#761 progress work cover live upload and supported SMTP categories, not a complete command timeline or per-phase authentication/TLS durations. DNS/TCP/proxy/implicit-TLS detail still needs upstream hooks. Accepted OpenTelemetry integration under #762 packages existing portable timings and authoritative lifecycle facts; it does not invent these missing measurements. [MailKit telemetry](https://github.com/jstedfast/MailKit/blob/master/Telemetry.md) and [protocol logging](https://mimekit.net/docs/html/T_MailKit_ProtocolLogger.htm) remain relevant comparisons; credential redaction alone does not make a transcript content-free.
3. **Available safeguards are not universal defaults.** Bounded async queues and total deadlines are opt-in. The default SMTP strategy remains opportunistic TLS, including when credentials are supplied; mandatory TLS requires an explicit strategy or applicable lock. These deliberate compatibility choices prevent claiming universally strongest security or overload defaults. See [TransportStrategy](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/config/TransportStrategy.java) and [AsyncQueueConfig](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/config/AsyncQueueConfig.java).
4. **Providers determine the available facts and controls.** Public outcomes are provider-neutral, but the bundled managed Angus integration supplies the richest protocol observations and physical-abort support. Caller-owned Sessions, custom socket factories, CustomMailer and third-party adapters retain explicit boundaries. Missing information is not filled with invented facts.
5. **Evidence does not establish universal superiority.** Interoperability and fault-injection results support the tested configurations. They do not establish that SJM is faster than competitors, compatible with every server, free from all scheduling races, or guaranteed to preserve downstream delivery. Cancellation is not SMTP rollback, and a total deadline cannot impose a hard completion bound on arbitrary non-cooperative application code.
6. **Local retries are not durable or general delivery recovery.** Provider invocation ends automatic routing. Opaque setup failures and unmet message/security requirements also stop routing; failover is neither capacity spillover nor a durable job queue. The separately configured retry policy under [#756](https://github.com/bbottema/simple-java-mail/issues/756) handles safely refused temporary whole-envelope submissions, not partial/uncertain acceptance, recipient-subset retries or durable delivery jobs.

7. **Source inspection has bounded capture and compatibility contracts.** The unreleased #961 feature provides source evidence, best-effort recovery and non-Email diagnostic results; it does not promise recovery of every damaged input or reconstruct bytes the reader could not obtain. Broader whole-Email Java graph portability is deferred under #965. These limits concern message handling and diagnostic consistency, rather than negotiated SMTP breadth.

## Safe mail-send retries and their evidence

The implementation and production-only review were accepted on 2026-10-14. The verification sequence includes Java 11 library and modern-JDK reactor runs, all three Spring compatibility combinations, CLI metadata/process checks, and 518 local SMTP conformance scenarios including 24 Postfix/Exim cases with ten separate independent protected-content checks. The accompanying API-boundary cleanup passed a clean modern-JDK reactor with 2,370 tests, zero failures/errors and one existing skip. Website checks, clean build, internal links and rendered state diagrams passed in their recorded lanes. The final focused review added 167 passing Java 11 tests and another website check, not a fresh full-reactor or hosted CI run. The historical [retry implementation record](https://github.com/bbottema/simple-java-mail/blob/45c8182b6f52429424ae08a28490bd708e4a4881/docs/plans/756-safe-mail-send-retries.md#execution-evidence) and [API-boundary record](https://github.com/bbottema/simple-java-mail/blob/45c8182b6f52429424ae08a28490bd708e4a4881/docs/plans/756-api-boundary-cleanup.md#verification-evidence) retain the sequence and limitations. This is accepted development-branch work, not a published SJM release.

This closes another application-orchestration gap: deliberate attempts, backoff and jitter without application sleeps or rebuilding MIME. The selected Mailer owns the schedule, while the initiator bounds waiting and frozen content. Ordinary async waits release the send worker and connection, and an observed terminal outcome contains bounded submission history. Missing evidence, partial acceptance, uncertainty and failed cleanup prohibit whole-message replay.

That strengthens SJM's integrated resilience position beyond connection failover and receipt advice: users can handle a known-safe temporary refusal without building a scheduler for each send. It does not establish unique market leadership, better throughput or parity with persistent queues. Competitor behavior was not re-researched for this implementation update; the existing comparison remains the baseline.

SMTP acceptance remains different from final delivery. Message-ID, ENVID and retry guidance do not provide exactly-once submission or a server deduplication guarantee.

## Evidence available for future assessments

The [first hosted conformance run](../../tools/smtp-conformance/README.md#first-hosted-run) records the 2026-09-29 result against its exact commit:
481 embedded cases, 24 Postfix/Exim scenarios and ten independent protected-content checks, with eight separate runner self-tests.
It is not evidence that every later branch addition ran in that same job. The runner guide links the sanitized CI summary and current procedure.

For later features, use the maintained [failover regression map](../failover/architecture.md#10-regression-evidence-and-maintenance-verification),
[sending-limit coverage](../concurrency/09-sending-limits.md#regression-evidence-and-limits),
[recipient-rejection boundary](../concurrency/07-angus-transport-abort.md#per-email-recipient-rejection-handling) and
[configuration-lock obligations](../adr/0025-factory-scoped-locked-configuration.md#implementation-status-and-verification-obligations).
They describe what to verify, not a freshly executed test run. Historical red/green sequences, intermediate failures and dated results remain in
Git and CI history rather than separate per-feature diaries. The [published pool integration](../failover/architecture.md#6-pool-and-provider-integration-boundaries)
does not itself release SJM 10.0.0.

The [performance audit](../research/smtp-performance/initial-audit-results.md), [inspection optimization](../research/smtp-performance/inspection-optimization-results.md) and [provider-discovery follow-up](../research/smtp-performance/provider-discovery-results.md) retain matched local measurements. They support internal improvements, not cross-library throughput leadership. The accepted decision retained content checks and SIZE handling without a speculative performance opt-out API.

## 10.0.0 release readiness

The Strategic Patterns review is complete. After the 10.0.0 API and behavior are frozen, finish the first Java/Maven OpenRewrite recipes
and migration-report companion against that exact candidate. Reconcile the automated changes and manual steps with the 9.x migration guide
and make the tooling and instructions available before approving the SJM release. Once SJM is published, the website and Journal can go live
and CLI distribution through Homebrew and Chocolatey can proceed. [OpenRewrite #766](https://github.com/bbottema/simple-java-mail/issues/766) · [Release-readiness gate #767](https://github.com/bbottema/simple-java-mail/issues/767) · [Website and Journal launch #759](https://github.com/bbottema/simple-java-mail/issues/759) · [CLI packaging #708](https://github.com/bbottema/simple-java-mail/issues/708)

## Carrying the research forward

The [provider-hook research](../research/mail-send-progress-hooks.md) explains the visibility limits; the
[memory-pressure results](../research/mail-send-memory-pressure-results.md) retain measured reporting and retention profiles. The observed pooled-success soak completed one million measured sends without accumulating
message/operation objects; deliberate-retention controls demonstrated that the workbench can expose growth. That strengthens confidence in this
integration, not a claim of leak-freedom across every path or competitive throughput leadership.

The [OpenTelemetry research](../research/762-opentelemetry-integration-research.md) preserves source findings and integration rationale.
The [telemetry guide](../concurrency/13-mail-send-telemetry.md#verification) maps SDK/loopback, agent coexistence, configuration, privacy and
module-boundary checks. Its regression coverage is not a new hosted run, competitive benchmark or universal heap-leak proof.

Use the PDF as the historical baseline and this report as the dated progress assessment. The PDF's original priorities and proposed API shapes are not all current decisions; consult the accepted ADRs, source, release history and live GitHub tracking before treating a research proposal as approved or complete.

For a future refresh:

- Record the new assessment date, branch/commit and released-versus-unreleased status.
- Recheck implementation and evidence rather than equating a closed issue or accepted ADR with every requested behavior being delivered.
- Refresh primary competitor documentation, especially negative findings and protocol support. Record source versions or dates where available.
- Keep implemented capabilities, comparative judgments, reproducible results and remaining research separate. Do not turn absent information into an unsupported feature or an established deficiency.
- Decide subsequent product priorities separately. The report informs that decision; it does not prescribe it.

The conclusion at this baseline is that 10.0.0 has moved beyond a particularly comprehensive Java mail library into serious contention on cross-language SMTP usability and operability. Connection failover closes another useful application-plumbing gap, while selected-Mailer ownership makes recovery compatible with destination-specific behavior and mandatory message requirements. Live progress connects current waiting/upload/SMTP stages with the same logical send's final result; optional OpenTelemetry carries those authoritative send/attempt boundaries and portable timings into the application's existing traces and aggregate metrics. MailKit still has the stronger protocol engine at the recorded comparison baseline. SJM's increasingly distinctive strength is giving applications useful configuration, control, recovery and trustworthy explanations around SMTP submission, now with packaged operational integration instead of callback glue. PIPELINING/CHUNKING remains separate work. That is meaningful progress toward the best SMTP client experience, not a declaration that the work is finished.
