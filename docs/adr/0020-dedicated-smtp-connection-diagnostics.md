# ADR 0020: Inspect SMTP capabilities on a dedicated diagnostic connection

- Status: Accepted (retrospective record of implemented design)
- Recorded: 2026-09-16
- Applies to: Unreleased 10.0.0 connection probes
- Implementation: Java, CLI and external-adapter fixture committed for #733

## Context and historical rationale

A successful connection test cannot explain an endpoint's advertised features, changes after STARTTLS, or the phase in which setup failed. Protocol debug logs are unsuitable as the ordinary structured report and may expose sensitive material. [#733](https://github.com/bbottema/simple-java-mail/issues/733) explicitly calls for a separate inspection API, a dedicated connection, safe partial results and supported provider hooks without reflection or debug-log scraping.

[60d5198e](https://github.com/bbottema/simple-java-mail/commit/60d5198eb1c0f7b16f74fc77a68ba2ffa230b204), 15 September 2026, records provider-aware dedicated probes preserving Session, proxy and authentication boundaries. The [completion comment](https://github.com/bbottema/simple-java-mail/issues/733#issuecomment-5676669596) confirms Java and CLI use. These are committed but unreleased; older local research notes describing CLI/fixture work as unfinished do not describe this baseline.

## Decision

Expose `probeConnection()` through the existing synchronous and asynchronous views, keeping `testConnection()` as the simple health check. Probe one fresh connection outside the send pool. Select an optional `SmtpConnectionProbeAdapter` for the exact Jakarta Mail provider via `ServiceLoader`; unsupported providers and `CustomMailer` return an explicit unsupported report without connecting.

Clone Session properties and retain provider selection without modifying the original Session. Authentication is opt-in per invocation. The default path has no authenticator or cached credentials and does not call the OAuth2 token provider; explicit authentication reuses normal credential resolution. The CLI's `--authenticate` belongs to the request, not the retained Mailer profile.

Copying properties must not copy internal runtime ownership. The Angus adapter rebinds SJM's tracked factory and internal write-timeout
controller to the dedicated probe; it retains any application-supplied scheduler. Probe setup retains its own connection reference before
connecting, and failed setup or full probe close releases it after socket cleanup. It cannot borrow or stop the send Session's generation.
Custom-factory fail-closed defaults and failed TLS-handoff cleanup also apply when the probe uses an owned source Session. See the
[Angus resource-ownership guide](../concurrency/07-angus-transport-abort.md).

Capture separate greeting, pre-TLS EHLO, STARTTLS, post-TLS EHLO and optional authentication facts through supported provider hooks. Retain unknown and repeated extensions. Reject stale discovery: a failed post-TLS EHLO must not authorize authentication using earlier advertisements. TLS metadata must preserve the configured trust and hostname-verifier decisions; missing metadata is preferable to changing that policy to populate a report.

Return immutable, bounded and escaped display facts and phase-specific failures. Do not retain message content, authentication exchanges, raw provider exceptions or transport references in the report. A capability advertisement is evidence of the server's response, not proof that a later send used it. Inspecting a connection never sends an Email or produces a mail-send observer event.

Asynchronous health checks and probes normalize executor admission rejection to `MailSendRejectedException` with kind `CAPACITY`,
retaining a borrowed executor's original rejection as the cause. This follows the common failure contract without adding send observers,
total-send deadlines or admitted-send lifecycle tracking to these helpers. Other application failures and shutdown guards retain their
existing propagation. A simple health check that connects successfully but cannot close its owned transport reports `CLEANUP`;
if setup already failed, that failure remains primary and a secondary close failure is suppressed. Neither case invents a submission receipt.

Under the accepted 20 October [outgoing result absence policy](0009-nullability-and-cli-optionality.md#outgoing-operation-result-absence-policy-accepted-20-october-2026),
greeting, observed authentication mechanism, first failure phase/description, positive SIZE maximum and custom-verifier result are nullable scalar facts.
Required endpoint host/protocol, probe timestamps and status flags stay plain values; an unspecified provider port is nullable rather than exposing -1.
Known protocol defaults remain facts, and no unknown-protocol port is guessed. Capability snapshots and TLS-details sections remain Optional.
Preserve unknown versus known false and retain the existing serialized int port and all serial UIDs.

HELO-only discovery leaves capabilities unknown. Each capability snapshot has a 64 KiB escaped UTF-8 reporting budget, including names, duplicate parameters and formatting. A snapshot that exceeds it is omitted in full with a warning, without failing setup; there is no independent line-count or line-length cutoff. Early Angus collection and the provider-neutral report boundary share the accounting, so other adapters receive the same reporting treatment. Repeated malformed-line warnings are aggregated. This bounds retained capability text, not Angus's socket reads or total Java heap usage.

The budget's sizing reference is the 35 IANA-registered keywords recorded on 28 September 2026: one full 512-octet reply line per keyword plus a greeting would be 18 KiB. The selected 64 KiB leaves headroom for private extensions and unusual replies, not a new protocol validity rule. [RFC 5321 section 4.5.3.1.5](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.5.3.1.5) limits individual reply lines, not the number of EHLO extensions; the [IANA registry](https://www.iana.org/assignments/smtp/) is a dated sizing reference, not an allowlist.

Published examples measured with CRLF framing were 240 bytes/13 lines for [Exchange](https://learn.microsoft.com/en-us/exchange/mail-flow/test-smtp-telnet), 113 bytes/5 lines for [Exim 4.66](https://www.exim.org/exim-html-4.66/doc/html/spec_html/ch-smtp_authentication.html), and 131 bytes/5 lines for [Postfix with its legacy AUTH= advertisement](https://www.postfix.org/SASL_README.html). These were documented examples, not a deployment survey. Two snapshots retain at most 128 KiB of capability text; object overhead, other fields and provider socket buffers are outside that accounting.

The accepted [#748 correction](https://github.com/bbottema/simple-java-mail/issues/748) replaced count/line heuristics with this reporting budget. Compatibility coverage includes HELO fallback, disabled EHLO, long lines, hundreds of extensions, exact budget boundaries, escaped and multibyte text, split surrogates, third-party reports and serialized snapshots.

Operational SIZE enforcement never consumes these bounded snapshots. It scans the selected connection's complete EHLO reply and keeps only support and a consistent positive maximum, using the same numeric interpretation as the diagnostic API. Formatting cannot change that typed fact, including after serialization. Exceeding the diagnostic budget neither hides a later SIZE advertisement from sending nor preserves an earlier maximum contradicted later in the reply.

`AngusProbeTlsObserver` retains an application-supplied verifier object's veto and leaves a verifier configured by class name untouched; it can report unavailable metadata rather than duplicate private class-loading behavior. TLS protocol, cipher, peer identities, and configured identity checking are separate facts, not an independent verified-trust verdict.

Third-party adapters own secret filtering before constructing the report: escaping text alone does not make raw exceptions or AUTH replies safe. A successful connection may omit unavailable EHLO/TLS details instead of fabricating empty snapshots. The public fixture verifies `META-INF/services` and JPMS `provides` discovery with Angus absent and is not part of published artifacts.

## Provider-visible endpoint ports (accepted 1 November 2026)

The report's configured port follows the supported Angus property's existing lookup and integer interpretation. Direct Integer values and
decimal or lowercase-`0x` hexadecimal Strings retain their provider meaning. A missing direct entry can inherit a String from Properties
defaults; an opaque direct value masks that inherited String and leaves the provider default in effect. Absent, invalid and `-1` values
retain the existing SMTP/implicit-TLS defaults. No default port is invented for an unknown protocol.

This is reporting alignment, not another connection setting or a change to Session configuration. Preserve the source properties, provider
selection, authentication choice and dedicated-connection ownership. [#733](https://github.com/bbottema/simple-java-mail/issues/733) tracks
the correction for unreleased 10.0.0.

## Explicit supplied-Session protocol (accepted 5 November 2026)

A probe needs an explicit effective `mail.transport.protocol`, supplied on the Session or through eligible explicit additional
properties. A private native address mapping cannot be read through the public Session API, so an absent declaration does not establish
SMTP. Return an unsupported SETUP report explaining the missing declaration before selecting a provider or constructing a transport;
retain the existing report representation for unavailable endpoint facts. Ordinary native sending keeps its address mapping without a
probe precondition. Conflict policy, locks, provider support and dedicated-connection ownership remain unchanged.

[ADR 0038](0038-connection-configuration-conflicts.md#explicit-protocol-and-provider-selection-accepted-5-november-2026) owns declaration
authority; [#969](https://github.com/bbottema/simple-java-mail/issues/969) tracks implementation and delivery of this accepted follow-up.

## Alternatives and consequences

The dedicated connection and prohibition on debug-log parsing/reflection are explicit issue requirements. Reusing a pooled transport would mix diagnosis with send ownership and report whichever prior state the pool happened to retain. Introducing probes as a send preflight would add another connection without proving the subsequent connection has identical capabilities. Those causal tradeoffs explain the chosen boundary; the probe is not a new gate on ordinary sends.

Existing proxy accounting is reused. The synchronous probe holds the Mailer monitor through cleanup; the asynchronous wrapper executes that same path. This keeps the proxy alive but serializes probes on one Mailer. Provider I/O timeouts apply; total mail-send deadlines and physical cancellation from [ADR 0017](0017-deadlines-and-physical-cancellation.md) do not. Cancelling the returned future does not abort probe I/O.

The probe API defaults to no authentication, but construction of a Mailer with a nonzero pool core size can separately warm/authenticate send connections. Probe isolation does not disable that existing behavior. Logging-only sending also does not prohibit a caller from explicitly requesting a connection probe.

## Implementation evidence

- [SmtpConnectionProbe](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SmtpConnectionProbe.java) owns provider selection and Session/credential isolation.
- [SmtpConnectionReport](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/SmtpConnectionReport.java), [AngusProbeTransport](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusProbeTransport.java) and [AngusProbeTlsObserver](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusProbeTlsObserver.java) define report and provider boundaries.
- [Provider characterization tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpCapabilityProbeCharacterizationTest.java) cover greeting and capability capture, including invalidation of pre-TLS facts after a failed post-TLS EHLO.
- [Probe integration tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpConnectionProbeTest.java) and the [third-party provider fixture](../../modules/simple-java-mail/src/test/third-party-probe/org/simplejavamail/thirdpartyprobe/ThirdPartyProbeConsumer.java) exercise the report through the public probe boundary.
