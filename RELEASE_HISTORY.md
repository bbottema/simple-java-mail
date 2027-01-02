# Release History

Full Simple Java Mail release history. The [README](https://github.com/bbottema/simple-java-mail#current-release) links to the current release without duplicating these notes.

## v10.0.0 (unreleased)

### Major Features

- [#989](https://github.com/bbottema/simple-java-mail/issues/989) adds [capacity signals, admission reservations and pull-based dispatch](https://www.simplejavamail.org/sending-and-execution.html#section-capacity). Use `mailer.capacity()` to check for room or register a listener and `mailer.async().sendReservation()` to hold a place before preparing an email. Each listener has one callback and its own lifecycle. Choose a general signal or ask for one admission place with `onAdmissionGranted`. With [`onAdmissionGrantedWhenPoolHasRoom`](https://www.simplejavamail.org/sending-and-execution.html#section-pool-grant), the Mailer also rechecks the pool before your dispatcher claims a job. Clustered sends can use a member with room while another is full. A batch reconsidering its primary cluster checks the original members' current capacity and recovery permissions between emails. Ready listeners keep their turn when the last place returns between checks. After observation ID assignment, `MailSubmission.getOutcome()` preserves the receipt and failure together even if optional diagnostics fail. Use `CapacityRegistration.closeAsync()` to finish current handoffs and return unused grants before draining a Mailer, and `AsyncQueueSnapshot.getPendingCompletionCount()` to see when pending results still occupy admission places. When Mailers share a built-in executor, blocking close refuses a wait that would occupy the last worker needed by a borrower or create a cycle between callbacks. From a callback, initiate cleanup with `closeAsync()` and return.
- [#989](https://github.com/bbottema/simple-java-mail/issues/989) also prevents a pool callback from blocking the worker needed for shutdown. Inside a pooled token supplier or provider cleanup, even another Mailer or standalone batch executor can depend on that worker. Blocking `close()` throws `IllegalStateException` unless shutdown has finished. Use `mailer.closeAsync()` or `batch.shutdown()` and wait outside the callback. A deadline that aborts a pooled connection after SMTP acceptance preserves the receipt and discards the connection. A later borrower can open a fresh connection without triggering false failover.
  Scheduled jobs can call `reserveIfPoolHasRoom()` for an immediate turn. The individual async [`MailSubmission`](https://www.simplejavamail.org/analyzing-send-results.html#section-async-results) exposes an outcome with the original failure and available receipt, even when observer handoff fails. Use `outcome.getAdmissionRejectionReason()` to identify a refusal before execution and `outcome.isSuccessfulAndFullyAccepted()` to require both clean completion and full SMTP acceptance.
  Use `registerPaused()` to connect your outbox before `resume()` starts the first check. Inspect ordered delivery addresses and their notification choices through `rehearsal.getDeliveryEnvelope().getRecipients()`. The Integration Toolbox can restore [saved EML and its delivery envelope](https://www.simplejavamail.org/integration-toolbox.html#section-stored-envelope) together. Inside a [custom sender](https://www.simplejavamail.org/integration-toolbox.html#section-custom-handoff), `mail.integration().resolveDeliveryEnvelope(email, message)` also includes delivery overrides and private copies. Required archive copies survive redirection of a draft. Use `email.isDeliveryStatusNotificationRequired()` to check whether the shared request is mandatory.

- [#988](https://github.com/bbottema/simple-java-mail/issues/988) adds the [SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html) for application-owned mail queues. A plain Java worker sends application jobs, composed Email and editable or exact EML. An optional producer delegates saving to the application, and a Spring Integration endpoint exposes the same worker’s submission receipt or failure to the flow.
  Use the `preparer` helpers to prepare a job for your own sender. `finalizeForQueue` pairs a full rehearsal’s finished content with its SMTP envelope as an exact Email.

- [#978](https://github.com/bbottema/simple-java-mail/issues/978): added optional input-byte, part-count and nesting limits to the fluent Email import API through one reusable `ImportLimitsConfig` group. Factory properties, locks and Spring configuration can supply defaults; unconfigured limits remain unlimited. Selected nested imports share the operation's allowance, and best-effort results retain usable content and explain limit stops through Problems and available source evidence.

- [#961](https://github.com/bbottema/simple-java-mail/issues/961): made Email a common readable result for imperfect MIME, EML and Outlook input, including usable protected bodies/files and passive attached-message views. `getInspection()` explains the selected field/resource's source, derivation and protection and retains complete acquired original input; `getSourceData()` preserves captured history and `getProblems()` records actual processing issues with immutable input identities. Pure `ProtectionRequirements` checks bind full verification and explicit signing-key approval to the same signature, with satisfied, unmet and indeterminate outcomes. Interpreted forwarding uses current content; `forwardingOriginal(...)` carries retained EML/MSG input. Reply/forward helpers protect automatically reused confidential content by default, with explicit draft or conversion-local permission and safe public subjects. The clean target removes flattened S/MIME/decrypted-list/merge controls; see [received-mail migration](https://www.simplejavamail.org/migration-notes-10.0.0.html#received-email-reading). Malformed-address recoveries, embedded Outlook Problems, original RTF, readable neighbors and honest incomplete capture retain their source ownership. Delivery-report warnings and failed selected reads link to affected parts without another read. Optional EML/MimeMessage result terminals carry output diagnostics without wrapping Email itself; combined static MSG artifact conversion preserves recognized input failures. Existing exact/protected bytes, outgoing validation and mandatory encryption remain independent.

- [#488](https://github.com/bbottema/simple-java-mail/issues/488): added an opt-in local CLI daemon that retains isolated Mailers and can reuse SMTP connections. Argument files expand once in the caller's directory, escaped values remain literal, and help is available before configuration loading. Startup captures complete supported JVM configuration; later clients retain the running instance's snapshot. Detached startup normalizes relative state roots and retains the temporary-directory input used for shortened Unix-socket paths. Unsafe startup-log paths are refused before changing a linked target, and state-file permissions apply only to regular files, including the ordinary daemon log. Lock acquisition refuses links and nonregular paths before opening, preserving dangling-link targets. Control commands stay responsive, standalone shutdown is bounded, and Mailer reuse fingerprints include only selected security material. Relative filesystem images follow the requesting directory unless a configured base owns them. Completed request identities remain protected throughout the accepted authentication replay lifetime, including future-valid timestamps. Capacity eviction can replace an eligible idle profile even when an older profile is still constructing or another candidate becomes active. CLI validation keeps full governed MIME preparation without activating sending resources: it leases a ready compatible daemon Mailer or prepares transiently on a cold miss, without publishing a sending-cache entry. Maven prepares the CLI command/help metadata and keeps a reusable local build cache; releases generate fresh data and installed commands only load it.

- [#693](https://github.com/bbottema/simple-java-mail/issues/693): replaced static configuration with instance-based factories and immutable snapshots. Configuration reads use schema-bound `ConfigKeys` and `get(ConfigKey<T>)`, including Duration views without changing textual keys or units. Loading captures inherited Java Properties defaults with ordinary precedence, typing and locks. Property containers and trusted-host collections are detached at input, capture and inspection boundaries; borrowed resource objects retain their identity.

- [#704](https://github.com/bbottema/simple-java-mail/issues/704): added optional OpenPGP/MIME signing, encryption, verification and decryption, with complete immutable signature results and truthful unknown states when inspection is unavailable. Contradictory OpenPGP multipart subtype/protocol pairs retain unknown mode, signature and decryption facts consistently with or without the optional module, including exact import. Malformed or unreadable root MIME declarations retain unknown S/MIME and OpenPGP protection facts with their source-read or interpretation problems. OpenPGP recognition of ordinary MIME mail leaves unrelated borrowed attachment content unread. The [unavailable-inspection follow-up](https://github.com/bbottema/simple-java-mail/issues/822) preserves cancellation when a late metadata read is interrupted. Key builders preserve earlier choices when replacements fail, application passphrase-provider exceptions remain exceptions, and the module supports classpath and named-module use. The provider-neutral finalized MIME pipeline protects S/MIME or OpenPGP content before DKIM and preserves original protected bytes, Content-Type parameters, detached-signature occurrences and selected body encodings. S/MIME signing safely encodes raw binary attachments without changing their decoded bytes. Readable content opened from a detached S/MIME signature or OpenPGP message also receives independent S/MIME attachment processing, using supplied keys for encrypted files while retaining originals and the parent's protection facts. Outlook-envelope inspection retains successful decryption facts even when single-part content cannot become a generated attachment. Signed-only Outlook imports distinguish verification-processing errors from invalid signatures while retaining readable content. Incoming protection parts honor transfer encoding and the first outer header boundary, including valid empty OpenPGP content headers; unopened ciphertext keeps unestablished signature facts unknown. Conflicting recipient-triggered S/MIME and OpenPGP choices fail during Email construction.

- [#710](https://github.com/bbottema/simple-java-mail/issues/710): made submission outcomes transport-neutral with explicit accepted, partially accepted, rejected, and unknown states; immutable recipient groups; optional provider responses; and structured failures that retain the original Jakarta Mail exception across normal, pooled, and open-connection sends, including conservative unknown results when the final SMTP acceptance reply is lost. Provider-result helpers retain recipient facts through nested Jakarta Mail exceptions and leave acceptance unknown when a response cannot establish rejection.

- [#713](https://github.com/bbottema/simple-java-mail/issues/713): added exact EML submission through the ordinary `Email` and `Mailer` APIs, preserving the complete caller-supplied wire representation while using explicit SMTP-envelope recipients, optional envelope sender and DSN options, receipts, observers, asynchronous execution, open connections, and pooled transports. Existing protection getters expose established incoming facts or UNKNOWN without making optional cryptography a prerequisite for exact relay.

- [#726](https://github.com/bbottema/simple-java-mail/issues/726): added `MailSend` completion handles with optional `requestCancellation()`, opt-in total send deadlines, protocol-aware Angus socket abort and fenced pooled-lease cleanup, plus application-executor observer dispatch. Inspect receipts after cancellation or timeout: a lost final reply can still mean duplicate risk. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722). Simple batches check cancellation before entering another lazy-source callback, and late cancellation retains independent cleanup failures alongside known acceptance. Simple batches close their acquired transport when lifecycle setup fails, preserving the original failure and any suppressed close failure. Managed Sessions share write-timeout monitoring with cleanup after their last connection closes and preserve typed anonymous IPv6 proxy endpoints; supplied schedulers remain application-owned.

- [#733](https://github.com/bbottema/simple-java-mail/issues/733): added dedicated SMTP connection probes with immutable pre-/post-TLS capability snapshots, optional credential testing, TLS metadata where available, and safe partial failure reports. Available through the Java API and CLI `probe` command, with optional `--authenticate` and one-shot/daemon support. No email is sent or pooled transport borrowed. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722). Reports retain the actual provider-visible endpoint, including supported hexadecimal port values.

- [#740](https://github.com/bbottema/simple-java-mail/issues/740): added factory-scoped locked configuration through `simplejavamail.locked.<existing-property-tail>`. Reuses property types, source diagnostics, Spring metadata and CLI configuration; rejects conflicting customization while keeping required recipients in the actual envelope. Exact content is preserved and unsupported transport combinations fail explicitly. Locks prevent accidental changes within the adopting factory, not deliberate use of another configuration. From and bounce-address locks compare interpreted singular mailboxes while keeping display-name choices separate.

- [#755](https://github.com/bbottema/simple-java-mail/issues/755): added opt-in coordinated SMTP connection failover through paired Mailer/policy configuration, independent named definitions, scoped locks, primary rechecks and bounded connection history. Ordinary sync/async sends retain one deadline and observer; lazy batches can return to a recovered primary between emails. Failover does not replay after provider invocation; separately enabled safe retries stay on the selected destination. Ordinary capacity/rate waiting does not trigger failover. Setup outages during authentication follow connection-failover policy, while genuine credential and certificate failures retain their separate permissions. Failed and skipped history retains explicit provider-visible ports.

- [#756](https://github.com/bbottema/simple-java-mail/issues/756): added opt-in bounded retries of safely refused temporary SMTP submissions, with selected-Mailer schedules, immutable in-memory replay, cancellation-aware waits and one final completion/observer outcome. Ordinary async waits release their worker and connection; partial or uncertain acceptance is never replayed automatically. Caller failures retain the last truthful refusal during interrupted backoff or failed reacquisition. Each new provider invocation owns its receipt, so a later failure cannot reuse an earlier refusal or its retry advice.

- [#762](https://github.com/bbottema/simple-java-mail/issues/762): added `@EnableSjmTelemetry` for explicit Java activation in an existing Spring integration.
  Configured activation properties, including false, override the annotation. A telemetry integration bean selects the default Mailer's integration independently. Spring applications can activate it through `@EnableSjmTelemetry`; explicit activation properties and locks remain authoritative, while selecting an integration bean stays independent.

- [#763](https://github.com/bbottema/simple-java-mail/issues/763): expose structured delivery-status reports through the converted notification Email, with ordered recipient actions, strongly typed status codes, reported recipients/servers, diagnostics, correlation facts and parsing warnings. Internet-mailbox and SMTP-response views are available when interpretable. Existing MIME/protection conversion remains the gateway; reports are received claims, not final-delivery proof or automatic retry instructions. Report dates and actions accept valid comments while retaining strict calendar/timezone interpretation and literal envelope identifiers. Template completion keeps received-report history with its source Email. Optional report acquisition, reading and cleanup preserve typed cancellation even when the thread interrupt flag is clear, while ordinary I/O failures retain completed report blocks.

- [#867](https://github.com/bbottema/simple-java-mail/issues/867): connection configuration now rejects conflicting explicit inputs by default. Select `ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES` for deliberate Java customization; compatible raw SOCKS endpoints and SJM credentials form one proxy route. Source precedence, caller-Session gaps, locks and mandatory transport rules retain their separate roles. Equivalent raw values and trusted-host membership use the same interpretation through construction and locks; supplied Session gaps and borrowed factory identities remain intact. Shared internal declaration selection also governs layered Email and Mailer configuration while preserving their field-specific precedence, merge rules and public APIs. Protected-header selection replaces complete header lists case-insensitively, and incompatible executor/queue choices fail before named failover construction. Logical setting identities preserve declaration scope, and an immutable whole-Mailer plan validates the owned route before construction. Lock checks now preserve inherited provider-visible values, non-String property keys stay opaque, and inline SOCKS ports follow decimal provider syntax. The [#969](https://github.com/bbottema/simple-java-mail/issues/969) follow-up captures supplied Session properties and native debug state as data, and includes active SMTP/SMTPS provider selectors in conflict checking without constructing providers.

- Email To/Cc/Bcc, Reply-To and notification conveniences parse all supplied mailboxes, retaining order, duplicates and embedded names.
  Explicit names override every parsed name; From/bounce and individual Recipient extraction keep their own singular contracts.
- [#812](https://github.com/bbottema/simple-java-mail/issues/812): notification destinations use immutable plural getters and complete-list replacement. Automatic requests use all resolved Reply-To addresses,
  falling back to From. Supported older serialized singleton destinations remain readable. Outlook import retains source order and duplicates across repeated, differently capitalized receipt headers.
- Empty SMTP credentials normalize consistently across setters without changing partial-update overloads. Retry/failover policies provide
  `toBuilder()` to preserve configured budgets and other choices while editing a policy.

- Added `TransportStrategy.SMTPS_OAUTH2` for XOAUTH2 over implicit TLS, using port 465 by default. Existing fixed access tokens and
  application-owned token providers work with it; `SMTP_OAUTH2` retains required STARTTLS and default port 587.

- [#800](https://github.com/bbottema/simple-java-mail/issues/800): grouped advanced Java settings into seven Mailer configuration values and four Email configuration values, keeping common SMTP setup and
  message composition direct. Moved scalar methods and their companion methods are removed; edit reusable values with `toBuilder()`.
  Async queue admission is expressed as `rejectWhenFull()` or `waitForCapacity(Duration)`. Existing property keys and scalar CLI options remain available.
  DKIM/S/MIME signing and encryption retain their direct typed configuration methods; the positional shortcuts are removed. Explicit ConnectionConfig clears remain authoritative over corresponding unlocked raw Session overlays.

- Simplified the 10.0.0 API with per-send handler factories receiving a configurable UUID, grouped debug/telemetry configuration, `Duration`
  timeout settings, direct `to`/`cc`/`bcc` and Path attachment conveniences, and independent signing/encryption clears. Explicit worker settings
  now work without the batch module. Handler-factory work is included in total diagnostics, live elapsed progress and logical telemetry timing.
  Property keys and CLI millisecond arguments retain their units.
- Standardized receipt-bearing failures on `MailSendException.getSubmissionReceipt()` returning `Optional`, including cleanup failures after
  accepted submission. Suppression calls now accumulate; named removal/clear methods undo them. `useConfiguredEmailDefaults()` restores the
  captured template, `withoutEmailDefaults()` selects none, and validation methods now return `void`. Telemetry integration and activation are
  independent choices. These deliberate Java API breaks require migration and recompilation before 10.0.0.

- [#760](https://github.com/bbottema/simple-java-mail/issues/760): added optional live mail-send progress beside the terminal result observer, with bounded non-blocking reporting, logical-send observation IDs, retry-aware stages and managed Angus upload counts. Progress is best-effort; receipts and final results remain authoritative. Renamed the unreleased terminal callback to `MailSendResultObserver` to distinguish the two registrations.

- [#751](https://github.com/bbottema/simple-java-mail/issues/751): added optional message and recipient sending limits, configurable as counts over rolling periods. Named groups share allowance within a factory, optional spreading avoids bursts, and actual-send diagnostics distinguish rate waiting from connection acquisition. Limits apply to ordinary sends, simple batches, open connections and CustomMailer callbacks; no implicit rate is imposed.
  See the [sending-limit guide](https://www.simplejavamail.org/sending-and-execution.html#section-sending-limits) for Java, property, Spring and CLI examples.

- [#725](https://github.com/bbottema/simple-java-mail/issues/725): added opt-in bounded async queues, immediate rejection or bounded caller-side admission waits, content-free queue diagnostics, and graceful draining of accepted work before owned connection pools close. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#723](https://github.com/bbottema/simple-java-mail/issues/723): added ordered per-recipient SMTP replies, enhanced status codes, and conservative retry guidance to submission receipts. Fully accepted Angus report-success exceptions become normal success. Logging-only receipts retain prepared recipient order and duplicate occurrences, including generic To/Cc/Bcc choices resolved through the typed fields and explicit delivery overrides. CustomMailer receipts describe the intent prepared before its callback. First phase of the SMTP robustness improvements tracked in [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#712](https://github.com/bbottema/simple-java-mail/issues/712): added `MailSendResultObserver` support, with immutable terminal outcomes covering Message-ID evolution, preparation, queue and execution timestamps, logging-only mode, exact submission receipts, and exact caller-facing failures across normal, pooled, batch, and open-connection sends. Configure shared or factory-created callbacks through `MailSendHandlers`.
- [#714](https://github.com/bbottema/simple-java-mail/issues/714): added automatic, independently backing-off `SimpleJavaMailConfig`, `SimpleJavaMail`, and `Mailer` beans for Spring Boot 2.7 and 3.x, plus a dependency-only `simple-java-mail-spring-boot-starter` and a permanent compatibility matrix.
### Enhancements

- [#1006](https://github.com/bbottema/simple-java-mail/issues/1006) adds optional [TLS public-key pinning](https://www.simplejavamail.org/security.html#section-relay-key-pinning) for SMTP relays. Supply fingerprints or X.509 certificates through `TlsConfig`, approve two keys during rotation and inspect the observed key in connection and recipient probes. Certificate and hostname checks still apply. A pinned Mailer refuses socket factory fallback that could hide a key rejection.

- [#1001](https://github.com/bbottema/simple-java-mail/issues/1001) adds `previewDeliveryEnvelope(email)` and `previewDeliveryRoutes(email)`. Check recipient counts, redirects and mandatory copies before reading attachments. Explicit address groups contribute one entry per mailbox throughout preparation and delivery accounting.
- [#1002](https://github.com/bbottema/simple-java-mail/issues/1002) adds `mailer.sync().probe().recipients(...)`, its asynchronous counterpart and `sjm probe-recipients`. Inspect sender and recipient replies without uploading content. Use `allRoutes()` to compare configured relays or `probe().connection()` for connection details alone. Both individual reports expose `isInterrupted()` alongside any failure and replies received.

- DKIM module discovery and RSA signing defer construction of the private Bouncy Castle provider until Ed25519 key parsing. Bouncy Castle remains a required dependency; provider initialization failures now surface on the first Ed25519 use.

- [#977](https://github.com/bbottema/simple-java-mail/issues/977): added factory-scoped S/MIME key-cache capacity through `simplejavamail.smime.cache.capacity`. The default `-1` retains entries without a count limit, `0` disables completed-entry retention, and positive values apply least-recently-used capacity. Mailers and converters from one factory share reuse; separate factories remain independent. Evicted keys reload when needed without interrupting operations already using them.

- [#975](https://github.com/bbottema/simple-java-mail/issues/975): Outlook imports leave a missing sender absent instead of substituting `donotreply@unknown-from-address.net`. Available sender-name evidence remains inspectable through source data. Supply a real From address before sending, or deliberately enable an applicable defaults template after import; ordinary outgoing validation still requires a sender.

- [#968](https://github.com/bbottema/simple-java-mail/issues/968): `clearEmailToForward()` removes the local forwarded message from an editable draft without changing its subject, body, ordinary resources or inspection history. Copies still preserve forwarded content by default, and ordinary template fallback remains eligible after clearing.

- [#734](https://github.com/bbottema/simple-java-mail/issues/734), following [#711](https://github.com/bbottema/simple-java-mail/issues/711): made execution explicit through cached `Mailer.sync()` / `Mailer.async()` views. Single-email sends return submission receipts; simple batches stay streaming and completion-only. Removed the builder async default and old flat/boolean send methods; integrations must migrate and recompile. CLI send/connect wait synchronously, and `--mailer:async` is rejected. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722). CLI help keeps its ordering before later retired execution options, and those spellings remain usable as literal message values.

- [#783](https://github.com/bbottema/simple-java-mail/issues/783): completed passive stored-choice inspection and independent clear/reset support across public builders. Unfinished DSN, PKCS12, OpenPGP and retry settings remain inspectable without validation or module loading; completed values validate at build and retain detached choices. Retry-policy inspection preserves omissions and explicit clears while OperationalConfig exposes resolved settings.

- [#927](https://github.com/bbottema/simple-java-mail/issues/927): recognize S/MIME attachments with parameterized Content-Types during requested decryption and signature inspection, retaining the complete attachment metadata and content ownership.
- [#929](https://github.com/bbottema/simple-java-mail/issues/929): `withHeaders(...)` accepts declared maps of lists or sets while retaining existing value conversion, order, duplicates and detached snapshots. Existing calls remain compatible.
- [#930](https://github.com/bbottema/simple-java-mail/issues/930): `IRecipientsBuilder.buildRecipients()` returns `List<Recipient>`, expressing its ordered result and allowing direct use with Reply-To and delivery overrides. Recompile callers for the changed return descriptor; existing Collection assignments remain source-compatible, with ordering and snapshots unchanged.
- [#926](https://github.com/bbottema/simple-java-mail/issues/926): failed DKIM, S/MIME and PKCS12 key-file replacements now keep the builder's previous material and related choices, including when closing the file fails after a successful read. Existing exception and stream-ownership contracts remain unchanged.

- [#845](https://github.com/bbottema/simple-java-mail/issues/845): added independent connect/read/write choices and inspection to `ConnectionConfig`,
  retaining `withSessionTimeout` as a convenience for all three. The last group setter affecting an operation wins; individual reset/inheritance
  companions affect only that operation. Explicit raw Jakarta Mail timeout properties now override inherited SJM defaults, while typed choices
  and mandatory locks retain precedence. Supplied Sessions keep unselected timeout settings. Added per-operation millisecond properties and
  `Duration` configuration keys; the shared property and CLI option remain available.

- [ADR 0031](docs/adr/0031-public-api-and-internal-construction.md): align Email builder append/prepend and inspection methods with `PlainText`, `HTMLText` and `CalendarText` naming. Body behavior, serialized fields and existing CLI spellings are unchanged. See the [migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#email-body-method-names).
- [ADR 0003](docs/adr/0003-immutable-configuration-snapshots.md): name the existing validation reporting choice `withClientValidationWarningsOnly(boolean)`, with matching inspection/reset companions. Checks still run; properties, CLI spellings, locks and separate size/security enforcement retain their behavior. See [grouped configuration migration](https://www.simplejavamail.org/migration-notes-10.0.0.html#grouped-configuration).

- [ADR 0031](docs/adr/0031-public-api-and-internal-construction.md): replace positional attachment resource constructors and advanced Email attachment/image overloads with `AttachmentResource.builder()` and singular resource additions. Short conveniences remain; named metadata keeps normal encoding and already encoded input distinct. See the [migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#attachment-resource-builder).

- Failover builders expose the supplied Mailer and stored policy for inspection without constructing named destinations.

- Added independent recipient-group certificate/NOTIFY policy resets. Resetting preserves each original recipient's metadata; clearing still
  removes it from produced recipients and permits the Email fallback.

- Restricted Email construction to the documented builders and removed the obsolete defaults/overrides marker interface. Direct constructor
  callers must migrate to `buildEmail()` and recompile; the Email serialization format is retained. See the migration notes.

- [#705](https://github.com/bbottema/simple-java-mail/issues/705): provide compact named single-recipient construction through `mail.recipientBuilder().to(name, address)`, `.cc(...)` and `.bcc(...)`, retaining the dedicated builders for richer recipient configuration.

- [#778](https://github.com/bbottema/simple-java-mail/issues/778): added source-first fluent conversion through `mail.converter().fromEml(...).toEmail()` and the equivalent Email, MIME and Outlook routes, retaining static methods and factory snapshots. EML imports retain original protected bytes before MIME normalization across byte, string, stream, Path and File inputs, with lazy caller-owned streams.

- DSN builders can clear their return option without an overloaded `null` call. Scoped `MailSender.sendMail(...)` now returns its receipt, and `Mailer.closeAsync()` replaces the misleading `shutdownConnectionPool()` name; see the migration notes for those released API changes.

- OpenPGP signing and encryption participate in Email defaults/overrides with the same whole-policy replacement and suppression rules as S/MIME and DKIM. Result and progress observers can be cleared independently on the `MailSendHandlers` builder. SMTP enhanced status codes use the same typed value as received delivery reports, without restricting raw provider replies or unfamiliar numeric combinations.

- [#761](https://github.com/bbottema/simple-java-mail/issues/761): added supported connection and SMTP-stage progress for greeting, capabilities, TLS upgrades, authentication, envelope exchange and DATA permission. Scoped provider hooks preserve coarse fallback and prevent old pooled/retry observations from leaking into another send; no extra network or content work is performed.

- Moved recipient-builder entry points onto `SimpleJavaMail` and separated library-produced result contracts from their internal construction. Applications keep using core API types after bootstrap. See the [10.0.0 migration notes](https://www.simplejavamail.org/migration-notes-10.0.0.html#api-construction) for removed constructors, relocated imports and stored report compatibility.

- [#754](https://github.com/bbottema/simple-java-mail/issues/754): added per-email recipient-rejection handling through `withSendingToAcceptedRecipients(boolean)`, with a nullable choice, clearing, Email defaults/overrides, factory locks, exact EML, Spring and CLI support. Continuing for accepted recipients still fails the operation with its partial receipt and retry guidance. Unsupported adapters and conflicting advanced Angus settings are rejected before submission; no content rewriting, recipient splitting or automatic retries.

- [#750](https://github.com/bbottema/simple-java-mail/issues/750): added actual-send diagnostics to mail-send observer outcomes, with explicit preparation, scheduling, connection acquisition, MIME preparation, submission and cleanup measurements. Reports retain the selected logical endpoint when known and distinguish unmeasured work from zero duration. An acceptance receipt is preserved if later cleanup fails; observer ordering and send behavior remain unchanged.
- [#748](https://github.com/bbottema/simple-java-mail/issues/748): check prepared SMTP content against the connected server's advertised SIZE limit before submission, and declare its measured size when supported. Receipts retain the measured size and reliable server limit on success or failure. Local size limits and rehearsal remain separate; caller-owned transports and other providers retain their behavior. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#742](https://github.com/bbottema/simple-java-mail/issues/742): negotiated SMTPUTF8 per message on managed Angus connections, so ordinary MIME-encoded mail does not acquire an unnecessary declaration. Added `withLegacySmtpContentSupport(true)` and `simplejavamail.smtp.legacycontentsupport` for explicitly verified tolerant servers; advertised support remains required by default. Actual raw 8-bit bodies declare `BODY=8BITMIME` when supported. Exact/protected bytes, addresses and security requirements remain unchanged; no reconnect or altered-content retry is introduced. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#741](https://github.com/bbottema/simple-java-mail/issues/741): added per-email RFC 8689 REQUIRETLS through the ordinary Email defaults/overrides system, including exact EML and CLI support. The Angus adapter verifies authenticated first-hop TLS and post-TLS server capability before MAIL FROM; receipts report only when the parameter was actually issued. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#737](https://github.com/bbottema/simple-java-mail/issues/737): unified DKIM defaults with Email templates and ordinary message governance; removed the dedicated Mailer DKIM defaults API. Incomplete signing templates are allowed, while prepared messages still require a sender. See the [10.0.0 migration notes](https://www.simplejavamail.org/migration-notes-10.0.0.html#dkim-defaults) for property-default preservation and suppression.
- [#738](https://github.com/bbottema/simple-java-mail/issues/738): added recipient/group DSN NOTIFY preferences, with default/fixed/clear policies and Email fallback. Managed Angus adds ORCPT from actual envelope-recipient occurrences when supported, without changing exact or protected MIME bytes. Explicit recipient preferences fail before submission if unsupported; capability mismatches leave healthy pooled connections reusable.
- [#736](https://github.com/bbottema/simple-java-mail/issues/736): added automatic per-send DSN envelope identifiers (ENVID), exposed on submission receipts for correlating later notifications. `fixingEnvelopeId(...)` supplies a fixed value through Java or CLI, for composed or exact emails. Automatic generation is best-effort; fixed identifiers require DSN support. MIME bytes remain unchanged. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#735](https://github.com/bbottema/simple-java-mail/issues/735): reject extra properties that disable mandatory STARTTLS for `SMTP_TLS` or `SMTP_OAUTH2` during Mailer construction, with actionable configuration errors. Owned custom Angus socket factories now default to no fallback and close connected sockets after a failed TLS handoff; deliberate fallback remains configurable. The opportunistic SMTP default, caller-owned Sessions and `CustomMailer` remain unchanged. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#709](https://github.com/bbottema/simple-java-mail/issues/709): added `Mailer.rehearse(...)` to return the governed `Email`, defensive EML bytes, encoded size, Message-ID, and transport envelope addresses without opening an SMTP connection; existing Mailer validation now delegates to the same preparation. Preparation remains available during and after sending shutdown, retaining the original Mailer's rules independently of later sending-Session reuse and without adding send-drain work.
- [#715](https://github.com/bbottema/simple-java-mail/issues/715): added grouped, safe-to-log configuration diagnostics that show each resolved value and its winning source, including per-property Spring and wildcard provenance, through the immutable `SimpleJavaMail` factory snapshot.
- [#716](https://github.com/bbottema/simple-java-mail/issues/716): added focused Java 11 `Path` and `Instant` conveniences for configuration files, message bodies, EML and Outlook imports, exact EML, cryptographic material, and sent dates, while retaining the existing `File`, `InputStream`, and `Date` APIs.

### Other corrections

- Run [connection tests and probes](https://www.simplejavamail.org/debugging.html#section-connection-test) before borrowing a pooled connection or after returning it. The Mailer now rejects a check on the borrowing thread with `IllegalStateException` so it cannot wait for its own connection.
- [Serializing an Email](https://www.simplejavamail.org/email-conversion.html#section-serializing-emails) while a send assigns its Message-ID now keeps the saved ID and its inspection consistent. Existing serialized Emails remain readable.
- [Pooled SMTP connections](https://www.simplejavamail.org/sending-and-execution.html#section-reusing-connections) now get a fresh idle interval on each healthy return. In 9.3.x, a long send could use up the idle interval before returning the connection. The separate creation-age limit still applies. Available connections can expire even at core size, and the pool tries to replace them in the background.

- [#989](https://github.com/bbottema/simple-java-mail/issues/989) keeps shutdown and result notification working when an SMTP provider throws an undeclared checked exception during submission. The send reports `SUBMISSION` without inventing a receipt. The connection is discarded. A failure during final cleanup of a shared connection reports `CLEANUP` and leaves earlier email results intact.

- Concurrent CLI daemon requests retain valid command-line values while converters are initialized; first-use enum conversion no longer observes a partially rebuilt shared conversion registry.


- [#976](https://github.com/bbottema/simple-java-mail/issues/976): CLI integer options reject Boolean words, fractions and overflowing values instead of coercing them into different settings. Valid integer input keeps its existing units and option-specific meaning, including explicit zero timeouts.

- [#974](https://github.com/bbottema/simple-java-mail/issues/974): readable Outlook messages remain importable when optional date metadata is missing. Unavailable dates remain absent, and sent-date selection retains client-submit time before the existing source-date fallback.

- [#973](https://github.com/bbottema/simple-java-mail/issues/973): interrupted automatic-image reads now cancel composition and conversion even when unresolved URL images are optional. Required image-read failures retain their original causes; ordinary optional URL misses and socket timeouts keep their existing behavior.

- [#972](https://github.com/bbottema/simple-java-mail/issues/972): malformed HTML image URLs now follow the configured optional/required resolution choice even when a valid URL base is supplied. Optional resolution leaves the reference in the HTML; required resolution still rejects it. Selected-base validation and containment remain unchanged.

- [#971](https://github.com/bbottema/simple-java-mail/issues/971): keep automatically generated image Content-IDs ASCII independently of the JVM locale, so Turkish casing does not add unwanted SMTPUTF8 requirements to otherwise ASCII mail. Explicit caller IDs and genuine UTF-8 transport checks retain their existing behavior.

- [#969](https://github.com/bbottema/simple-java-mail/issues/969): apply completed properties before creating an owned Session, so Session-scoped events use the requested executor. Supplied Sessions retain their native state and reject ineffective late executor replacements. Shared rate-limit rules are reserved before construction and become permanent only after the complete owned route succeeds. One application plan also captures restoration of supplied-Session changes, including OAuth callbacks. Failed construction keeps exclusive Session ownership through cleanup and restoration, preventing late undo writes from changing a replacement Mailer. Direct OAuth connections use the selected provider's username resolution; protocol-specific interpretation requires an explicit effective protocol rather than assuming SMTP.

- [#967](https://github.com/bbottema/simple-java-mail/issues/967): pooled sends use the current registration's fixed token, callback or ordinary authentication after a Session is reused. Credentials are passed directly to the pool rather than copied into extra Session properties, so an old callback cannot override a replacement token or ordinary Session Authenticator. CustomMailer keeps retained SMTP OAuth credentials inactive with or without optional batch support.

- [#966](https://github.com/bbottema/simple-java-mail/issues/966): pooled OAuth connections use the selected provider's username resolution, so an inactive SMTP username cannot override the SMTPS account. Fixed tokens and providers keep ordinary URL, protocol-specific and mail-wide fallbacks without rewriting supplied Session properties.

- [#960](https://github.com/bbottema/simple-java-mail/issues/960): merging retained protected-message content includes a present inner calendar's text, method and specific transfer encoding, both on initial import and explicit merge reset of a copied separate view. An absent inner calendar retains the outer calendar; later copied edits and clears retain their precedence.

- [#959](https://github.com/bbottema/simple-java-mail/issues/959): MIME import reads plain-text and HTML content returned as streams instead of storing an object identity as the body. Charset selection matches the ordinary text handler, including MIME aliases and its absent-charset default; parser-acquired streams close on success or failure with original and suppressed causes retained.

- [#958](https://github.com/bbottema/simple-java-mail/issues/958): a reused supplied Session validates OAuth2 token providers against its effective authentication mechanisms, so an earlier Mailer's strategy marker no longer rejects a valid XOAUTH2 configuration or permits a provider for a non-OAuth mechanism. Owned transport presets and lazy token retrieval retain their existing behavior.

- [#957](https://github.com/bbottema/simple-java-mail/issues/957): validate inherited automatic-image URL settings at `buildEmail()` after final choices are collected. Disabled URL resolution and replaced or explicitly cleared ordinary bases no longer fail during Email builder creation; an active selected malformed base still fails before image reads, with mandatory locks enforced.
- [#953](https://github.com/bbottema/simple-java-mail/issues/953): readable MIME/EML import recovers a recognized attachment or inline disposition when optional parameters are malformed, using independent naming metadata or the existing missing-name fallback.
- [#954](https://github.com/bbottema/simple-java-mail/issues/954): single-part plain-text, HTML and calendar roots keep their body content when the root disposition says attachment; explicitly attached children retain their boundaries.
- [#955](https://github.com/bbottema/simple-java-mail/issues/955): Mailer construction rejects invalid active remote SOCKS ports before allocating connection resources.
- [#956](https://github.com/bbottema/simple-java-mail/issues/956): standalone batch submission retires unstarted work when executor startup throws an Error, preserving that Error and allowing graceful shutdown to complete.

- [#952](https://github.com/bbottema/simple-java-mail/issues/952): automatic image lookup interprets HTML character references once before resolving files, classpath resources or URLs. MIME/EML and MSG conversion use the same complete CID identity, retaining literal filenames, plus signs and case while decoding CID percent escapes once.

- [#950](https://github.com/bbottema/simple-java-mail/issues/950): composed Email reply/reply-all starters quote represented readable content without applying outgoing protection first. Original and reply protection still apply through normal conversion and sending, with reply routing and referenced resources retained. Referenced pre-encoded resources retain their encoded representation in owned quote snapshots, preserving the decoded image content.

- [#946](https://github.com/bbottema/simple-java-mail/issues/946): readable MSG attachments without a MIME type or usable filename retain their content with an `application/octet-stream` fallback instead of aborting the import.
- [#945](https://github.com/bbottema/simple-java-mail/issues/945): calendar imports through provider-returned streams honor their declared charset, retaining existing absent-charset defaults and stream ownership.
- [#786](https://github.com/bbottema/simple-java-mail/issues/786): explicit builder changes after copying interpreted S/MIME content take precedence over retained input history, without duplicating or resurrecting copied resources.

- [#941](https://github.com/bbottema/simple-java-mail/issues/941): older serialized DKIM configurations restore detached immutable header exclusions, preserving their choices without allowing a returned or retained collection to change a completed configuration.
- [#938](https://github.com/bbottema/simple-java-mail/issues/938): sending, connection tests and authenticated probes honor fixed OAuth2 tokens inherited through a supplied Session's property defaults. The direct `simplejavamail.oauth2.token` entry and caller defaults remain intact; direct tokens and lazy token providers retain their behavior.

- [#935](https://github.com/bbottema/simple-java-mail/issues/935): MIME and EML import preserve explicitly empty plain-text and HTML bodies as empty strings. Missing alternatives remain null, so ordinary defaults no longer replace a source's present-empty body.
- [#934](https://github.com/bbottema/simple-java-mail/issues/934): MIME and EML import keep repeated custom-header values in source order even when the header name uses different capitalization. The first display spelling is retained.

- [#933](https://github.com/bbottema/simple-java-mail/issues/933): null DKIM signing-domain and selector replacements now fail before changing the builder's previous choices. Handle missing values explicitly; optional defaults and omitted-field build behavior are unchanged.

- [#925](https://github.com/bbottema/simple-java-mail/issues/925): `OperationalConfig.getVerifyingServerIdentity()` replaces the primitive `isVerifyingServerIdentity()` getter with nullable captured configuration. Unspecified or unrecognized settings remain null without changing supplied Session properties or TLS behavior. Recompile callers and handle null explicitly; see the [migration guidance](https://www.simplejavamail.org/migration-notes-10.0.0.html#tls-identity-inspection).

- [#922](https://github.com/bbottema/simple-java-mail/issues/922): replaced the local authenticated SOCKS server and forwarding workers with a direct connection to the configured proxy. Remove bridge port settings from Java, property files, Spring configuration and CLI commands. A known proxy login rejection stops failover by default. The existing authentication-failure policy can allow another configured destination. See the [migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#proxy-bridge-port).

- [#914](https://github.com/bbottema/simple-java-mail/issues/914): preserve whole imported address text after an address-grammar failure instead of discarding otherwise readable MIME/EML content. Existing successful parsing and outgoing validation retain their separate roles.
- [#908](https://github.com/bbottema/simple-java-mail/issues/908): Addresses supplied through `withOverrideReceivers(...)` now receive the selected Mailer's configured address validation and injection checks. On composed emails, `To`, `Cc` and `Bcc` set through `withHeader(...)` follow the same validation rules and configuration locks as other recipients.
- [#909](https://github.com/bbottema/simple-java-mail/issues/909): pending authenticated SOCKS setup owns its remote socket and closes it on a timeout or supported cancellation. Healthy pooled connections remain reusable.

- [#901](https://github.com/bbottema/simple-java-mail/issues/901): authenticated SOCKS trace output no longer includes the username/password packet.
- [#902](https://github.com/bbottema/simple-java-mail/issues/902): read complete SOCKS authentication replies and reject invalid versions or truncated responses.
- [#907](https://github.com/bbottema/simple-java-mail/issues/907): authenticated SOCKS uses the SMTP client's configured timeouts without an independent proxy read or idle timer.
- [#910](https://github.com/bbottema/simple-java-mail/issues/910): authenticated SOCKS carries IPv6 destinations and complete IPv6 bound-address replies. Remote-proxy and destination connections can use IPv6.
- [#911](https://github.com/bbottema/simple-java-mail/issues/911): authenticated SOCKS preserves unresolved destination names for resolution by the remote proxy.
- [#912](https://github.com/bbottema/simple-java-mail/issues/912): reject incomplete CONNECT replies and invalid protocol version, reserved or address-type fields before SMTP starts.
- [#913](https://github.com/bbottema/simple-java-mail/issues/913): reject effective authenticated SOCKS usernames or passwords outside 1 through 255 UTF-8 octets at Mailer construction, with the same defensive bound before authentication serialization.
- [#905](https://github.com/bbottema/simple-java-mail/issues/905): include opaque S/MIME signatures inside encrypted messages in the outer Email's verification facts for standard and legacy MIME spellings.
- [#906](https://github.com/bbottema/simple-java-mail/issues/906): make shared S/MIME key loading atomic during concurrent signing and decryption while retaining parsed-key reuse.
- [#904](https://github.com/bbottema/simple-java-mail/issues/904): reject missing required calendar arguments before replacing either part of an existing calendar choice; explicit clearing remains available.

- [#899](https://github.com/bbottema/simple-java-mail/issues/899): preserve literal angle brackets in imported attachment and embedded-image filenames, keeping Content-ID interpretation separate.
- [#916](https://github.com/bbottema/simple-java-mail/issues/916): preserve a supplied `UnknownAttachment` filename instead of replacing it with the Content-ID; genuinely missing filenames retain their existing fallbacks.
- [#920](https://github.com/bbottema/simple-java-mail/issues/920): keep imported inline images matched to HTML when received Content-ID headers contain valid external comments or folding whitespace, retaining literal filenames and complete case-sensitive IDs.
- [#918](https://github.com/bbottema/simple-java-mail/issues/918): retain detached S/MIME signatures in decrypted Outlook message exports and signed-content views, so saved signed EML remains verifiable independently of content merging.
- [#919](https://github.com/bbottema/simple-java-mail/issues/919): reject null String body fragments before appending or prepending, preserving the draft while retaining nullable replacement and empty-fragment behavior.

- [#897](https://github.com/bbottema/simple-java-mail/issues/897): automatic embedded-image resolution selects the actual quoted `src` attribute, preserving source-like text and `>` characters in preceding quoted attributes instead of resolving a decoy location.
- [#895](https://github.com/bbottema/simple-java-mail/issues/895): required Mailer callback, token-provider, template and Session inputs reject null before replacing existing choices. Use the named clear/restoration methods for intentional removal; nullable SMTP components retain their existing behavior.

- [#894](https://github.com/bbottema/simple-java-mail/issues/894): reply starters generate a missing quoted body alternative from the original's available format, preserving existing dual-body content and later independent edits. Plain text is escaped into HTML; the plain fallback from HTML retains readable breaks, links and image alt text without fetching resources.

- [#893](https://github.com/bbottema/simple-java-mail/issues/893): keep imported `srcset` CID images embedded when HTML uses character references, interpreting each URL separately from its descriptors while preserving source HTML and resource identities.

- [#890](https://github.com/bbottema/simple-java-mail/issues/890): interpret supported S/MIME `smime-type` values regardless of capitalization, preserving signature/decryption selection and the reported protection mode.
- [#891](https://github.com/bbottema/simple-java-mail/issues/891): retain every unreferenced inline resource with a repeated Content-ID, preserving filenames, bytes and attachment order during eager and lazy import.

- [#884](https://github.com/bbottema/simple-java-mail/issues/884): recognize equivalent S/MIME media-type capitalization without losing signed or encrypted source facts.
- [#885](https://github.com/bbottema/simple-java-mail/issues/885): interpret HTML attribute character references in CID URLs while preserving source HTML, resource identity and bytes. The main module now includes jsoup; custom module paths must include `org.jsoup`, with the Java 11 library baseline unchanged.
- [#887](https://github.com/bbottema/simple-java-mail/issues/887): skip existing CID image references regardless of scheme capitalization during required automatic resolution.
- [#881](https://github.com/bbottema/simple-java-mail/issues/881): import a referenced image without a disposition inside `multipart/related` as one embedded image, without duplicating it in ordinary attachments. Explicit attachment behavior and intentional resource occurrences remain unchanged.
- [#882](https://github.com/bbottema/simple-java-mail/issues/882): recognize percent-escaped CID references during MIME/EML import, retaining the original HTML, Content-ID and resource bytes. Literal plus signs and complete, case-sensitive content identities remain distinct.
- [#883](https://github.com/bbottema/simple-java-mail/issues/883): reject unsupported calendar charsets before acquiring a content stream, retaining conversion failures and the existing ownership of parser-opened and caller-supplied streams.

- [#873](https://github.com/bbottema/simple-java-mail/issues/873): rejected recipient shortcuts and address/name helpers retain the earlier complete
  identity and metadata, rather than leaving a replacement name on the previous address or discarding an inferred name.

- [#872](https://github.com/bbottema/simple-java-mail/issues/872): reject incomplete PKCS12 configurations at construction, preserving explicit empty
  passwords and passive builder inspection. Required null arguments leave earlier choices intact; actual key-store validation remains at S/MIME use.

- [#870](https://github.com/bbottema/simple-java-mail/issues/870): leave impossible imported sent dates and unknown or missing timezones unavailable,
  retaining readable MIME/EML content and unambiguous legacy date formats instead of manufacturing a timestamp.

- [#867](https://github.com/bbottema/simple-java-mail/issues/867): CLI message-file conversion selects EML or Outlook MSG from the contents,
  preventing converter registration order from disabling EML input. Extensionless and renamed files retain their format.

- [#861](https://github.com/bbottema/simple-java-mail/issues/861): retain undecodable optional generic root-header text when its encoded-word charset is
  unavailable, preserving readable input and the existing typed, required-content and outgoing validation boundaries.
- [#863](https://github.com/bbottema/simple-java-mail/issues/863): recognize Outlook receipt-header names case-insensitively across its shared import
  routes, retaining destination order, duplicates, names and existing unusual-value handling.
- [#869](https://github.com/bbottema/simple-java-mail/issues/869): preserve Outlook embedded-image filenames separately from their Content-IDs during
  MSG import and EML export.
- [#865](https://github.com/bbottema/simple-java-mail/issues/865): report local pre-provider MIME/envelope preparation failures as PREPARATION without
  receipts across retry modes and terminal observation, preserving genuine provider facts and narrow healthy-lease reuse.
- [#859](https://github.com/bbottema/simple-java-mail/issues/859): rejected retry and failover backoff replacements retain the previous multiplier,
  maximum duration and supplied choices when the required cap is null.
- [#860](https://github.com/bbottema/simple-java-mail/issues/860): automatic classpath image MIME guessing and URL type fallback use locale-independent
  case conversion, preserving image types under Turkish JVM locales without changing resource paths, bytes or supplied content types.
- [#858](https://github.com/bbottema/simple-java-mail/issues/858): failed required automatic-image resolution retains the builder's previous
  HTML and embedded images. Correcting the draft or supplying the missing source and building again no longer retains unused generated images.
- [#871](https://github.com/bbottema/simple-java-mail/issues/871): automatic image resolution matches opening and closing attribute quotes.
  Filenames such as `it's.png` inside double quotes resolve as a complete location instead of selecting a prefix or leaving a broken Content-ID.

- [#855](https://github.com/bbottema/simple-java-mail/issues/855): DKIM signing delegates to `utils-mail-dkim` 3.4.0, correcting Ed25519-SHA256 signatures while retaining `signWithDomainKey(DkimConfig)`, relaxed/relaxed defaults and the Angus-free MIME boundary. The shared engine signs the final protected bytes after S/MIME or OpenPGP.
- [#857](https://github.com/bbottema/simple-java-mail/issues/857): imported referenced inline images retain their description and recognized
  transfer encoding through eager/lazy extraction, copying, serialization and subsequent export. Content remains decoded; resource classification,
  filenames, Content-IDs and exact/protected source bytes retain their existing behavior.

- [#856](https://github.com/bbottema/simple-java-mail/issues/856): MIME/EML import accepts valid comments in body and resource transfer-encoding
  headers, such as `base64 (encoded for transport)`, without treating the comment as part of the encoding name. Conflicting declarations,
  unsupported encodings, required content-read failures and exact/protected source bytes retain their existing boundaries.

- [#853](https://github.com/bbottema/simple-java-mail/issues/853): required S/MIME key-store and certificate setters reject null before
  changing an earlier builder choice. Algorithm preferences and completed configurations retain their existing behavior.

- [#852](https://github.com/bbottema/simple-java-mail/issues/852): calendar method and text resolve together from one Email template.
  Excluding either calendar selector skips that source's whole calendar while retaining the submitted calendar and independent encoding choice.
  See the [migration note](https://www.simplejavamail.org/migration-notes-10.0.0.html#calendar-template-values).

- [#851](https://github.com/bbottema/simple-java-mail/issues/851): MIME/EML import recognizes calendar method names and values regardless of
  capitalization, using MIME parameter grammar while retaining header priority, original calendar text and existing recovery boundaries.

- [#850](https://github.com/bbottema/simple-java-mail/issues/850): the public S/MIME helper independently signs and encrypts the supplied
  MimeMessage, including recipient certificate fallback. No requested protection returns that same message without loading the optional module.

- [#849](https://github.com/bbottema/simple-java-mail/issues/849): MIME/EML import retains explicitly attached child multipart containers as one
  attachment with their content and metadata. Their contents no longer merge into parent bodies or become separate parent resources;
  effective-root and ordinary multipart body interpretation remain unchanged.

- [#848](https://github.com/bbottema/simple-java-mail/issues/848): null custom-header values produce present empty fields during conversion
  and sending, preserving stored null metadata, empty imported headers and existing header-name injection protection.

- [#846](https://github.com/bbottema/simple-java-mail/issues/846): MIME/EML import recognizes receipt-header names regardless of capitalization,
  exposing their existing ordered recipient lists and request flags while keeping attachment headers separate from parent facts.

- [#844](https://github.com/bbottema/simple-java-mail/issues/844): DKIM accepts equivalent capitalization in sender and signing domains,
  preserving supplied addresses and signing-domain spelling while retaining its same-domain/subdomain and DNS key requirements.
- [#842](https://github.com/bbottema/simple-java-mail/issues/842): attachment MIME conversion preserves valid Content-Type parameters,
  including character encodings and extension parameters, with equivalent eager/lazy metadata and SJM-selected filenames.
- [#841](https://github.com/bbottema/simple-java-mail/issues/841): CLI subjects, bodies, headers and file values ending in `--help`
  retain following options and the selected daemon mode; genuine help still takes precedence over later arguments.
- [#840](https://github.com/bbottema/simple-java-mail/issues/840): imported MIME/EML message headers, bounce addresses and receipt destinations
  come from the effective root message. Misplaced child headers no longer change parent metadata; readable attachments retain their content and resource metadata.

- [#838](https://github.com/bbottema/simple-java-mail/issues/838): MIME/EML and Outlook import retain an unusable Return-Path as a source header,
  leave its interpreted bounce recipient absent, and continue reading the rest of the message.
- [#835](https://github.com/bbottema/simple-java-mail/issues/835): required recipient and group S/MIME certificate setters reject null before
  changing an existing certificate or policy. Use the explicit clear/reset operations for removal or restoration.
- [#836](https://github.com/bbottema/simple-java-mail/issues/836): repeated CLI builder options retain their separate arguments and command-line
  order, preserving recipient and attachment additions as well as replacement and clear/reset behavior.
- [#837](https://github.com/bbottema/simple-java-mail/issues/837): unnamed attachments without a Content-Type header retain the existing
  `UnknownAttachment` fallback instead of aborting an otherwise readable MIME/EML import.

- [#828](https://github.com/bbottema/simple-java-mail/issues/828): eager MIME attachment and calendar extraction close the streams they open,
  retaining read causes and suppressed close failures while preserving borrowed input ownership.
- [#829](https://github.com/bbottema/simple-java-mail/issues/829): role-less visible recipients default to To and survive copying, completion and
  MIME rendering without changing supplied Recipient values or From/Reply-To roles.
- [#830](https://github.com/bbottema/simple-java-mail/issues/830): reject distinct pool-property aliases resolving to one UUID instead of silently
  discarding settings or locks. Keep each cluster's settings under one alias.
- [#834](https://github.com/bbottema/simple-java-mail/issues/834): managed DKIM/S/MIME/PKCS12 content reads use `MailException/PREPARATION` for known
  I/O failures, retaining causes, suppressed close failures and supplied-stream ownership.
- [#833](https://github.com/bbottema/simple-java-mail/issues/833): required S/MIME configuration setters reject null before changing an earlier
  protection choice. Use the named signing/encryption clear methods for removal; optional algorithm defaults remain unchanged.

- [#826](https://github.com/bbottema/simple-java-mail/issues/826): standalone `BatchTransportExecutor.shutdown()` and `shutdownNow()` return
  independent completion views. Cancelling, timing out or completing one view no longer changes actual cleanup, another caller's result or what `close()` waits for.
- [#827](https://github.com/bbottema/simple-java-mail/issues/827): standalone batch callbacks and inline completion handlers reject blocking
  self-close before shutdown starts, avoiding an indefinite wait. Initiate shutdown without waiting there and close from the application owner;
  see the [migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#async-shutdown).

- [#821](https://github.com/bbottema/simple-java-mail/issues/821): attachment convenience reads consistently report opening, reading and closing
  I/O failures as `MailException` with kind `PREPARATION`, preserving the original cause and suppressed close failures. Replace
  `getDataSourceInputStream()` with `openStream() throws IOException` for caller-owned streaming. Convenience readers no longer declare checked
  `IOException`; update affected catches and raw-stream calls using the [migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#attachment-reader-ownership).

- Recipient String address setters now extract a single embedded display name and mailbox, honoring explicit names in either setter order.
  Malformed input, groups and address lists remain intact for send-time validation; explicit address-only helpers keep their name-preserving behavior.
- Clearing read/return receipt requests now restores unset flags and addresses, allowing normal Email defaults and overrides again.
  Copying older snapshots still preserves explicit disabled requests. Receipt requests have no dedicated property keys.

- Copying an S/MIME-merged Email no longer appends its signed message's attachments and embedded images again. Repeated copies preserve intentional
  duplicate resources and never open their content streams.

- Forwarded messages in Email templates follow ordinary override/submitted/default precedence and suppression, without reading or copying their
  bodies during governance. Builder-entry Javadocs show the configured factory bootstrap rather than nonexistent static builder calls.

- Recipient-template suppression honors `ALL_RECIPIENTS` for To/Cc/Bcc without removing explicit recipients, delivery-recipient overrides or locks.
- [#768](https://github.com/bbottema/simple-java-mail/issues/768): repeated Email completion adds only missing template recipients, attachments and images, while preserving all supplied occurrences. The selected Mailer's defaults and overrides still apply; suppression survives completion and copying, and locks remain binding. Resource matching avoids reading borrowed content and leaves uncertain sources separate. See the [migration note](https://www.simplejavamail.org/migration-notes-10.0.0.html#repeated-email-completion).
- Email equality includes DKIM configuration and counts repeated attachment/image occurrences without reading their content.
- Connection tests reject work after Mailer shutdown starts, including asynchronous checks still waiting on an application-owned executor.
- [#788](https://github.com/bbottema/simple-java-mail/issues/788): Mailer and Session-property descriptions redact recognized secrets and show application objects by type. Session logging skips formatting when its SLF4J DEBUG output is off.
- Custom-header replacement and Email-template precedence treat differently capitalized names as the same header. Email equality accounts for
  duplicate recipient occurrences symmetrically while retaining its order-insensitive comparison.
- EML export failures retain their cause and identify the conversion operation instead of reporting an impossible internal state.
- [#822](https://github.com/bbottema/simple-java-mail/issues/822): ordinary protected-mail imports without the S/MIME module report unknown inspection
  facts instead of claiming plain, unsigned or unencrypted content. Recognizable headers retain the outer protection mode and original protected
  EML bytes; clearly plain input keeps its existing results. Explicit decryption still requires the module. See the migration guide.
- [#824](https://github.com/bbottema/simple-java-mail/issues/824): share lenient mailbox-list interpretation across Email conveniences, plural
  recipient builders and composed CLI recipient input. Quoted names, legacy separators and RFC group members preserve their intended mailboxes,
  order and local duplicate occurrences. Singular extraction retains plural/group source for configured validation instead of selecting its first
  mailbox, while exact-envelope input keeps its separate strict contract.

- Email copies retain delivery-recipient overrides, including recipient metadata and duplicate occurrences, without changing the visible headers.
- Recipient interpretation retains comment-only or whitespace-only source strings for normal sending validation instead of throwing an array-index error.
- Email copying preserves address-free receipt requests and explicit disabling; governance retains disabling through subsequent template application.
- Attachment convenience readers close the streams they open, including on failure. DKIM builder rendering no longer exposes private-key bytes.
- Pool sizes and durations are validated consistently across Mailer, cluster and standalone configuration, after applicable inheritance for size pairs.

- Caller-supplied Sessions now retain their connection baseline consistently, with or without an SJM strategy marker. Explicit connection
  builder choices and locks apply without importing unrelated defaults. Operational timeout inspection reports a nullable common configured
  connect/read/write value instead of claiming a default that the Session does not use; integrations must recompile and handle absence.

- Built Emails and recipient groups detach their metadata collections, including nested header values; supplied attachment/image arrays are
  copied. Builder/getter aliases no longer change earlier messages. Address-only recipient imports preserve configured names consistently.
  Explicit inbound S/MIME decryption requests now report a missing module instead of silently ignoring the request. See the migration guide.

- Email copies retain their choices to skip ordinary defaults/overrides, including per-field suppression. Earlier releases lost these choices while copying, which could reapply templates the original Email had excluded. See the [copying migration note](https://www.simplejavamail.org/migration-notes-10.0.0.html#copied-template-suppression).

- [#757](https://github.com/bbottema/simple-java-mail/issues/757): restored selected-member Email defaults, overrides and validation in clustered sends, including without failover. Destination preparation starts from the original Email; the invoking Mailer's ordinary templates no longer contaminate another member's submission. A second live Mailer sharing a Session or its Properties is rejected before it can replace the first owner's configuration. Individual async preparation now runs on executor execution, with consistent scheduling/preparation diagnostics. See the migration notes for applications depending on the previous behavior.

### Supporting Libraries

- Updated [Outlook Message Parser to 1.16.3](https://github.com/bbottema/outlook-message-parser/releases/tag/1.16.3), retaining null for absent source, creation and modification dates while preserving defensive copies for available dates ([#974](https://github.com/bbottema/simple-java-mail/issues/974)).

- Updated [SMTP Connection Pool to 4.5.0](https://github.com/simple-java-mail/smtp-connection-pool/releases/tag/4.5.0), [Clustered Object Pool to 4.4.0](https://github.com/bbottema/clustered-object-pool/releases/tag/4.4.0) and [Generic Object Pool to 2.6.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.6.0), retaining failed-lease waiter recovery and connection creation-age retirement. The SMTP pool preserves selected-provider OAuth username resolution under [#966](https://github.com/bbottema/simple-java-mail/issues/966) and supplies explicit per-registration authentication for [#967](https://github.com/bbottema/simple-java-mail/issues/967). Mailer integrates their cancellable claim and lease-abort contracts under [#726](https://github.com/bbottema/simple-java-mail/issues/726), and selects a destination before borrowing its connection for [#751](https://github.com/bbottema/simple-java-mail/issues/751). Finite candidate traversal, claim-scoped connection observations and deferred background top-up support coordinated connection failover under [#755](https://github.com/bbottema/simple-java-mail/issues/755). Fully retired cluster metadata can now be released after disposal, avoiding retention across repeated Mailer creation and closure.

- [#989](https://github.com/bbottema/simple-java-mail/issues/989) builds on [SMTP Connection Pool 5.2.0](https://github.com/simple-java-mail/smtp-connection-pool/releases/tag/5.2.0), [Clustered Object Pool 5.2.0](https://github.com/bbottema/clustered-object-pool/releases/tag/5.2.0), and [Generic Object Pool 2.9.0](https://github.com/bbottema/generic-object-pool/releases/tag/2.9.0). The pool releases keep startup, retirement and exceptional cleanup working across all layers. Waiting sends reconsider eligible destinations when cluster membership changes or a server is due for a recheck. An immediate claim can still open or validate a connection within the send deadline.

### Maintenance

- Configuration loaders reject missing required source, map, Properties, path and classloader references before registration, preserving earlier choices and lazy source reads.

- Completed inspection and optional-choice clearing on reviewed security/policy builders, added debug-output companions, and expanded API/Javadoc guards.

- [#764](https://github.com/bbottema/simple-java-mail/issues/764): added problem-led Tactical/Strategic Patterns navigation and runnable examples for jobs, events, workflows, restartable batches, protected documents and received feedback. Additional Docker paths exercise RelayDesk, Polar Meridian and non-SMTP CustomMailer handoff; an optional AWS worker combines SJM with SES through Terraform or CloudFormation. Curated reference links lead directly to useful demonstrations. Applications own persistence and business decisions; SJM supplies mail construction, submission evidence and delivery-report interpretation.

- [#747](https://github.com/bbottema/simple-java-mail/issues/747): added a reproducible SMTP conformance runner with pinned Postfix/Exim fixtures, independent protected-content checks and sanitized CI evidence. Restored the embedded SMTP/SOCKS integration tests to ordinary verification. Part of [#722](https://github.com/bbottema/simple-java-mail/issues/722).
- [#749](https://github.com/bbottema/simple-java-mail/issues/749): reduced content-inspection copying and per-byte stream overhead, cached mail-adapter discovery per application class loader, and removed redundant MIME-provider availability lookups. Content checks, SIZE preflight and per-operation adapter behavior remain enabled.
- [#736](https://github.com/bbottema/simple-java-mail/issues/736): made the CLI's runtime Javadoc cache safe to repopulate from concurrent daemon requests after an API change invalidates generated metadata.
- Fixed generated API Javadoc packaging for the multi-release source layout; Javadoc errors now fail the build.

## [v9.3.0](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.0) - [v9.3.1](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.1) - [v9.3.2](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.2) - [v9.3.3](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.3) - [v9.3.4](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.4) - [v9.3.5](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.5) - [v9.3.6](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.6) - [v9.3.7](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.7) - [v9.3.8](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.8) - [v9.3.9](https://github.com/bbottema/simple-java-mail/releases/tag/9.3.9) - [Maven Central](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/9.3.9/)

- **v9.3.9:** [#869](https://github.com/bbottema/simple-java-mail/issues/869): **Outlook embedded-image filenames:** preserve the original filename separately from the Content-ID when importing MSG files, including EML export and the existing HTML image references.
- **v9.3.9:** [#868](https://github.com/bbottema/simple-java-mail/issues/868): **Module documentation links:** correct inherited module project URLs in published Maven metadata to point to existing documentation pages.
- **v9.3.8:** [#820](https://github.com/bbottema/simple-java-mail/issues/820): **Persisted CLI Javadoc-cache reuse:** fixed serialization of Therapi's unmodifiable collections so CLI help reuses the packaged documentation cache instead of silently rebuilding it for each process. Old or damaged caches still fall back to embedded Javadocs; CLI options are unchanged.
- **v9.3.7:** **Java 8-compatible dependency and publishing maintenance:** updated SLF4J API to 2.0.20 ([#771](https://github.com/bbottema/simple-java-mail/pull/771)), Kryo to 5.7.1 ([#772](https://github.com/bbottema/simple-java-mail/pull/772)), SpotBugs annotations to 4.10.5 ([#773](https://github.com/bbottema/simple-java-mail/pull/773)), and Central Publishing Maven Plugin to 0.12.0 ([#770](https://github.com/bbottema/simple-java-mail/pull/770)).
- **v9.3.6:** **Java 8-compatible build-tool maintenance:** updated Maven Compiler Plugin to 3.16.0 ([#728](https://github.com/bbottema/simple-java-mail/pull/728)), Maven Surefire Plugin to 3.6.0 ([#731](https://github.com/bbottema/simple-java-mail/pull/731)), Exec Maven Plugin to 3.6.4 ([#744](https://github.com/bbottema/simple-java-mail/pull/744)), and Maven Install/Deploy Plugins to 3.2.0 ([#745](https://github.com/bbottema/simple-java-mail/pull/745), [#746](https://github.com/bbottema/simple-java-mail/pull/746)); adapted Java 9+ module compilation to the compiler's automatic module patching.
- **v9.3.5:** [#743](https://github.com/bbottema/simple-java-mail/issues/743): **Connection creation-age retirement:** added optional creation-age expiration across Mailer, standalone batch, property, Spring, and CLI configuration. It remains disabled unless a positive duration is supplied; per-cluster settings can inherit or override it, and only available connections become eligible for asynchronous retirement.
- **v9.3.5:** **Java 8-compatible dependency maintenance:** updated JMail to 2.2.2 ([#729](https://github.com/bbottema/simple-java-mail/pull/729)), Lombok to 1.18.48 ([#730](https://github.com/bbottema/simple-java-mail/pull/730)), and SLF4J API to 2.0.19 ([#732](https://github.com/bbottema/simple-java-mail/pull/732)).
- **v9.3.4:** [#724](https://github.com/bbottema/simple-java-mail/issues/724): **Pooled send recovery:** attempts already waiting for a connection now resume after another attempt fails and invalidates its connection.
- **v9.3.3:** [#720](https://github.com/bbottema/simple-java-mail/issues/720): **Thread-safe optional-module loading:** concurrent first use now initializes and reuses one module instance.
- **v9.3.3:** **Java 8-compatible dependency maintenance:** updated JMail to 2.2.1 ([#719](https://github.com/bbottema/simple-java-mail/pull/719)) and SpotBugs annotations to 4.10.4 ([#717](https://github.com/bbottema/simple-java-mail/pull/717)), while retaining Simple Java Mail's validation when no general address validator is supplied.
- **v9.3.2:** [#702](https://github.com/bbottema/simple-java-mail/issues/702): **Recipient address clarity:** renamed the misleading `oneOrMoreAddresses` implementation parameter and validation label to `address`; `RecipientBuilder` builds one recipient, while `RecipientsBuilder` accepts comma- or semicolon-delimited address lists.
- **v9.3.1:** **Java 8-compatible JPMS build-tool maintenance:** updated Maven Antrun Plugin from 3.1.0 to 3.2.0 ([#700](https://github.com/bbottema/simple-java-mail/pull/700)) and Maven Dependency Plugin from 3.8.1 to 3.11.0 ([#701](https://github.com/bbottema/simple-java-mail/pull/701)).
- **v9.3.0:** [#698](https://github.com/bbottema/simple-java-mail/issues/698): **Standalone batch-module API:** added `BatchTransportExecutor` for applications that build their own Jakarta Mail messages but want clustered or exact-Session callbacks, futures, automatic connection release/invalidation, and deterministic lifecycle management.

### Supporting Libraries

- **v9.3.7 — smtp-connection-pool 4.4.0:** [#769](https://github.com/bbottema/simple-java-mail/pull/769): pulls in clustered-object-pool 4.3.0 and generic-object-pool 2.6.0, adding upstream destination-selection and connection-observation APIs while preserving Simple Java Mail's existing pooling configuration.
- **v9.3.6 — utils-mail-dkim 3.3.1:** [#765](https://github.com/bbottema/simple-java-mail/issues/765): corrects Unicode MIME body hashing and byte counts, header canonicalization, Ed25519 signatures and DNS keys, concurrent signing, and DNS cache handling through the existing API.
- **v9.3.6 — utils-mail-smime 2.3.13:** [#765](https://github.com/bbottema/simple-java-mail/issues/765): preserves MIME content and SMTP options, rejects signatures with no signers or invalid signers, repairs RSA-OAEP SHA-224 and key initialization, and corrects its automatic module name to `org.simplejavamail.utils.mail.smime`.
- **v9.3.5 — smtp-connection-pool 4.2.0:** pulls in clustered-object-pool 4.1.1 and generic-object-pool 2.5.1, adds creation-age expiration, and ensures failed connection preparation closes the transport, preserves a secondary close failure for diagnostics, and never reuses the failed transport.
- **v9.3.4 — smtp-connection-pool 4.0.2:** consumes the waiting-claim recovery fix through clustered-object-pool 4.0.4 and generic-object-pool 2.4.3. No API or configuration changes are needed.
- **v9.3.0 — smtp-connection-pool 4.0.1:** adopted the explicit `SmtpTransportLease` contract used by both the standalone facade and the existing Simple Java Mail `Mailer` integration. The complete generic, clustered, SMTP, and batch dependency chain now publishes stable JPMS automatic module names. The Jakarta `smtppool` provider remains a parallel choice and must not be nested beneath the batch-owned pool.

## [v9.2.0](https://github.com/bbottema/simple-java-mail/releases/tag/9.2.0) - [Maven Central](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/9.2.0/)

- [#692](https://github.com/bbottema/simple-java-mail/issues/692): added refresh-aware OAuth2 access-token providers for long-lived Mailers.
- [#691](https://github.com/bbottema/simple-java-mail/issues/691): routed all asynchronous send failures through the returned `CompletableFuture`.
- [#690](https://github.com/bbottema/simple-java-mail/issues/690): made serialized emails preserve send-ready content and fail clearly when pre-9.2 streams lack resource data.
- [#689](https://github.com/bbottema/simple-java-mail/issues/689): moved governance opt-outs after email starters and removed the faulty pre-start methods.
- [#685](https://github.com/bbottema/simple-java-mail/issues/685): corrected extra Jakarta Mail property precedence to system properties, environment variables, then property files.
- [#684](https://github.com/bbottema/simple-java-mail/issues/684): corrected the S/MIME configuration example to use a valid message-content cipher.
- [#683](https://github.com/bbottema/simple-java-mail/issues/683): moved CLI-only recipient parsing out of `EmailPopulatingBuilder` without changing CLI behavior.
- [#680](https://github.com/bbottema/simple-java-mail/issues/680): made S/MIME signature status represent only verification that actually occurred and preserve failed combined results.
- [#679](https://github.com/bbottema/simple-java-mail/issues/679): rejected DKIM configurations that exclude the mandatory `From` header.
- [`55586ee6`](https://github.com/bbottema/simple-java-mail/commit/55586ee6f0836d0277f4a85beb267f0089d2ed22): added explicit `file:` and `base64:` DKIM private-key sources while preserving unprefixed values.
- [#678](https://github.com/bbottema/simple-java-mail/issues/678): contained embedded-image auto-resolution within configured file, classpath, and URL bases.
- [#677](https://github.com/bbottema/simple-java-mail/issues/677): replaced trust-all TLS defaults with the JVM trust store while retaining hostname verification.
- [#676](https://github.com/bbottema/simple-java-mail/issues/676): bound the authenticated SOCKS bridge to JVM loopback instead of wildcard interfaces.

See the [9.2 migration guide](https://www.simplejavamail.org/migration-notes-9.2.0.html) for changes requiring source or configuration updates.

[v9.1.0](https://github.com/bbottema/simple-java-mail/releases/tag/9.1.0) - [v9.1.8](https://github.com/bbottema/simple-java-mail/releases/tag/9.1.8) - [Maven Central](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/9.1.8/)

> **Spring-module notice:** Versions 9.0.0 through 9.1.5 package test application settings that can override an application's YAML configuration and prevent SMTP connections. If you use `spring-module`, upgrade to 9.1.6 or later.

> **CLI recipient notice:** Versions 9.0.0 through 9.1.6 cannot combine TO, CC, and BCC recipients in one CLI command. Repeated `--email:withRecipients` options are merged and rejected. Upgrade to 9.1.7 or later.

- **v9.1.8:** [#686](https://github.com/bbottema/simple-java-mail/issues/686): **Custom-session proxy routing:** `usingSession(session).withProxy(...)` now updates the intended `mail.smtp.socks.*` route while leaving the rest of the caller's session configuration untouched.
- **v9.1.8:** [#687](https://github.com/bbottema/simple-java-mail/issues/687): **SMTPS through SOCKS:** removed the obsolete restriction that rejected SOCKS proxying for implicit-TLS SMTP connections.
- **v9.1.8:** [#696](https://github.com/bbottema/simple-java-mail/issues/696), [#697](https://github.com/bbottema/simple-java-mail/issues/697): **Connection-pool resets:** the max-size and claim-timeout reset methods now restore their own settings without changing the core size or connection expiry.
- **v9.1.7:** [#682](https://github.com/bbottema/simple-java-mail/issues/682): **Dedicated CLI recipient options:** restore independent `--email:to`, `--email:cc`, and `--email:bcc` options so one command can combine all three recipient types.
- **v9.1.6:** [#681](https://github.com/bbottema/simple-java-mail/issues/681): **Spring configuration isolation:** stop packaging the Spring test `application.properties` in `spring-module`. Sample local-bind, SMTP client-hostname, transfer-encoding, and other test values can no longer override an application's YAML configuration or break SMTP connections.
- **v9.1.5:** [#674](https://github.com/bbottema/simple-java-mail/issues/674), [#675](https://github.com/bbottema/simple-java-mail/issues/675): **SOCKS5 domain framing:** place the port after the UTF-8-encoded domain bytes and decode domain replies after their length octet, fixing internationalized-host requests and reply diagnostics.
- **v9.1.4:** [#669](https://github.com/bbottema/simple-java-mail/issues/669), [#670](https://github.com/bbottema/simple-java-mail/issues/670): **EML file stream ownership:** close streams created internally by the `File`-based EML conversion overloads after synchronous parsing, while leaving caller-provided `InputStream` ownership unchanged.
- **v9.1.4:** **Java 8-compatible dependency and release-tool maintenance:** updated SpotBugs annotations to 4.10.3 ([#671](https://github.com/bbottema/simple-java-mail/pull/671)), the Central Publishing Maven Plugin to 0.11.0 ([#672](https://github.com/bbottema/simple-java-mail/pull/672)), and Objenesis to 3.6 ([#673](https://github.com/bbottema/simple-java-mail/pull/673)).
- **v9.1.3:** [#668](https://github.com/bbottema/simple-java-mail/issues/668): **New Outlook inline images:** updated `outlook-message-parser` to 1.16.2 so native-HTML-only `.msg` files match inline `cid:` images correctly and trailing NUL terminators no longer leak into attachment metadata.
- **v9.1.2:** **Dependency and Java 8-compatible build-tool maintenance:** updated JMail to 2.2.0 ([#663](https://github.com/bbottema/simple-java-mail/pull/663)), Exec Maven Plugin to 3.6.3 ([#664](https://github.com/bbottema/simple-java-mail/pull/664)), Maven Enforcer Plugin to 3.6.3 ([#665](https://github.com/bbottema/simple-java-mail/pull/665)), and Maven JAR Plugin to 3.5.1 ([#667](https://github.com/bbottema/simple-java-mail/pull/667)).
- **v9.1.1:** **Java 8 build-tool maintenance** ([#662](https://github.com/bbottema/simple-java-mail/pull/662)): updated annotations and Maven compiler, JAR, OSGi bundle, and Karaf tooling to Java 8-compatible versions, with Dependabot guards against newer-Java-only upgrade lines.
- **v9.1.0:** [#653](https://github.com/bbottema/simple-java-mail/issues/653): a configurable SMTP client hostname for the `EHLO` / `HELO` command.
- **v9.1.0:** [#654](https://github.com/bbottema/simple-java-mail/issues/654): SMTP submission receipts for reading the server acceptance response after a send.
- **v9.1.0:** No breaking changes; existing `sendMail(...)` behavior is unchanged.


[v9.0.0](https://github.com/bbottema/simple-java-mail/releases/tag/9.0.0) - [v9.0.4](https://github.com/bbottema/simple-java-mail/releases/tag/9.0.4) - [Maven Central](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/9.0.4/)

> **Spring-module notice:** Versions 9.0.0 through 9.1.5 package test application settings that can override an application's YAML configuration and prevent SMTP connections. If you use `spring-module`, upgrade to 9.1.6 or later.

#### The Short Version ####

**Simple Java Mail has been going strong-ish for about 20 years**, and **9.0.0** rolls *roughly two years of backlog* into a new major release.

```
simple-java-mail
└── outlook-message-parser
    └── rtf-to-html
└── java-utils-mail-dkim
└── java-utils-mail-smime
└── smtp-connection-pool
    └── clustered-object-pool
        └── generic-object-pool
└── java-socks-proxy-server
```

Across Simple Java Mail and the supporting libraries that keep the stack moving, **more than 100 GitHub issues and PRs** were reviewed, fixed, merged, or closed while keeping the project **Java 8-compatible**.

**Major features:** the dedicated recipient builder API, per-recipient S/MIME certificates, first-class Delivery Status Notification support, pre-encoded attachment and embedded-image sending, mailer-level DKIM defaults, and simple batch/open-connection sending without the batch module.
**Enhancements:** broader Outlook conversion metadata, MIME resource handling, content-transfer encoding control, debug routing, local SMTP bind configuration, batch cluster configuration, and Java module support.

#### Migration Note ####

**This is a breaking major release.** The old recipient-addition method jungle has been cleaned up in favor of the **recipient builder API**, so code that relied on the removed recipient overloads needs to migrate. Start with the [9.0 migration notes](https://www.simplejavamail.org/migration-notes-9.0.0.html) before upgrading.

#### Major Features ####

- **v9.0.0:** [#613](https://github.com/bbottema/simple-java-mail/issues/613): **Recipient builder API:** added dedicated builders for constructing single recipients and recipient collections.
- **v9.0.0:** [#297](https://github.com/bbottema/simple-java-mail/issues/297): **Per-recipient S/MIME certificates:** enabled encrypted mail for multiple recipients with different certificates.
- **v9.0.0:** [#574](https://github.com/bbottema/simple-java-mail/issues/574): **Delivery Status Notification (DSN):** added first-class DSN configuration.
- **v9.0.0:** [#573](https://github.com/bbottema/simple-java-mail/issues/573): **Pre-encoded resources:** added pre-encoded attachment and embedded-image APIs.
- **v9.0.0:** [#196](https://github.com/bbottema/simple-java-mail/issues/196): **Mailer-level DKIM defaults:** added default DKIM signing configuration so DKIM can be configured once per `Mailer`.
- **v9.0.0:** [#569](https://github.com/bbottema/simple-java-mail/issues/569): **Simple batch and open-connection sending:** added `sendMailsInSimpleBatch(...)` for sequential batch work without the batch module and `withOpenConnection(...)` for callback-scoped reuse of a single SMTP connection.

#### Enhancements ####

- **v9.0.2:** [#645](https://github.com/bbottema/simple-java-mail/issues/645): **Outlook last-modifier metadata:** exposed `PR_LAST_MODIFIER_NAME` / `0x3FFA` as `OutlookMessageData#getLastModifierName()` without treating it as sender identity.
- **v9.0.0:** [#614](https://github.com/bbottema/simple-java-mail/issues/614): **Outlook conversion metadata:** added explicit result APIs for inspecting source `.msg` headers and metadata without copying structural headers into converted emails, resolving [#609](https://github.com/bbottema/simple-java-mail/issues/609).
- **v9.0.0:** [#605](https://github.com/bbottema/simple-java-mail/issues/605): **Per-body content-transfer encoding:** added `Content-Transfer-Encoding` configuration for plain text, HTML, and calendar content.
- **v9.0.0:** [#566](https://github.com/bbottema/simple-java-mail/issues/566), [#597](https://github.com/bbottema/simple-java-mail/issues/597), [#602](https://github.com/bbottema/simple-java-mail/issues/602), [#607](https://github.com/bbottema/simple-java-mail/issues/607): **MIME resource `Content-ID` handling:** improved explicit IDs, parsed embedded images, and generated fallback IDs.
- **v9.0.0:** [#589](https://github.com/bbottema/simple-java-mail/issues/589): **Jakarta Mail debug output:** added configurable debug output routing.
- **v9.0.0:** [#568](https://github.com/bbottema/simple-java-mail/issues/568): **Local SMTP bind address:** added configuration for multi-IP SMTP hosts.
- **v9.0.0:** [#565](https://github.com/bbottema/simple-java-mail/issues/565), [#618](https://github.com/bbottema/simple-java-mail/issues/618): **Batch cluster configuration:** fixed Java API cluster configuration and added property-defined cluster configurations for property-file and Spring-configured clustered sending.
- **v9.0.0:** [#572](https://github.com/bbottema/simple-java-mail/issues/572), [#571](https://github.com/bbottema/simple-java-mail/issues/571): **S/MIME conversion leniency:** tolerate unsupported S/MIME payloads during Outlook conversion and preserve parsed email content when signature verification fails.
- **v9.0.0:** [#606](https://github.com/bbottema/simple-java-mail/issues/606): **MIME type sanitizing:** sanitize malformed resource MIME types before generating attachment and embedded-image headers.
- **v9.0.0:** [#541](https://github.com/bbottema/simple-java-mail/issues/541): **Resource headers:** removed the non-standard `filename` parameter from resource `Content-Type` headers; filenames remain available through `Content-Disposition`.
- **v9.0.0:** [#265](https://github.com/bbottema/simple-java-mail/issues/265), [#237](https://github.com/bbottema/simple-java-mail/issues/237): **Java module support:** added Java 9 module descriptors to the core and facade jars so modular applications can require `org.simplejavamail` directly.

#### Fixes and Compatibility ####

- **v9.0.4:** [#652](https://github.com/bbottema/simple-java-mail/issues/652): **RFC 2047 address validation:** reject encoded-word syntax inside address specs during validation while keeping encoded display names valid.
- **v9.0.3:** [#651](https://github.com/bbottema/simple-java-mail/issues/651): **Outlook plain-text RTF rendering:** preserved line breaks without exposing browser-default `<pre>` styling in converted HTML.
- **v9.0.0:** [#615](https://github.com/bbottema/simple-java-mail/issues/615): **Async test connections:** fixed `MailerGenericBuilder.async()` so no-arg `testConnection()` uses the configured async default.
- **v9.0.0:** [#611](https://github.com/bbottema/simple-java-mail/issues/611): **SMTPS custom SSL socket factories:** fixed custom SSL socket factory configuration for SMTPS mailers.
- **v9.0.0:** [#535](https://github.com/bbottema/simple-java-mail/issues/535): **Async failure reporting:** let async send and connection-test failures surface through the returned `CompletableFuture` without duplicate framework error logs.
- **v9.0.0:** [#583](https://github.com/bbottema/simple-java-mail/issues/583): **Java 25 CLI startup:** fixed CLI startup on Java 25.
- **v9.0.0:** [#616](https://github.com/bbottema/simple-java-mail/issues/616): **CLI optional-argument detection:** removed the runtime JetBrains annotation fork from CLI optional-argument detection.
- **v9.0.0:** **Standalone CLI command cleanup:** `send`, `connect`, and `validate` now wait for command work and close mailer resources, preventing batch-module resources from keeping the process alive.

#### Dependency and Supporting-Library Updates ####

- **v9.0.3:** **Angus runtime alignment:** bumped Angus Mail to 2.0.5 and added Angus Activation 2.0.3.
- **v9.0.3:** **Logging dependencies:** bumped Log4j from 2.25.4 to 2.26.1.
- **v9.0.2:** **Jakarta API alignment:** bumped Jakarta Mail API to 2.1.5 and Jakarta Activation API to 2.1.4.
- **v9.0.0:** **Core dependency maintenance:** bumped JMail to 2.1.0 ([#634](https://github.com/bbottema/simple-java-mail/pull/634)), commons-io to 2.22.0 ([#579](https://github.com/bbottema/simple-java-mail/pull/579), [#627](https://github.com/bbottema/simple-java-mail/pull/627)), Kryo to 5.6.2 ([#586](https://github.com/bbottema/simple-java-mail/pull/586)), SubEthaSMTP to 7.2.2 ([#593](https://github.com/bbottema/simple-java-mail/pull/593), [#632](https://github.com/bbottema/simple-java-mail/pull/632)), Angus Mail to 2.0.4 ([#604](https://github.com/bbottema/simple-java-mail/pull/604)), Objenesis to 3.5 ([#580](https://github.com/bbottema/simple-java-mail/pull/580), [#635](https://github.com/bbottema/simple-java-mail/pull/635)), Lombok to 1.18.46 ([#636](https://github.com/bbottema/simple-java-mail/pull/636)), AssertJ Core to 3.27.7 ([#622](https://github.com/bbottema/simple-java-mail/pull/622)), and SpotBugs annotations to 4.10.2 ([#629](https://github.com/bbottema/simple-java-mail/pull/629)).
- **v9.0.0:** **Logging dependencies:** aligned Log4j to 2.25.4 ([#624](https://github.com/bbottema/simple-java-mail/pull/624)) and SLF4J API to 2.0.18 ([#631](https://github.com/bbottema/simple-java-mail/pull/631)), keeping the Log4j bridge on `log4j-slf4j2-impl` for SLF4J 2.x.

##### Supporting Libraries #####

- **v9.0.3:** **`outlook-message-parser` 1.16.1 / `rtf-to-html` 2.0.2:** fixed browser-default `<pre>` styling in Outlook plain-text RTF conversion ([#651](https://github.com/bbottema/simple-java-mail/issues/651)).
- **v9.0.2:** **`outlook-message-parser` 1.16.0:** added source last-modifier metadata used by `OutlookMessageData#getLastModifierName()`.
- **v9.0.0:** **`utils-mail-dkim` 3.3.0:** added configurable DNS provider URL support for DKIM domain-key TXT lookups, fixed the published automatic module name, and kept packaged artifacts free of JaCoCo probes.
- **v9.0.0:** **`clustered-object-pool` 4.0.1** ([#6](https://github.com/bbottema/clustered-object-pool/issues/6)): added cluster-specific Java configuration for pool defaults, claim timeout, and load balancing.
- **v9.0.0:** **`smtp-connection-pool` 3.0.1** ([#8](https://github.com/simple-java-mail/smtp-connection-pool/issues/8)): pulled in `clustered-object-pool` 4.0.1 so the batch-module fix for [#565](https://github.com/bbottema/simple-java-mail/issues/565) can keep connection-pool defaults per cluster key.
- **v9.0.0:** **`smtp-connection-pool` 3.0.0:** made clustered SMTP pools generic over their cluster-key type and kept already-unusable connections from surfacing as generic pool error logs during transport close.
- **v9.0.0:** **`java-socks-proxy-server` 4.2.0:** updated SOCKS live tests to use dynamic proxy ports instead of fixed ports.
- **v9.0.0:** **`outlook-message-parser` 1.15.0:** improved Outlook `.msg` conversion by preserving nested message attachment metadata, fixing sent-date extraction ([#534](https://github.com/bbottema/simple-java-mail/issues/534)), fixing recipient bucket parsing ([#504](https://github.com/bbottema/simple-java-mail/issues/504)), broadening S/MIME detection, improving RTF-only body conversion ([#576](https://github.com/bbottema/simple-java-mail/issues/576)), and updating Apache POI.

##### Build and Test Maintenance #####

- **v9.0.3:** **Build maintenance:** bumped Maven Source Plugin to 3.4.0, NotNull Instrumenter Maven Plugin to 1.1.1, and Mycila License Maven Plugin to 4.6.
- **v9.0.2:** **Build maintenance:** bumped Maven Assembly Plugin to 3.8.0 and Nexus Staging Maven Plugin to 1.7.0, and extended Dependabot guards for Java 11-only plugin lines.
- **v9.0.1:** **Release packaging:** restored generated license headers in published source JARs and enabled publication of the standalone CLI ZIP and TAR classifier artifacts.
- **v9.0.0:** **Build plugins and test stack:** bumped Maven Surefire Plugin to 3.5.6 ([#592](https://github.com/bbottema/simple-java-mail/pull/592), [#625](https://github.com/bbottema/simple-java-mail/pull/625)), Maven Clean Plugin to 3.5.0 ([#626](https://github.com/bbottema/simple-java-mail/pull/626)), Appassembler Maven Plugin to 2.1.0 ([#581](https://github.com/bbottema/simple-java-mail/pull/581)), Exec Maven Plugin to 3.5.0 ([#582](https://github.com/bbottema/simple-java-mail/pull/582)), Maven Deploy Plugin to 3.1.4 ([#619](https://github.com/bbottema/simple-java-mail/pull/619)), Maven Install Plugin to 3.1.4 ([#639](https://github.com/bbottema/simple-java-mail/pull/639)), Maven Javadoc Plugin to 3.12.0 ([#637](https://github.com/bbottema/simple-java-mail/pull/637)), Maven GPG Plugin to 3.2.8 ([#621](https://github.com/bbottema/simple-java-mail/pull/621)), and JaCoCo Maven Plugin to 0.8.15 ([#638](https://github.com/bbottema/simple-java-mail/pull/638)); aligned JUnit Platform/Jupiter at 1.14.4/5.14.4 while preserving Java 8 compatibility ([#596](https://github.com/bbottema/simple-java-mail/pull/596), [#633](https://github.com/bbottema/simple-java-mail/pull/633)); kept JUnit Pioneer on 1.9.1 because 2.x is Java 11 bytecode ([#630](https://github.com/bbottema/simple-java-mail/pull/630)); added Java 8 Dependabot guards; and replaced live embedded-image URL tests with deterministic local coverage ([#617](https://github.com/bbottema/simple-java-mail/issues/617)).


v8.12.0 - [v8.12.6](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.12.6/)

- v8.12.6 (18-April-2025): [#595](https://github.com/bbottema/simple-java-mail/issues/595): [bug] Spring configuration - fix support for simplejavamail.extraproperties
- v8.12.5 (05-March-2025): Bumped PATCH versions of various dependencies ([#553](https://github.com/bbottema/simple-java-mail/issues/553), [#554](https://github.com/bbottema/simple-java-mail/issues/554), [#555](https://github.com/bbottema/simple-java-mail/issues/555), [#562](https://github.com/bbottema/simple-java-mail/issues/562), [#567](https://github.com/bbottema/simple-java-mail/issues/567))
- v8.12.4 (12-December-2024): [#558](https://github.com/bbottema/simple-java-mail/issues/558): [bug] Mailer.close() exception because it attempts to shutdown batch-module connection pools, even if not available on the classpath
- v8.12.3 (25-November-2024): [#563](https://github.com/bbottema/simple-java-mail/issues/563): [enhancement] Add getter for Authenticated SOCKS server port
- v8.12.2 (05-October-2024): [#552](https://github.com/bbottema/simple-java-mail/issues/552): [bug] support iCalendar events with METHOD defined in body instead of Content-Type
- v8.12.1 (02-October-2024): [#533](https://github.com/bbottema/simple-java-mail/issues/533): [maintenance] Bump com.github.therapi:therapi-runtime-javadoc-scribe from 0.13.0 to 0.15.0
- v8.12.1 (02-October-2024): [#532](https://github.com/bbottema/simple-java-mail/issues/532): [maintenance] Bump com.sanctionco.jmail:jmail from 1.4.1 to 1.6.3
- v8.12.1 (02-October-2024): [#531](https://github.com/bbottema/simple-java-mail/issues/531): [maintenance] Bump com.github.bbottema:java-socks-proxy-server from 4.0.0 to 4.1.2
- v8.12.1 (02-October-2024): [#528](https://github.com/bbottema/simple-java-mail/issues/528): [maintenance] Bump com.github.davidmoten:subethasmtp from 7.0.1 to 7.1.1
- v8.12.1 (02-October-2024): [#522](https://github.com/bbottema/simple-java-mail/issues/522): [maintenance] Bump jakarta.annotation:jakarta.annotation-api from 1.3.5 to 3.0.0
- v8.12.0 (26-September-2024): [#550](https://github.com/bbottema/simple-java-mail/issues/550): [bug] Environment variables are not being loaded properly
- v8.12.0 (26-September-2024): [#538](https://github.com/bbottema/simple-java-mail/issues/538): [bug] System properties are only read if configuration file exists in class path
- v8.12.0 (26-September-2024): [#546](https://github.com/bbottema/simple-java-mail/issues/546): [Enhancement] Trim whitespace in encoder values for Content-Encoding


v8.11.0 - [v8.11.3](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.11.3/)

- v8.11.3 (15-September-2024): [#543](https://github.com/bbottema/simple-java-mail/issues/543): [Enhancement] reduce log spam from the batch-module
- v8.11.2 (08-June-2024): [#530](https://github.com/bbottema/simple-java-mail/pull/530): [Bug] After converting Outlook .msg to EML, bullet lists have duplicate numbering HTML converted from RTF
- v8.11.1 (28-May-2024): [#529](https://github.com/bbottema/simple-java-mail/pull/529): Bump smtp-connection-pool from 2.3.2 to 2.3.3 which improves performance and fixes a rare ConcurrentModificationException
- v8.11.1 (28-May-2024): [#527](https://github.com/bbottema/simple-java-mail/pull/527): Bump org.slf4j:slf4j-api from 2.0.9 to 2.0.13
- v8.11.1 (28-May-2024): [#523](https://github.com/bbottema/simple-java-mail/pull/523): Bump org.jacoco:jacoco-maven-plugin from 0.8.5 to 0.8.12
- v8.11.0 (25-May-2024): [#526](https://github.com/bbottema/simple-java-mail/pull/526): When reading .msg files the RTF converted to HTML is garbled in some cases where the appropriate charset is not detected properly

NOTE: v8.11.0 contains many (minor) dependency updates to resolve CVE issues, including:
  - parent POM upgrade: Upgrades test dependencies as well as SLF4J versions
  - outlook-message-parser 1.13.2 -> 1.14.0
  - java-reflection 4.0.1 -> 4.0.2
  - smtp-connection-pool 2.3.1 -> 2.3.2
  - utils-mail-dkim 3.1.0 -> 3.2.0
  - jakarta.mail-api 2.1.2 -> 2.1.3
  - angus-mail 2.0.2 -> 2.0.3
  - therapi-runtime-javadoc 0.13.0 -> 0.15.0
  - kryo 5.0.0-RC1 -> 5.6.0
  - maven-assembly-plugin 3.1.0 -> 3.7.1 (only for the CLI module during build)


v8.10.0 - [v8.10.1](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.10.1/)

- v8.10.1 (04-May-2024): [#510](https://github.com/bbottema/simple-java-mail/pull/510): Update upstream dependency generic-object-pool, which solves a critical bug when there are exceptions during allocation
- v8.10.0 (30-April-2024): [#508](https://github.com/bbottema/simple-java-mail/pull/508): [enhancement+bug] Make EmailConverter API more consistent regarding Session parameter, don't use `Session.getDefaultInstance` anymore and fix bug where `emlToEmailBuilder` used `emlToMimeMessage`


[v8.9.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C8.9.0%7Cjar) (26-April-2024)

- [#507](https://github.com/bbottema/simple-java-mail/issues/507): [security] Update 3rd party dependencies to get rid of all currently known CVE issues (see issue for details)


v8.8.0 - [v8.8.4](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.8.4/)

- v8.8.4 (23-April-2024): [#506](https://github.com/bbottema/simple-java-mail/pull/506): [CVE] Upgrade utils-mail-smime dependency to 2.3.2, to resolve CVE issue in bouncycastle
- v8.8.3 (13-April-2024): [#502](https://github.com/bbottema/simple-java-mail/issues/502): [Bug] Message headers not treated with case insensitivity as per RFC, causing deviating headers to slip through the filters
- v8.8.2 (05-April-2024): [#495](https://github.com/bbottema/simple-java-mail/issues/495): Add config support for 'verifyingServerIdentity' with SMTP, also: since Angus 1.1.0 (8.6.0) server identity checks are on by default and can be countered by mailerBuilder.verifyingServerIdentity(false)
- v8.8.2 (05-April-2024): [#501](https://github.com/bbottema/simple-java-mail/issues/501): [dependency] Update outlook-message-parser dependency, which has improved support for X500 addresses
- v8.8.2 (05-April-2024): [#499 (fix)](https://github.com/bbottema/simple-java-mail/issues/499): [maintenance] Added missing finer-grained DKIM Spring Boot properties
- v8.8.1 (04-April-2024): [#500](https://github.com/bbottema/simple-java-mail/issues/500): [bug] Fix parsing addresses from headers in EML files, like a Disposition-Notification-To with umlaut
- v8.8.0 (22-March-2024): [#499](https://github.com/bbottema/simple-java-mail/issues/499): [Enhancement] Expose finer-grained DKIM configuration through the builder api and disable 'l-param' by default)

NOTE: release 8.8.0 changes the default for DKIM signing from 'l-param' true to false. If you rely on this feature, you need to enable it explicitly. Refer to the [DKIM documentation](https://www.simplejavamail.org/security.html#section-sending-dkim) for the update.


v8.7.0 - [v8.7.1](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.7.1/)

- v8.7.1 (20-March-2024): [#498](https://github.com/bbottema/simple-java-mail/issues/498): Make S/MIME algorithms configurable (signature algorithm for signing, key encapsulation and cipher algorithms for encryption)
- v8.7.1 (20-March-2024): [#497](https://github.com/bbottema/simple-java-mail/issues/497): Order of attachments is lost when converting a MimeMessage to an Email
- v8.7.0 (20-March-2024): don't use this version: versioning messed up

NOTE: this breaks the API for S/MIME related builder methods. Refer to the [S/MIME documentation](https://www.simplejavamail.org/security.html#section-sending-smime) for the new API.


v8.6.0 - [v8.6.3](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.6.3/)

- v8.6.3 (13-February-2024): [#491](https://github.com/bbottema/simple-java-mail/issues/491): [bug] Attachment body parts should separately parse Content-Disposition and ContentID, possible resulting in a downloadable attachment that is also embedded
- v8.6.2 (27-January-2024): [#493](https://github.com/bbottema/simple-java-mail/issues/493): [bug] don't require smime-module when adding collection of headers (also used when copying email)
- v8.6.1 (18-January-2024): [#487](https://github.com/bbottema/simple-java-mail/issues/487): Move header filtering from MimeMessageParser to EmailConverter, thereby enabling access to all parsed headers when using MimeMessageParser directly
- v8.6.1 (18-January-2024): [#489](https://github.com/bbottema/simple-java-mail/issues/489): Finished update to Angus Mail by updating activation dependency
- v8.6.0 (17-January-2024): [#489](https://github.com/bbottema/simple-java-mail/issues/489): Update to Angus Mail

NOTE: this release switches to Angus Mail which should be a transparent change, but if you encounter any issues, please report them.
      One known issue is that Angus, since 1.1.0, performs server identity checks by default, which was previously disabled for SMTP. If you encounter issues with this, you can disable it with `mailerBuilder.verifyingServerIdentity(false)` and starting from 8.8.2, this also works with SMTP transport strategy (see [#495](https://github.com/bbottema/simple-java-mail/issues/495)).


v8.5.0 - [v8.5.1](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.5.1/)

- v8.5.1 (15-December-2023): [#486](https://github.com/bbottema/simple-java-mail/issues/486): [dependency] Handle Outlook's Non-Standard S/MIME Signed Messages
- v8.5.0 (13-December-2023): [#484](https://github.com/bbottema/simple-java-mail/issues/484): [bug] Addresses passed as string are not always interpreted correctly


[v8.4.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C8.4.0%7Cjar) (12-December-2023)

- [#483](https://github.com/bbottema/simple-java-mail/issues/483): Enhancement: add native support for overriding envelope-level receiver(s)


v8.3.0 - [v8.3.5](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.3.5/)

- v8.3.5 (10-December-2023): [#482](https://github.com/bbottema/simple-java-mail/issues/482) Bug: 'IllegalArgumentException: emailAddressList is required' when  parsing mail with incorrect recipients from Outlook message
- v8.3.4 (08-December-2023): [#481](https://github.com/bbottema/simple-java-mail/issues/481) Enhancement: don't crash on invalid empty embedded images when parsing Outlook messages
- v8.3.3 (03-December-2023): [#477](https://github.com/bbottema/simple-java-mail/issues/477) Enhancement: Support Exchange proprietary addresses (X.500 DAP)
- v8.3.2 (26-November-2023): [#480](https://github.com/bbottema/simple-java-mail/issues/480) Bug: Multiple attachments with same name get the same Content-ID, causing them to refer to the same file content
- v8.3.1 (09-October-2023): [#440](https://github.com/bbottema/simple-java-mail/issues/440) Bug: names manually specified for embedded images are overridden and have extension added, breaking cid: references in HTML body
- v8.3.0 (09-October-2023): [#475](https://github.com/bbottema/simple-java-mail/issues/475) Enhancement: Add configuration metadata for Spring Boot application properties


[v8.2.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C8.2.0%7Cjar) (02-October-2023)

- [#473](https://github.com/bbottema/simple-java-mail/issues/473) Bugfix: Add missing support for multiple reply-to addresses


v8.1.0 - [v8.1.3](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.1.3/)

- v8.1.3 (14-July-2023): [#467](https://github.com/bbottema/simple-java-mail/issues/467) Security: Medium severity vulnerability is detected in org.bouncycastle transitive dependency
- v8.1.3 (14-July-2023): [#466](https://github.com/bbottema/simple-java-mail/issues/466) Maintenance: Let Mailer implement AutoCloseable, so it shuts down the connection pool automatically when disposed of by Spring
- v8.1.2 (23-June-2023): [#465](https://github.com/bbottema/simple-java-mail/issues/465) Regression bug #461: Simple Java Mail always requires DKIM/SMIME modules
- v8.1.1 (07-June-2023): [#461](https://github.com/bbottema/simple-java-mail/issues/461) Bugfix: Fixed MessageID not preserved when signing/encrypting with S/MIME and/or DKIM
- v8.1.0 (15-April-2023): [#458](https://github.com/bbottema/simple-java-mail/pull/458) Missing osgi headers (#288) and added support for Apache Karaf
- v8.1.0 (15-April-2023): [#288](https://github.com/bbottema/simple-java-mail/issues/288) Maintenance: missing OSGI package-exports from core-module


v8.0.0 - [v8.0.1](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/8.0.1/)

- v8.0.1 (30-April-2023): [#456](https://github.com/bbottema/simple-java-mail/issues/456): Enhancement: make Content-Transfer encoder detection more lenient, supporting more values from the wild
- v8.0.0 (08-March-2023): [#451](https://github.com/bbottema/simple-java-mail/issues/451): Feature: Make defaults and overrides a first class feature
- v8.0.0 (08-March-2023): [#452](https://github.com/bbottema/simple-java-mail/issues/452): Enhancement: with ".disableAllClientValidation(true)", also ignore errors from the completeness check
- v8.0.0 (08-March-2023): [#450](https://github.com/bbottema/simple-java-mail/issues/450): Bug: when using dispositionNotificationTo or returnReceiptTo mode, when the corresponding emails are not filled, it fails even though it should fall back to replyTo or From
- v8.0.0 (08-March-2023): [#449](https://github.com/bbottema/simple-java-mail/issues/449): Bug: IllegalArgumentException on parsing empty header name and value (when parsing Outlook message)
- v8.0.0 (08-March-2023): [#448](https://github.com/bbottema/simple-java-mail/issues/448): Bug: withEmailDefaults and withEmailOverrides does not work with CustomMailer
- v8.0.0 (08-March-2023): [#447](https://github.com/bbottema/simple-java-mail/issues/447): Enhancement: allow defaults/overrides to ignore individual fields (turn off for specific properties)
- v8.0.0 (08-March-2023): [#446](https://github.com/bbottema/simple-java-mail/issues/446): Enhancement: add missing defaults properties for DKIM

**This release changes how Email instances are built, or more specifically, when defaults and overrides are applied.
There are now overloaded build methods that provide similar behaviour as previous versions.**


v7.9.0 - [v7.9.1](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/7.9.1/)

- v7.9.1 (22-February-2023): [#444](https://github.com/bbottema/simple-java-mail/issues/444) Bugfix: encoded delimited recipients in EML not parsed properly
- v7.9.0 (21-February-2023): [#344](https://github.com/bbottema/simple-java-mail/issues/344) Enhancement: make DKIM signing more flexible by allowing header exclusions in DKIM signature


v7.8.0 - [v7.8.3](https://repo1.maven.org/maven2/org/simplejavamail/simple-java-mail/7.8.3/)

- v7.8.3 (21-February-2023): [#293](https://github.com/bbottema/simple-java-mail/issues/293) Bugfix: Decoding missing in a few placed when parsing MimeMessage or sending an Email
- v7.8.2 (09-February-2023): [#442](https://github.com/bbottema/simple-java-mail/issues/442) Enhancement: Simple Java Mail should throw an exception when trying to utilize S/MIME with smime-module on the classpath
- v7.8.1 (01-February-2023): [#438](https://github.com/bbottema/simple-java-mail/issues/438) Bug: properly Fail-Fast in case of Transport claim timeout in the batch-module, rather than running into NPE further down the line
- v7.8.0 (24-January-2023): [#436](https://github.com/bbottema/simple-java-mail/issues/436) Enhancement: add mailerBuilder.withTransportModeLoggingOnly() as mailer API entry point
- v7.8.0 (24-January-2023): [#435](https://github.com/bbottema/simple-java-mail/issues/435) Enhancement: SMTP server config should be optional in case a CustomMailer is used
- v7.8.0 (24-January-2023): [#427](https://github.com/bbottema/simple-java-mail/issues/427) Feature: set a maximum email size on Mailer level which throws EmailToBig exception when exceeded


v7.7.0 - [v7.7.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.7.1%7Cjar)

- v7.7.1 (18-January-2023): [#434](https://github.com/bbottema/simple-java-mail/issues/434) Regression bug in #430: Email parameter missing in CustomMailer interface
- v7.7.0 (17-January-2023): [#430](https://github.com/bbottema/simple-java-mail/issues/430) Enhancement: auto-reconnect (if needed) when reclaiming a Transport connection from the SMTP connection
- v7.7.0 (17-January-2023): [#383](https://github.com/bbottema/simple-java-mail/issues/383) Feature: be able to set defaults and overrides on the Mailer level, rather than email or global level

7.7.0 moves the conversion of Email to MimeMessage to after a Transport instance has been selected (in case of a cluster of SMTP servers),
so we can apply defaults/overrides on the Mailer level, meaning you can configure 'global' values for individual SMTP servers
(like a fixed FROM per server).


[v7.6.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.6.0%7Cjar) (05-January-2023)

- [#421](https://github.com/bbottema/simple-java-mail/issues/421) Enhancement: Add support for OAUTH2 authentication


v7.5.0 - [v7.5.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.5.2%7Cjar)

- v7.5.2 (25-December-2022): [#429](https://github.com/bbottema/simple-java-mail/issues/429) Bug: wrong username property used when password authentication is not needed
- v7.5.1 (12-December-2022): [#416](https://github.com/bbottema/simple-java-mail/issues/416) Bug: Support encoder names regardless of their case ("base64" is the same as "BASE64")
- v7.5.1 (12-December-2022): [#424](https://github.com/bbottema/simple-java-mail/issues/424) Maintenance: bump JMail dependency from 1.2.1 to 1.4.1
- v7.5.0 (28-July-2022): [#411](https://github.com/bbottema/simple-java-mail/issues/411) Enhancement: expose validation sub steps in the MailerHelper class for the completeness check, CRLF inject scans and address validations
- v7.5.0 (28-July-2022): [#410](https://github.com/bbottema/simple-java-mail/issues/410) Bug: CRLF injection scan missing for dispositionNotificationTo and returnReceiptTo
- v7.5.0 (28-July-2022): [#390](https://github.com/bbottema/simple-java-mail/issues/390) Enhancement: make client sided validation optional, turning off address validation and CRLF injection detection


[v7.5.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.5.1%7Cjar) (12-December-2022)

- [#416](https://github.com/bbottema/simple-java-mail/issues/416) Bug: Support encoder names regardless of their case ("base64" is the same as "BASE64")
- [#424](https://github.com/bbottema/simple-java-mail/issues/424) Maintenance: bump JMail dependency from 1.2.1 to 1.4.1


[v7.5.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.5.0%7Cjar) (28-July-2022)

- [#411](https://github.com/bbottema/simple-java-mail/issues/411) Enhancement: expose validation sub steps in the MailerHelper class for the completeness check, CRLF inject scans and address validations
- [#410](https://github.com/bbottema/simple-java-mail/issues/410) Bug: CRLF injection scan missing for dispositionNotificationTo and returnReceiptTo
- [#390](https://github.com/bbottema/simple-java-mail/issues/390) Enhancement: make client sided validation optional, turning off address validation and CRLF injection detection


[v7.4.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.4.0%7Cjar) (19-July-2022)

- [#407](https://github.com/bbottema/simple-java-mail/issues/407) Enhancement: Process all Outlook message headers, either copying the as-is or translating them to respective Simple Java Mail API calls
- [#404](https://github.com/bbottema/simple-java-mail/issues/404) Minor bugfix: the new attachment's contentDescription was missing in Email.toString()


[v7.3.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.3.0%7Cjar) (15-July-2022)

- [#405](https://github.com/bbottema/simple-java-mail/issues/405) Feature: Expand email builder API to support forced content Content-Transfer-Encoding for attachments, like quoted-printable, base64, 7BIT and others
- [#404](https://github.com/bbottema/simple-java-mail/issues/404) Feature: Expand email builder API to support Content-Description on attachments


v7.2.0 - [v7.2.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.2.1%7Cjar)

- v7.2.1 (13-July-2022): [#396](https://github.com/bbottema/simple-java-mail/issues/396) Enhancement: make Outlook support tolerant of invalid/empty nested Outlook message attachments
- v7.2.0 (13-July-2022): [#399](https://github.com/bbottema/simple-java-mail/issues/399) Feature: Expand email builder API to support [selective content encoding](https://www.simplejavamail.org/features.html#section-content-transfer-encoding), like quoted-printable, base64, 7BIT and others


v7.1.0 - [v7.1.3](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.1.3%7Cjar)

- v7.1.2 (12-July-2022): [#401](https://github.com/bbottema/simple-java-mail/issues/401) Enhancement: Add HEIC and WEBP support when dynamically resolving embedded images from classpath
- v7.1.2 (12-July-2022): [#402](https://github.com/bbottema/simple-java-mail/issues/402) Security: Update Log4j to 2.17.1
- v7.1.2 (12-July-2022): [#393](https://github.com/bbottema/simple-java-mail/issues/393) Security: Update Apache POI and POI Scratchpad
- v7.1.1 (27-March-2022): [#387](https://github.com/bbottema/simple-java-mail/issues/387) Bug: memory leak in SMPT connection pool when 3rd party deallocation failed with exception
- v7.1.0 (25-January-2022): [#379](https://github.com/bbottema/simple-java-mail/issues/379) Maintenance: Adjust dependencies and make Java 9+ friendly


v7.0.1 - [v7.0.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.0.2%7Cjar)

- v7.0.2 (25-January-2022): [#329](https://github.com/bbottema/simple-java-mail/issues/329) Enhancement: Exceptions cause error-level logging in addition to rethrowing the exception, but should just include the message in a custom exception
- v7.0.2 (25-January-2022): [#378](https://github.com/bbottema/simple-java-mail/issues/378) Bug: package org.simplejavamail.internal.modules causes split package problem in Java9+
- v7.0.1 (22-January-2022): [#375](https://github.com/bbottema/simple-java-mail/issues/375) Bug: [batch-module](https://www.simplejavamail.org/features.html#section-sending-asynchronously) gives error when there is a [custom mailer](https://www.simplejavamail.org/features.html#section-custom-mailer)


[v7.0.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C7.0.0%7Cjar) (2-January-2022)

It has been two years since the last major release, but 7.0.0 finally here!

#### What's new ####

Major features:
- [#322](https://github.com/bbottema/simple-java-mail/issues/322) Simple Java Mail migrated to Java 8 finally (see notes below)
- [#295](https://github.com/bbottema/simple-java-mail/issues/295) And also switched to JavaMail's successor Jakarta Mail 2.0.1 (see notes below)
- [#323](https://github.com/bbottema/simple-java-mail/issues/323) Solved the great CLI performance problem (now executes near instantly)
- [#319](https://github.com/bbottema/simple-java-mail/issues/319) Replaced the underlying regex-based email-address validation library with the lexer based [JMail](https://github.com/RohanNagar/jmail), which is faster, [correcter](https://www.rohannagar.com/jmail/), documented better and is more up-to-date with RFC's
- [#367](https://github.com/bbottema/simple-java-mail/issues/367) The sendMail/testConnection methods now have proper support for `CompletableFuture`

Bugfixes:
- [#352](https://github.com/bbottema/simple-java-mail/issues/352) Bug: names regex groups are not supported in Android JVM
- [#326](https://github.com/bbottema/simple-java-mail/issues/326) Bug: NullPointer when parsing Outlook Message with nested empty Outlook message
- [#330](https://github.com/bbottema/simple-java-mail/issues/330) Bug: cli expected --mailer arguments duplicated 3 times
- [#324](https://github.com/bbottema/simple-java-mail/issues/324) Bug: Add back missing log4j2 for CLI library

Maintenance:
- [#368](https://github.com/bbottema/simple-java-mail/issues/368) Resolve log4j (Java8) [vulnerability](https://logging.apache.org/log4j/2.x/security.html) in Simple Java Mail's CLI module
- [#330](https://github.com/bbottema/simple-java-mail/issues/330) Improved feedback from failing CLI commands
- [#327](https://github.com/bbottema/simple-java-mail/issues/327) Implement toString() for Mailer instances for debugging purposes

#### About the migration ####

Updating to Java8/Jakarta 2.0.1 posed a challenge as the 3rd party S/MIME library [java-utils-mail-smime](https://github.com/markenwerk/java-utils-mail-smime) has been abandoned/archived while developing Simple Java Mail. Furthermore, it was still under LGPL3 license while everything else is ApacheV2.

Thankfully, I obtained permissions from the maintainers -as well as original developers from decades ago on SourceForge- to take both java-utils-mail-smime and java-utils-mail-dkim under my wings at Simple Java Mail and change the licensing model! You can now post issues and pull requests here:
- [simple-java-mail/java-utils-mail-smime](https://github.com/simple-java-mail/java-utils-mail-smime)
- [simple-java-mail/java-utils-mail-dkim](https://github.com/simple-java-mail/java-utils-mail-dkim)



v6.7.0 - [v6.7.6](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.7.6%7Cjar)

- v6.7.6 (22-January-2022): [#375](https://github.com/bbottema/simple-java-mail/issues/375) Bug: [batch-module](https://www.simplejavamail.org/features.html#section-sending-asynchronously) gives error when there is a [custom mailer](https://www.simplejavamail.org/features.html#section-custom-mailer)
- v6.7.5 (26-December-2021): [#338](https://github.com/bbottema/simple-java-mail/issues/338) Enhancement: Also return AsyncResponse from plain Mailer.sendEmail(singleArgument) as async can be configured through MailerBuilder now
- v6.7.4 (25-December-2021): [#331](https://github.com/bbottema/simple-java-mail/issues/331) Enhancement: Coalesce empty SMTP server arguments to null to support CLI better
- v6.7.3 (25-December-2021): [#335](https://github.com/bbottema/simple-java-mail/issues/335) Bugfix: Precondition nonNull check also checks nonEmpty and breaks on clearEmailAddressCriteria
- v6.7.2 (25-December-2021): [#318](https://github.com/bbottema/simple-java-mail/issues/318) Maintenance: Allow zero data attachments so Outlook message conversions don't crash and burn
- v6.7.1 (25-December-2021): [#346](https://github.com/bbottema/simple-java-mail/issues/346) Bugfix: Add option to parse MimeMessage without fetching attachment data from server - Properly return named datasource without fetching all the data if unwanted
- v6.7.0 (25-December-2021): [#356](https://github.com/bbottema/simple-java-mail/issues/356) Enhancement: Improve for support for Android < 8.0 (Fix NoClassDefFoundError)
- v6.7.0 (25-December-2021): [#351](https://github.com/bbottema/simple-java-mail/issues/351) Bugfix: emlToEmail() and mimeMessageToEmail() break on mesages with duplicate names and legacy empty nested messages
- v6.7.0 (25-December-2021): [#347](https://github.com/bbottema/simple-java-mail/issues/347) Maintenance: Reduce log-spam and prevent exception on every module availability check
- v6.7.0 (25-December-2021): [#346](https://github.com/bbottema/simple-java-mail/issues/346) Feature: Add option to parse MimeMessage [without fetching attachment data](https://www.simplejavamail.org/features.html#section-converting) from server


v6.6.0 - [v6.6.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.6.2%7Cjar)

- v6.6.2 (23-December-2021): [#365](https://github.com/bbottema/simple-java-mail/issues/365) Security: Resolve log4j vulnerability in Simple Java Mail
- v6.6.1 (12-June-2021): [#321](https://github.com/bbottema/simple-java-mail/issues/321) Enhancement: Ignore malformed recipient addresses and continue parsing email data
- v6.6.0 (1-June-2021): [#320](https://github.com/bbottema/simple-java-mail/issues/320) Enhancement: Added [default S/MIME signing](https://www.simplejavamail.org/features.html#section-sending-smime) to Mailer level and fixed crippling performance bug


v6.5.0 - [v6.5.4](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.5.4%7Cjar)

- v6.5.4 (22-May-2021): [#315](https://github.com/bbottema/simple-java-mail/issues/315) Enhancement: Nested attachments of Outlook message attachments are now preserved as standard EML MimeMessage attachments

  **NOTE:** This _removes_ the Kryo dependency

- v6.5.3 (4-May-2021): [#314](https://github.com/bbottema/simple-java-mail/issues/314) Bugfix: Nested attachments of Outlook message attachments are now preserved, by utilizing Kryo

  **NOTE:** This add Kryo as extra dependency to the outlook-module (and is subsequently removed in 6.5.4)

- v6.5.2 (15-April-2021): [#311](https://github.com/bbottema/simple-java-mail/issues/311) Bugfix: text/calendar as string -> ClassCastException (if calendar type is not Inputstream)
- v6.5.1 (10-April-2021): [#307](https://github.com/bbottema/simple-java-mail/issues/307) / [#310](https://github.com/bbottema/simple-java-mail/issues/310) Bugfix: embedded image resource name got mangled when it included an extension
- v6.5.0 (16-February-2021): [#298](https://github.com/bbottema/simple-java-mail/issues/298) Enhancement: Nested Outlook messages aren't discarded anymore, but parsed to serialized Email objects
- v6.5.0 (16-February-2021): [#292](https://github.com/bbottema/simple-java-mail/issues/292) Bugfix: NullPointerException in SmimeUtilFixed when protocol is missing (which is valid)
- v6.5.0 (16-February-2021): [#289](https://github.com/bbottema/simple-java-mail/issues/289) Bugfix: Support multiple headers with same key

This release breaks all GET/SET api regarding headers used as map (Map&lt;String, T&gt; -&gt; Map&lt;String, Collection&lt;T&gt;&gt;)
This release might break api in the rare case you relied on the attachment list and you have nested Outlook .msg attachments (previously omitted in the results)


v6.4.0 - [v6.4.5](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.4.5%7Cjar)

- v6.4.5 (13-Februari-2021): [#306](https://github.com/bbottema/simple-java-mail/issues/306) Maintenance: Update outlook-message-parser to 1.7.9
- v6.4.5 (13-Februari-2021): [#304](https://github.com/bbottema/simple-java-mail/issues/304) Regression bugfix: batch-module needed for sending mails async, basic version should work without
- v6.4.5 (13-Februari-2021): [#303](https://github.com/bbottema/simple-java-mail/issues/303) Bugfix: EML Attachments are modified/have the wrong size
- v6.4.4 (25-October-2020): [#294](https://github.com/bbottema/simple-java-mail/issues/294) Always invoke async success/exception handlers even if set after sending email (behaving more like promises/futures)
- v6.4.4 (25-October-2020): [#291](https://github.com/bbottema/simple-java-mail/issues/291) On Exception only log the email ID at error level and log the whole email at trace level
- v6.4.4 (25-October-2020): [#290](https://github.com/bbottema/simple-java-mail/issues/290) Only perform expensive logging logic if respective logging level is enabled
- v6.4.3 (6-August-2020): [#284](https://github.com/bbottema/simple-java-mail/issues/284) Improved support for Calendar attachments created by gMail
- v6.4.3 (6-August-2020): [#283](https://github.com/bbottema/simple-java-mail/issues/283) Bugfix: Fix support for reading Calendar attachments with quoted-printable transfer-type
- v6.4.2 (3-August-2020): [#281](https://github.com/bbottema/simple-java-mail/issues/281) Bugfix: Fix support for reading Calendar attachments
- v6.4.1 (26-July-2020): [#252](https://github.com/bbottema/simple-java-mail/issues/252) Bugfix: Added missing support for S/MIME enveloped signing
- v6.4.0 (19-July-2020): [#268](https://github.com/bbottema/simple-java-mail/issues/268) Immediately resolve InputStreams when building emails, don't reuse
    * This primarily affects the builder api for S/MIME and DKIM signing / encryption.


v6.3.0 - [v6.3.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.3.2%7Cjar) (11-July-2020 - 12-July-2020)

- [#271](https://github.com/bbottema/simple-java-mail/issues/271) Bugfix: Attachment (file)names with special characters should not be encoded
- [#248](https://github.com/bbottema/simple-java-mail/issues/248) Bugfix: MimeMessageHelper: use complete filename as resource name
- [#279](https://github.com/bbottema/simple-java-mail/issues/279) Allow [extra Session properties](https://www.simplejavamail.org/features.html#section-custom-properties) configured through simplejavamail.properties
- [#277](https://github.com/bbottema/simple-java-mail/issues/277) Add API for using [custom SSLSocketFactory](http://localhost:3000/features.html#section-ssl-tls)


[v6.2.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.2.0%7Cjar) (9-July-2020)

This release adds the following major new feature:

- [#260](https://github.com/bbottema/simple-java-mail/issues/260) **Add support for [dynamic datasource resolution](https://www.simplejavamail.org/features.html#section-embedding)** (file/url/classpath) for embedded images in HTML body


[v6.1.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.1.0%7Cjar) (5-July-2020)

- [#264](https://github.com/bbottema/simple-java-mail/issues/264) Switch from AssertionError to IllegalStateException
- Bumped outlook-message-parser from 1.7.3 to 1.7.5
    - bugfix for parsing chinese unsent Outlook messages
    - bugfix Outlook attachments with special characters in the name
- Bumped email-rfc2822-validator from 2.1.3 to 2.2.0
    - bugfix properly handle brackets in email addresses when allowed
- Bumped log4j-core from 2.6.1 to 2.13.2


v6.0.2 - [v6.0.5](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.0.5%7Cjar) (21-January-2020 - 13-June-2020)

- [#270](https://github.com/bbottema/simple-java-mail/issues/270) Bug: CLI module missing Jetbrains @Nullable annotation dependency needed in runtime
- [#262](https://github.com/bbottema/simple-java-mail/issues/262) Bug: Executor settings passed to the builder are ignored
- [#249](https://github.com/bbottema/simple-java-mail/issues/249) Bug: MimeMessageParser doesn't handle multiple attachments with the same name correctly
- [#245](https://github.com/bbottema/simple-java-mail/issues/245) Bug: JDK9+ Incorrect JPMS Automatic-Module-Name
- [#246](https://github.com/bbottema/simple-java-mail/issues/246) Bug: Sending async emails with and without the Batch module cause lingering threads


v6.0.0-rc1 - [v6.0.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C6.0.1%7Cjar) (18-December-2019 - 24-January-2020)

After almost two years of development the next major release 6.0.0 is finally here! And what a doozy it is, with the following major new features:

The core library is now even smaller compared to the 5.x.x series going from 183kb to 134kb!

- [CLI support!!](https://www.simplejavamail.org/cli.html#navigation),
- major performance improvement with [advanced batch processing](https://www.simplejavamail.org/configuration.html#section-batch-and-clustering) including support for mail server clusters.
- You can now replace the final sending of emails with [your own logic](https://www.simplejavamail.org/features.html#section-custom-mailer), using a 3rd party service of your choice.
- 6.0.0 also includes support for [S/MIME signed and encrypted emails](https://www.simplejavamail.org/features.html#section-smime)!
- All 3rd party dependencies have been made optional by splitting up Simple Java Mail into easy to use [modules](https://www.simplejavamail.org/modules.html#navigation).
- You can now monitor and [handle async processing](https://www.simplejavamail.org/features.html#section-handling-async-result) using Futures.
- MimeMessage results are now [structurally matched](https://www.simplejavamail.org/rfc-compliant.html#section-explore-multipart) to specific needs (only using alternative/mixed etc. when needed)

Here's the complete list of changes:

#### New features and enhancements ####
- [#183](https://github.com/bbottema/simple-java-mail/issues/183) To manage all the optional dependencies and related code, Simple Java Mail should be [split up into modules](https://www.simplejavamail.org/modules.html#navigation)
- [#156](https://github.com/bbottema/simple-java-mail/issues/156) Add [CLI support](https://www.simplejavamail.org/cli.html#navigation)
- [#214](https://github.com/bbottema/simple-java-mail/issues/214) Support more [advanced batch processing](https://www.simplejavamail.org/features.html#section-sending-asynchronously) use cases
- [#187](https://github.com/bbottema/simple-java-mail/issues/187) Simple Java Mail should have optional support for signed [S/MIME attachments](https://www.simplejavamail.org/modules.html#smime-module)
- [#121](https://github.com/bbottema/simple-java-mail/issues/121) Introduce interfaces for validation and sending, so these steps can be customized
- [#144](https://github.com/bbottema/simple-java-mail/issues/144) Simple Java Mail should [tailor the MimeMessage structure](https://www.simplejavamail.org/migration-notes-6.0.0.html#mimemessage-structure) to specific needs
- [#138](https://github.com/bbottema/simple-java-mail/issues/138) Add support for [Calendar events](https://www.simplejavamail.org/features.html#section-icalendar-vevent) (iCalendar vEvent)
- [#235](https://github.com/bbottema/simple-java-mail/issues/235) Be able to [fix the sent date](https://www.simplejavamail.org/features.html#section-custom-sentdate) for a new email
- [#232](https://github.com/bbottema/simple-java-mail/issues/232) Improve encoding of attachment file names
- [#222](https://github.com/bbottema/simple-java-mail/issues/222) Add config property support for trusting hosts and verifying server identity
- [#212](https://github.com/bbottema/simple-java-mail/issues/212) Authenticated proxy server started even if already running, raising exception
- [#207](https://github.com/bbottema/simple-java-mail/issues/207) Implement more comprehensive ThreadPoolExecutor and expose config options
- [#211](https://github.com/bbottema/simple-java-mail/issues/211) SpringSupport should expose the intermediate builder for customization
- [#193](https://github.com/bbottema/simple-java-mail/issues/193) Simple Java Mail should use default server ports when not provided by the user

#### Bugs solved ####
- [#242](https://github.com/bbottema/simple-java-mail/issues/242) Renamed log4j2.xml to log4j2_example.xml, so it doesn't clash with project config
- [#241](https://github.com/bbottema/simple-java-mail/issues/241) EmailConverter.outlookMsgToEmail duplicates recipients
- [#239](https://github.com/bbottema/simple-java-mail/issues/239) List of Recipients not ordered as added (insertion order not maintained)
- [#236](https://github.com/bbottema/simple-java-mail/issues/236) Message ID should be mapped from Outlook messages as well
- [#210](https://github.com/bbottema/simple-java-mail/issues/210) Connection/session timeout properties not set when not sending in batch mode
- [#201](https://github.com/bbottema/simple-java-mail/issues/201) When parsing Outlook message, FROM address should default to a dummy address when missing
- [#200](https://github.com/bbottema/simple-java-mail/issues/200) When parsing Outlook message, attachment name doesn't fall back on filename if proper name is empty
- [#161](https://github.com/bbottema/simple-java-mail/issues/161) When reading (chinese) .msg files, HTML converted from RTF is completely garbled (encoding issue)
- [#159](https://github.com/bbottema/simple-java-mail/issues/159) Can not parse email with blank email address headers
- [#139](https://github.com/bbottema/simple-java-mail/issues/139) Multiple Bodyparts of same Content-Type not supported for text/html & text/plain within Multipart/mixed or Multipart/alternative
- [#151](https://github.com/bbottema/simple-java-mail/issues/151) Attachment's file extension overwritten by resource's invalid extension

#### Maintenance updates ####
- [#165](https://github.com/bbottema/simple-java-mail/issues/165) Move away from Findbugs (unofficial JSR-305) annotations
- [#164](https://github.com/bbottema/simple-java-mail/issues/164) The DKIM dependency has been updated to benefit from the newer Apache V2 license
- [#164](https://github.com/bbottema/simple-java-mail/issues/164) The DKIM dependency has been updated to benefit from the newer Apache V2 license
- [#184](https://github.com/bbottema/simple-java-mail/issues/184) Update JavaMail dependency to 1.6.2, adding support for UTF-8 charset
- [#186](https://github.com/bbottema/simple-java-mail/issues/186) Update JavaMail dependency to 1.6.2, adding support for authenticated HTTP web proxy
- [#146](https://github.com/bbottema/simple-java-mail/issues/146) Added OSGI manifest and switched to spotbugs

#### Included changes from outlook-message-parser ####
- v6.0.1, v1.7.3: [#27](https://github.com/bbottema/outlook-message-parser/issues/27) When from name/address are not available (unsent emails), these fields are filled with binary garbage
- v6.0.1, v1.7.2: [#26](https://github.com/bbottema/outlook-message-parser/issues/26) To email address is not handled properly when name is omitted
- v6.0.0, v1.7.1: [#25](https://github.com/bbottema/outlook-message-parser/issues/25) NPE on ClientSubmitTime when original message has not been sent yet
- v6.0.0, v1.7.1: [#23](https://github.com/bbottema/outlook-message-parser/issues/23) Bug: __nameid_ directory should not be parsed (and causing invalid HTML body)
- v6.0.0, v1.7.0: [#18](https://github.com/bbottema/outlook-message-parser/issues/18) Upgrade Apache POI 3.9 -> 4.x (but managed back for Simple Java Mail due to incompatibility with Java 7)
- v6.0.0, v1.6.0: [#21](https://github.com/bbottema/outlook-message-parser/issues/21) Multiple TO recipients are not handles properly
- v6.0.0, v1.5.0: [#20](https://github.com/bbottema/outlook-message-parser/issues/20) CC and BCC recipients are not parsed properly
- v6.0.0, v1.5.0: [#19](https://github.com/bbottema/outlook-message-parser/issues/19) Use real Outlook ContentId Attribute to resolve CID Attachments
- v6.0.0, v1.4.1: [#17](https://github.com/bbottema/outlook-message-parser/issues/17) Fixed encoding error for UTF-8's Windows legacy name (cp)65001
- v6.0.0, v1.4.0: [#9](https://github.com/bbottema/outlook-message-parser/issues/9) Replaced the RFC to HTML converter with a brand new RFC-compliant convert! (thanks to @fadeyev!)
- v6.0.0, v1.3.0: [#14](https://github.com/bbottema/outlook-message-parser/issues/14) Dependency problem with Java9+, missing Jakarta Activation Framework
- v6.0.0, v1.3.0: [#13](https://github.com/bbottema/outlook-message-parser/issues/13) HTML start tags with extra space not handled correctly
- v6.0.0, v1.3.0: [#11](https://github.com/bbottema/outlook-message-parser/issues/11) SimpleRTF2HTMLConverter inserts too many <br/> tags
- v6.0.0, v1.3.0: [#10](https://github.com/bbottema/outlook-message-parser/issues/10) Embedded images with DOS-like names are classified as attachments
- v6.0.0, v1.3.0: [#9](https://github.com/bbottema/outlook-message-parser/issues/9) SimpleRTF2HTMLConverter removes some valid tags during conversion
- v6.0.0, v1.2.1: Ignore non S/MIME related content types when extracting S/MIME metadata
- v6.0.0, v1.2.1: Added toString and equals methods to the S/MIME data classes
- v6.0.0, v1.1.21: Upgraded mediatype recognition based on file extension for incomplete attachments
- v6.0.0, v1.1.21: Added / improved support for public S/MIME meta data
- v6.0.0, v1.1.20: [#7](https://github.com/bbottema/outlook-message-parser/issues/7) Fix missing S/MIME header details that are needed to determine the type of S/MIME application
- v6.0.0, v1.1.19: Log rtf compression error, but otherwise ignore it and keep going and extract what we can.

**A big shout-out to @dnault ([runtime javadoc](https://github.com/dnault/therapi-runtime-javadoc)), @remkop ([picocli](https://picocli.info/)) and @markenwerk
([S/MIME](https://github.com/markenwerk/java-utils-mail-smime) and [DKIM](https://github.com/markenwerk/java-utils-mail-dkim)) for working with me to make the
libraries work with JDK7+ and do what Simple Java Mail needed! Finally, a great many thanks the numerous contributors on Simple Java Mail as well as
[outlook-message-parser](https://github.com/bbottema/outlook-message-parser) - this release would not be there without you.**


v5.5.0 - [v5.5.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.5.1%7Cjar)

- v5.5.1 (20-October-2019): [#230](https://github.com/bbottema/simple-java-mail/issues/230) Bugfix: Missing address value in address headers (i.e. Return-Path) not handled properly, resulting in Exception
- v5.5.0 (15-October-2019): [#229](https://github.com/bbottema/simple-java-mail/issues/229) Bugfix: Timeouts not working for synchronous sendMail calls.

 If you had connection properties configured for non-async send jobs, only now they will actually start to take effect.


[v5.4.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.4.0%7Cjar) (28-August-2019)

- [#221](https://github.com/bbottema/simple-java-mail/issues/221) API bugfix: server identity verification should not be tied to host trusting
- [#226](https://github.com/bbottema/simple-java-mail/issues/226) Bug fix: Attachments with spaces in name are not handled properly
- [#218](https://github.com/bbottema/simple-java-mail/issues/218) Enhancement: make Email serializable
- [#227](https://github.com/bbottema/simple-java-mail/issues/227) Enhancement: Make parsing recipients from EML file more lenient
- [#225](https://github.com/bbottema/simple-java-mail/issues/225) Enhancement: Clarify dependency on Jakarta Activation: DataSources no longer work on Java 9+


[v5.3.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.3.0%7Cjar) (16-August-2019)

- [#215](https://github.com/bbottema/simple-java-mail/issues/215) Bug: Current DKIM header canonicalization can lead to invalid DKIM

Note this release should have no impact, but nonetheless is a minor update, so you can determine for yourself if this update would cause issues.
The release changes DKIM header canonicalization from SIMPLE to RELAXED.


[v5.2.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.2.1%7Cjar) (16-August-2019)

- [#219](https://github.com/bbottema/simple-java-mail/issues/219) Bug: MimeMessageParser rejects attachments with duplicate names


[v5.2.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.2.0%7Cjar) (7-July-2019)

- [#213](https://github.com/bbottema/simple-java-mail/issues/213) Update from javax.mail:1.6.0 to jakarta.mail:1.6.3

Note that dependencies that switched as well have been updated as part of this change. This includes the optional DKIM library and the email validation library:
- net.markenwerk:utils-mail-dkim (1.1.10 -> 1.2.0)
- com.github.bbottema:emailaddress-rfc2822 (1.1.2 -> 2.1.3)


v5.1.1 - [v5.1.7](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.1.7%7Cjar)

- v5.1.7 (22-May-2019): [#171](https://github.com/bbottema/simple-java-mail/issues/171) Header validation tripping on known safe emails due to References header
- v5.1.6 (27-April-2019): [#204](https://github.com/bbottema/simple-java-mail/issues/204) A Concurrent exception when an async process starts when the previous connection pool didn't shut down in time
- v5.1.6 (27-April-2019): [#204](https://github.com/bbottema/simple-java-mail/issues/204) B Exceptions in threads are now caught and logged and don't bubble up anymore. Note that more comprehensive exception handling will be available in 6.0.0 ([#148](https://github.com/bbottema/simple-java-mail/issues/148)).
- v5.1.5 (24-April-2019): [#202](https://github.com/bbottema/simple-java-mail/issues/202) Fixed ConcurrentModificationException when moving invalid embedded images as regular attachments
- v5.1.4 (5-April-2019): [#163](https://github.com/bbottema/simple-java-mail/issues/163) Fixed missing mimetype for attachments when parsing Outlook messages where mimeTag was not included
- v5.1.3 (15-Januari-2019): Updated to newer rfc-validator version, which fixed a regression bug in that library
- v5.1.2 (9-Januari-2019): [#189](https://github.com/bbottema/simple-java-mail/issues/189) Bugfix for missing timeout config for .testConnection() function
- v5.1.1 (22-December-2018): [#190](https://github.com/bbottema/simple-java-mail/issues/190) Fix for transitive dependency clash because of emailaddress-rfc2822 library


[v5.1.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.1.0%7Cjar) (21-November-2018)

- [#179](https://github.com/bbottema/simple-java-mail/issues/179) You can now [test the connection](https://www.simplejavamail.org/features.html#section-connection-test) to the SMTP server


v5.0.1 - [v5.0.8](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.0.8%7Cjar)

- v5.0.8 (27-Oktober-2018): [#178](https://github.com/bbottema/simple-java-mail/issues/178) Fix the annoying vulnerability GitHub report about spring-core
- v5.0.7 (27-Oktober-2018): [#175](https://github.com/bbottema/simple-java-mail/issues/175) Attachment names are not always parsed properly from MimeMessage
- v5.0.6 (3-Oktober-2018): [#167](https://github.com/bbottema/simple-java-mail/issues/167) Email addresses validated despite cleared validation criteria
- v5.0.5 (3-Oktober-2018): [#137](https://github.com/bbottema/simple-java-mail/issues/137) When replying to an email with HTML, the result body is empty
- v5.0.4 (22-September-2018): [#168](https://github.com/bbottema/simple-java-mail/issues/168) Properties aquired through ConfigLoader should be typed explicitly and converted if necessary
- v5.0.3 (11-April-2018): [#136](https://github.com/bbottema/simple-java-mail/issues/136) ServerConfig class should be public API
- v5.0.2 (7-April-2018): [#135](https://github.com/bbottema/simple-java-mail/issues/135) trustingAllHosts should be public on the Builder API
- v5.0.2 (7-April-2018): [#131](https://github.com/bbottema/simple-java-mail/issues/131) NamedDataSource should implement EncodingAware
- v5.0.1 (10-March-2018): [#130](https://github.com/bbottema/simple-java-mail/issues/130) java.lang.ClassNotFoundException: net.markenwerk.utils.mail.dkim.DkimMessage. Solves the issue of missing optional class DKIM even when not used


[v5.0.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C5.0.0%7Cjar) (14-Februari-2018)

Also see the [migration notes](https://www.simplejavamail.org/migration-notes-5.0.0.html#navigation)

#### New features ####
- [#116](https://github.com/bbottema/simple-java-mail/issues/116) You can now test the connection to the SMTP server
- [#115](https://github.com/bbottema/simple-java-mail/issues/115) Create mailers with a very robust MailerBuilder API, able to ignore defaults as well
- [#114](https://github.com/bbottema/simple-java-mail/issues/114) Create emails with a very robust EmailBuilder API, able to ignore defaults as well. Now includes support for InternetAddress. Also copy emails.
- [#107](https://github.com/bbottema/simple-java-mail/issues/107) You can now easily forward or reply to emails!

#### Security updates ####
- [#111](https://github.com/bbottema/simple-java-mail/issues/111) Protocol properties for SMTPS are now applied properly
- [#105](https://github.com/bbottema/simple-java-mail/issues/105) SMTP tries to upgrade to TLS while SMTP_TLS now enforces it and for both SMTP_TLS and SMTPS, [mail.smtp.ssl.checkserveridentity](https://javaee.github.io/javamail/docs/api/com/sun/mail/smtp/package-summary.html) is set to true

#### Maintenance updates ####

Complete [Javadoc](https://www.javadoc.io/doc/org.simplejavamail/simple-java-mail) overhaul. Navigating the Javadoc should be much more consistent now (builder API being the single *public* source of truth).

- [#122](https://github.com/bbottema/simple-java-mail/issues/122) The email-rfc2822-validator library has been made a proper Maven dependency (not packaged along anymore)
- [#120](https://github.com/bbottema/simple-java-mail/issues/120) The DKIM library has been made an optional proper Maven dependency (not packaged along anymore)
- [#119](https://github.com/bbottema/simple-java-mail/issues/119) Switched optional Spring dependency version to property and now testing with 4.3.11.RELEASE
- [#113](https://github.com/bbottema/simple-java-mail/issues/113) Updated the underlying JavaMail to 1.6.0

#### Bugfixes ####
- [#110](https://github.com/bbottema/simple-java-mail/issues/110) Trusted hosts should be space-delimited
- [#109](https://github.com/bbottema/simple-java-mail/issues/109) Email headers should be allowed to be empty (now conversion errors can occur as well)
- [#103](https://github.com/bbottema/simple-java-mail/issues/103) Converting to MimeMessage results in an invalid Content-Disposition for attachments


[v4.4.5](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.4.5%7Cjar) (2-September-2017)

- [#101](https://github.com/bbottema/simple-java-mail/issues/101) API backwards compatibility update, reinstate old addRecipient API as deprecated (sorry for removing it abruptly)


[v4.4.4](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.4.4%7Cjar) (23-August-2017)

API usability release. **This relase streamlined the recipient setters, breaking backwards compatibility (but straightforward to fix)**

- [#95](https://github.com/bbottema/simple-java-mail/issues/95) Feature: Add support native API for [setting Return-Receipt-To](https://www.simplejavamail.org/features.html#section-return-receipt) header
- [#93](https://github.com/bbottema/simple-java-mail/issues/93) Feature: Add support native API for setting [Disposition-Notification-To](https://www.simplejavamail.org/features.html#section-return-receipt) header
- [#91](https://github.com/bbottema/simple-java-mail/issues/91) **Feature: Add support for parsing [preformatted email addresses](https://www.simplejavamail.org/features.html#section-add-recipients) that include both name and address**
- [#94](https://github.com/bbottema/simple-java-mail/issues/94) Bugfix: A single EmailBuilder would build emails that all share the same collections for recipients, attachments and embedded images
- [#98](https://github.com/bbottema/simple-java-mail/issues/98) Bugfix: Subject and body content should be optional


[v4.3.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.3.0%7Cjar) (12-August-2017)

Security and timeout release.

This version safeguards against SMTP injection attack from external values entering the library through *Email* instance. Also, this release introduces default/configurable timeouts for connecting, reading and writing when sending an email.

- [#89](https://github.com/bbottema/simple-java-mail/issues/89) Support multiple delimited recipient addresses sharing the same TO/CC/BCC name
- [#88](https://github.com/bbottema/simple-java-mail/issues/88) **Safeguard subject property (and others) against SMTP CRLF injection attacks**
- [#85](https://github.com/bbottema/simple-java-mail/issues/85) **Apply configurable timeouts when sending emails**
- [#83](https://github.com/bbottema/simple-java-mail/issues/83) Parse INLINE attachments without ID as regular attachments when converting (mostly applicable to Apple emails)


[v4.2.3](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.2.3%7Cjar) (21-May-2017)

- [#79](https://github.com/bbottema/simple-java-mail/issues/79): Enhancement: define custom message ID on the Email object
- [#74](https://github.com/bbottema/simple-java-mail/issues/74): v4.2.3-java-6-release: A java6 version with limited capabilities:
    I've released a customised java6 release with a customised outlook-message-parser 1.1.16-java6-release. **This is the last java6 release** I will do, as it is simply too much manual labor to create a limited second edition.

    For this edition, I've removed the JDK7 Phaser completely which has the following consequences:

    - If authenticated proxy is used, the bridging proxy server will not be shut down automatically (and might not run the second time)
    - If mails are sent in async mode, the connection pool will not be shut down anymore by itself

    This means your server/application might not stop properly due to lingering processes. To be completely safe, only send emails in sync mode (used by default) and don't use authenticated proxy config.


[v4.2.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.2.2%7Cjar) (10-May-2017)

- [#73](https://github.com/bbottema/simple-java-mail/issues/73): Patch: fix for sending emails in async mode, which makes sure the connection pool is always closed when the last *known* email has been sent. Without this fix, the connection pool keeps any parent process running (main thread or Tomcat for example) until a hard kill.


[v4.2.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.2.1%7Cjar) (12-Feb-2017)

Patch: streamlined convenience methods for adding recipients.


[v4.2.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.2.0%7Cjar) (12-Feb-2017)

**Major feature: Using the EmailConverter you can now [convert between](https://www.simplejavamail.org/features.html#section-converting) Outlook .msg, EML, MimeMessage and Email**!

- [#66](https://github.com/bbottema/simple-java-mail/issues/66): Feature: [convert](https://www.simplejavamail.org/features.html#section-converting) email to EML
- [#65](https://github.com/bbottema/simple-java-mail/issues/65): Feature: [read outlook messages](https://www.simplejavamail.org/modules.html#outlook-module) from .msg file
- [#64](https://github.com/bbottema/simple-java-mail/issues/64): **Feature: Added support for [logging-only mode](https://www.simplejavamail.org/debugging.html#section-debug-mode) that skips the actual sending of emails**
- [#63](https://github.com/bbottema/simple-java-mail/issues/63): Feature: Already including in previous patch update: [Spring support](https://www.simplejavamail.org/modules.html#spring-module) (read properties from Spring context)
- [#69](https://github.com/bbottema/simple-java-mail/issues/69): Enhancement: Expanded EmailBuilder API to inlude more options for setting (multiple) recipients
- [#70](https://github.com/bbottema/simple-java-mail/issues/70): Enhancement: Most public API now have defensive null-checks for required fields (Fail Fast support)
- [#68](https://github.com/bbottema/simple-java-mail/issues/68): Bugfix: Name should be required for embedded images (added safeguards)
- [#67](https://github.com/bbottema/simple-java-mail/issues/67): Bugfix: Error when name was omitted for attachment
- minor: added methods on AttachmentResource that reads back the content as (encoded) String
- other: internal testing is now done using Wiser SMTP test server for testing live sending emails

**Note**: Starting this release, there will always be a Java6 compatible release as well versioned: "x.y.z-java6-release"


[v4.1.3](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.1.3%7Cjar) (28-Jan-2017)

- [#61](https://github.com/bbottema/simple-java-mail/issues/61): Feature: Add support for [providing your own Properties](https://www.simplejavamail.org/features.html#section-custom-properties) object
- [#63](https://github.com/bbottema/simple-java-mail/issues/63): **Feature: [Spring support](https://www.simplejavamail.org/modules.html#spring-module) (read properties from Spring context)**
- [#58](https://github.com/bbottema/simple-java-mail/issues/58): Bugfix: Add support for non-English attachment and embedded image names
- [#62](https://github.com/bbottema/simple-java-mail/issues/62): Bugfix: Empty properties loaded from config should be considered null

**NOTE**: ConfigLoader moved from `/internal/util` to `/util`


[v4.1.2](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.1.2%7Cjar) (07-Nov-2016)

- [#52](https://github.com/bbottema/simple-java-mail/issues/52): bug fix for windows / linux disparity when checking socket status
- [#56](https://github.com/bbottema/simple-java-mail/issues/56): bug fix for IOException when signing dkim with a File reference


[v4.1.1](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.1.1%7Cjar) (30-Jul-2016)

- [#50](https://github.com/bbottema/simple-java-mail/issues/50): bug fix for manual naming datasources


[v4.1.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.1.0%7Cjar) (22-Jul-2016)

- [#48](https://github.com/bbottema/simple-java-mail/issues/48): Added programmatic support trusting hosts for SSL connections
- [#47](https://github.com/bbottema/simple-java-mail/issues/47): Honor given names, deduce extension from datasource name, and more robust support for parsing mimemessages


[v4.0.0](https://search.maven.org/#artifactdetails%7Corg.simplejavamail%7Csimple-java-mail%7C4.0.0%7Cjar) (05-Jul-2016)

- [#41](https://github.com/bbottema/simple-java-mail/issues/41): added support for fast parallel batch processing
- [#42](https://github.com/bbottema/simple-java-mail/issues/42): **added support for config files**
- [#43](https://github.com/bbottema/simple-java-mail/issues/43): removed logging implementation dependencies from distribution and documented various sample configs
- [#39](https://github.com/bbottema/simple-java-mail/issues/39): simplified and renamed packages to reflect the domain name of the new website: [simplejavamail.org](https://www.simplejavamail.org)
- [#38](https://github.com/bbottema/simple-java-mail/issues/38): added support for anonymous proxy
- [#38](https://github.com/bbottema/simple-java-mail/issues/38): **added support for authenticated proxy**

**NOTE**: All packages have been renamed to "org.simplejavamail.(..)"
**NOTE**: Switched to Java 7


[v3.1.1](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C3.1.1%7Cjar) (11-May-2016)

**Major feature: DKIM support**!

- [#36](https://github.com/bbottema/simple-java-mail/issues/36): Added proper toString and equals methods for the Email classes
- [#33](https://github.com/bbottema/simple-java-mail/issues/33): Added [support for DKIM](https://www.simplejavamail.org/features.html#section-dkim) domain key signing

*NOTE*: this is the last release still using Java 6. Next release will be using Java 7.
/edit: starting with 4.2.0 every release will now have a "x.y.z-java6-release" release as well


[v3.0.2](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C3.0.2%7Cjar) (07-May-2016)

- [#35](https://github.com/bbottema/simple-java-mail/issues/35): added proper .equals() and .toString() methods
- [#34](https://github.com/bbottema/simple-java-mail/issues/34): Fixed bug when disposition is missing (assume it is an attachment)
- other: added findbugs support internally


[v3.0.1](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C3.0.1%7Cjar) (29-Feb-2016)

  * [#31](https://github.com/bbottema/simple-java-mail/issues/31): Fixed EmailAddressCriteria.DEFAULT and clarified Javadoc


[v3.0.0](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C3.0.0%7Cjar) (26-Feb-2016)

  * [#30](https://github.com/bbottema/simple-java-mail/issues/30): Improved the demonstration class to include attachments and embedded images
  * [#29](https://github.com/bbottema/simple-java-mail/issues/29): The package has been restructured for future maintenance, breaking backwards compatibility
  * [#28](https://github.com/bbottema/simple-java-mail/issues/28): Re-added improved email validation facility
  * [#22](https://github.com/bbottema/simple-java-mail/issues/22): Added conversion to and from MimeMessage. You can now consume and produce MimeMessage objects with simple-java-mail


[v2.5.1](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.5.1%7Cjar) (19-Jan-2016)

  * [#25](https://github.com/bbottema/simple-java-mail/issues/25): Added finally clause that will always close socket properly in case of an exception


[v2.5](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.5%7Cjar) (19-Jan-2016)

  * [#24](https://github.com/bbottema/simple-java-mail/issues/24): Updated dependencies SLF4J to 1.7.13 and switched to the updated javax mail package com.sun.mail:javax.mail 1.5.5


[v2.4](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.4%7Cjar) (12-Aug-2015)

  * [#21](https://github.com/bbottema/simple-java-mail/issues/21): builder API uses CC and BCC recipient types incorrectly


[v2.3](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.3%7Cjar) (21-Jul-2015)

  * [#19](https://github.com/bbottema/simple-java-mail/issues/19): supporting custom Session Properties now and emergency access to internal Session object.


[v2.2](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.2%7Cjar) (09-May-2015)

  * [#3](https://github.com/bbottema/simple-java-mail/issues/3): turned off email regex validation by default, with the option to turn it back on
  * [#7](https://github.com/bbottema/simple-java-mail/issues/7): fixed NullPointerException when using your own Session instance
  * [#10](https://github.com/bbottema/simple-java-mail/issues/10): properly UTF-8 encode recipient addresses
  * [#14](https://github.com/bbottema/simple-java-mail/issues/14): switched to [SLF4J](https://www.slf4j.org/), so you can easily use your own selected logging framework
  * [#17](https://github.com/bbottema/simple-java-mail/issues/17): Added [fluent interface](https://en.wikipedia.org/wiki/Builder_pattern) for building emails (see [here](https://www.simplejavamail.org/#section-builder-api) for an example)


[v2.1](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.1%7Cjar) (09-Aug-2012)

  * fixed character encoding for reply-to, from, to, body text and headers (to UTF-8)
  * fixed bug where Recipient was not public resulting in uncompilable code when calling email.getRecipients()


[v2.0](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C2.0%7Cjar) (20-Aug-2011)

  * added support for adding open headers, such as 'X-Priority: 2'


[v1.9.1](https://search.maven.org/#artifactdetails%7Corg.codemonkey.simplejavamail%7Csimple-java-mail%7C1.9.1%7Cjar) (08-Aug-2011)

  * updated for Maven support (library unchanged; 1.9 was released incorrectly to Maven Central)


v1.9 (6-Aug-2011)

  * added support for JavaMail's reply-to address
  * made port optional as to support port defaulting based on protocol
  * added transport strategy default in the createSession method
  * tightened up thrown exceptions (MailException instead of RuntimeException)
  * added and fixed [Javadoc](https://www.javadoc.io/doc/org.simplejavamail/simple-java-mail)


v1.8

  * Added support for TLS (tested with gmail)


v1.7 (22-Mar-2011)

Added support for SSL! (tested with gmail)

  * improved argument validation when creating a Mailer without preconfigured Session instance

known possible issue: SSL self-signed certificates might not work (yet). Please let me know by e-mail or create a new issue


v1.6

Completed migration to Java Simple Mail project.

  * removed all Vesijama references
  * updated TestMail demonstration class for clarification
  * updated readme.txt for test run instructions
  * included log4j.properties


v1.4 (15-Jan-2011)


vX.X (26-Apr-2009)

  * Initial upload to Google Code.
