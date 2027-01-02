# ADR 0020: Inspect SMTP connections and recipient replies

- Status: Accepted
- Recorded: 2026-09-16
- Applies to: 10.0.0 connection and recipient diagnostics
- Connection probes implemented under [#733](https://github.com/bbottema/simple-java-mail/issues/733).
- [Recipient checks and fluent probes](#checking-recipients-before-upload) accepted 27 December 2026. Implemented under [#1002](https://github.com/bbottema/simple-java-mail/issues/1002).
- Clarified 29 December 2026. [Recipient evidence](#what-the-relay-can-establish) belongs to each occurrence. The [overall result](#one-diagnostic-connection-per-inspected-route) also accounts for interruption during the initiating Mailer's cleanup.
- [Remembering interruptions](#remembering-an-interruption-across-routes) and [ownership of scheduled checks](0016-bounded-async-admission-and-shutdown.md#who-may-start-a-connection-check) accepted 29 December 2026. Implemented for 10.0.0.
- [Interruption on individual reports](#which-check-was-interrupted) accepted 31 December 2026 and implemented under #1002.

## Context and historical rationale

A successful connection test cannot explain an endpoint's advertised features, changes after STARTTLS, or the phase in which setup failed. Protocol debug logs are unsuitable as the ordinary structured report and may expose sensitive material. [#733](https://github.com/bbottema/simple-java-mail/issues/733) explicitly calls for a separate inspection API, a dedicated connection, safe partial results and supported provider hooks without reflection or debug-log scraping.

[60d5198e](https://github.com/bbottema/simple-java-mail/commit/60d5198eb1c0f7b16f74fc77a68ba2ffa230b204), 15 September 2026, records provider-aware dedicated probes preserving Session, proxy and authentication boundaries. The [completion comment](https://github.com/bbottema/simple-java-mail/issues/733#issuecomment-5676669596) confirms Java and CLI use. These are committed but unreleased; older local research notes describing CLI/fixture work as unfinished do not describe this baseline.

## Decision

The original `probeConnection()` API introduced structured diagnostics on both execution views. Keep `testConnection()` as the simple health check. Probe one fresh connection outside the send pool. Select an optional `SmtpConnectionProbeAdapter` for the exact Jakarta Mail provider via `ServiceLoader`; unsupported providers and `CustomMailer` return an explicit unsupported report without connecting.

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

[ADR 0048](0048-tls-public-key-pinning.md#report-the-observed-key-and-the-pin-check-separately) extends this distinction
to the relay's observed public key and the outcome of an applicable pin check. Optional diagnostic details can be
absent. A connection that requires pinning must pass the check before SMTP authentication or submission.
Both connection and recipient probes must retain the selected sending provider's effective TLS policy,
including when no pins apply. Check the completed private copy before opening a socket. Preserve the
protocol and cipher restrictions, TLS mode, verifier, provider factories, channel and proxy selection.
A changed policy yields a SETUP failure. Every recipient remains unattempted. A deliberate choice to
skip SMTP login or suppress debugging is still valid.

Preserve a supplied Properties implementation's lookup and write behavior. Check the effective
host (including the mail-wide fallback), numeric port and selected provider before handing the
copy to an adapter. A provider selected by class must be a transport registered for the declared
protocol. Otherwise return an unsupported SETUP report before any visit. A refused copy still
reports the destination configured on the sending Session. The managed adapter
checks again after its final setup writes and transport construction. At this boundary its own
diagnostic wrappers must be installed and must still represent the original settings. Perform
this check before requesting credentials or opening a socket. A local refusal leaves each
recipient unattempted. A provider failure after commands may have begun retains the existing
uncertainty rule. The guarantee covers setup under the library's control. Ordinary sends keep their existing settings. A confirmed mismatch survives missing optional certificate or cipher information.
An interruption stops further optional reads. It cannot cancel mandatory checks or cleanup already owed.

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

## Checking recipients before upload

Accepted 27 December 2026 for [#1002](https://github.com/bbottema/simple-java-mail/issues/1002). Implemented for 10.0.0.

A support team can log in to a customer’s relay and still lack permission to send from the agreed return address to
an external partner. The administrator needs to isolate that refusal before uploading a support reply. A rehearsal
applies the Mailer’s preparation rules locally. A probe asks a particular relay about the inputs the caller chose. A diagnostic draft can omit a From header when the request or provider can supply a return address. Normal sending retains its completeness check.

Group these operations under `mailer.sync().probe()` and `mailer.async().probe()`. Each request owns its choices.
`connection()` replaces the unreleased `probeConnection(...)` methods. `withAuthentication()` makes the credential
decision visible at the call site. A recipient probe includes connection findings from the same exchange, so callers
can skip a separate login check. The Mailer owns the endpoint, provider and execution lifetime. A queue integration
can use these operations like any other application.

### The input determines the question

| Input to `recipients(...)` | Which addresses does the relay see? |
| --- | --- |
| `Email` | Resolve this route’s [delivery instructions](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content). Apply the selected Mailer’s ordinary message rules to composed mail and applicable locks to both composed and exact mail. |
| `SmtpDeliveryEnvelope` | Test the supplied delivery list and its own SMTP instructions. |
| `List<Recipient>` | Test just those mailboxes with their supplied notification preferences. The existing plural recipient builder supplies this list. |

For example, an administrator can isolate one external address even when every outgoing invoice requires an archive Bcc.
An Email probe includes that archive. A probe of the external address alone leaves the archive out. Explicit envelope and
list diagnostics bypass message templates and message locks. Every probe respects the selected endpoint’s
[connection locks](0025-factory-scoped-locked-configuration.md#message-locks-and-targeted-diagnostics), TLS, proxy and provider rules.
Validate all addresses for safe SMTP use before issuing envelope commands.

Let callers omit the sender. Honor a supplied envelope sender and use the normal sender precedence available for the
input, including an applicable bounce address, provider settings and the effective From address where available.
`withEnvelopeSender(...)` supplies the sender for this check, taking precedence over a saved envelope’s sender
and over inference. An Email’s locked sender remains binding.
When a composed Email supplies the From address, write and read just that header as message
preparation would. This gives the probe the same mailbox even if the header writer removes
surrounding whitespace. Keep explicit envelope addresses subject to their own validation.
Report the sender actually tested. If the provider cannot establish one reliably, explain the missing sender and leave
recipients unattempted. A fabricated address or a silent switch to the [null reverse path](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.5.5)
could exercise a different relay policy.

### What the relay can establish

Use the connected provider’s supported envelope commands and current negotiated capabilities. Honor SMTPUTF8 when
addresses require it, applicable delivery notification options and [onward TLS requirements](0023-per-message-requiretls.md).
Honor a fixed [envelope identifier](0022-dsn-identifiers-belong-to-send-attempts.md) when supplied. Automatic identifiers
belong to actual submissions. Explain missing mandatory capabilities before issuing MAIL. Leave encoded size, MIME-dependent
requirements, signatures and encryption to message preparation and submission.

When an exact message needs its From header as the fallback sender, interpret the preserved header
with the destination Session's character settings. A queued message must yield the same mailbox
when probed and submitted. If the header is unreadable, keep every resolved envelope recipient in
order as `NOT_ATTEMPTED`. Explain how to supply a return mailbox for the check. If a malformed DSN advertisement makes the selected transport's use
of RET or NOTIFY ambiguous, explain the limitation before MAIL.

For example, a known legacy relay can handle `josé@example.org` without advertising SMTPUTF8.
Use the [same explicit permission as a send](0007-provider-neutral-mime-boundary.md#smtp-content-negotiation-742)
to try the original sender and recipient mailboxes on that relay. Each inspected Mailer supplies its own
permission to the adapter, including for a saved envelope or a list of addresses. UTF-8 command encoding
must still be enabled. Only actual negotiation permits the SMTPUTF8 parameter, an international submitter
identity or international ORCPT metadata. Keep TLS, REQUIRETLS and required DSN checks intact.

The dedicated connection must respect the capabilities of the transport that would submit the message.
For example, an ordinary Angus Session cannot apply a different notification choice to each recipient.
If a probe cannot reproduce a configured envelope option, explain that limitation before MAIL. Never
forward arbitrary raw MAIL parameters or silently drop a required option to make the check succeed.

Issue MAIL FROM, then collect each possible RCPT TO reply in the [resolved mailbox order](0014-send-time-rehearsal.md#one-entry-per-smtp-mailbox).
Continue checking other recipients after an ordinary refusal while the session remains usable, regardless of the
Email’s partial-sending choice.
End a usable transaction with [RSET](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.1.1.5) and close the dedicated
connection on every path. Never issue DATA or BDAT, including when pipelining is enabled. A relay may
[postpone address evaluation](https://www.rfc-editor.org/rfc/rfc5321.html#section-7.3) until content arrives.
The report establishes only the replies observed in this transaction.

Preserve setup findings, the sender reply, each recipient occurrence and any interruption or cleanup problem in an immutable
report. Reuse `SmtpRecipientStatus` for acceptance, temporary or permanent refusal, known unattempted commands and missing
or inconclusive replies. A missing reply for a command already issued is unknown. A sender refusal leaves subsequent
recipients unattempted. Keep earlier replies if a later command or cleanup fails. Distinguish complete evaluation from
all recipients being accepted. Success also requires successful setup, requested authentication and cleanup.
An adapter that cannot confirm the specified sender cannot establish success. If it fails without a report,
the caller cannot tell which commands it issued. Mark those answers unknown. Keep only the numeric and enhanced
codes of envelope and reset replies. Use safe, bounded automatic output with recipient positions. Addresses
and sensitive details stay out of automatic rendering.

If a provider returns a different list, fail the check. Keep replies only up to the first occurrence that
cannot be matched reliably. For example, a warehouse and two copies for the same buyer may have different
notification settings. If the provider reports the warehouse and just one buyer, retain the warehouse reply
and mark both buyer results unknown. The position of that lone buyer reply cannot tell us which choice the
relay evaluated. A complete matching list retains every reply in order.

### One diagnostic connection per inspected route

By default, target the Mailer the caller chose. Explicit `allRoutes()` checks the
[captured destinations](0029-smtp-submission-failover.md#inspecting-configured-delivery-routes) sequentially,
using each one’s own dedicated connection. This can disclose addresses to every inspected endpoint, including failover
destinations. An individual failure remains visible while other routes are checked. Aggregate success requires every route
to succeed. Recheck the captured path after both the diagnostic lock and the destination's lifecycle wait.
If an owner has closed, keep earlier findings and skip that route before requesting credentials.
Once the destination admits the check, let it finish and retain its answer even if an earlier Mailer closes.

Keep a finding for every captured destination, in order. A skipped destination prevents
overall success. If B is a required stage on A's path to C, closing B before C's admission
prevents the visit to C. If B is just another member of A's cluster, C's path can remain
open. Closing B alone cannot disqualify C. Even an offline preview can call a supplied
settings getter that holds a monitor needed by a live check. Apply the
[same-thread refusal](0016-bounded-async-admission-and-shutdown.md#checks-during-route-capture)
to the entire nested diagnostic, including checks addressed to another Mailer.

Preserve partial findings on interruption and stop further work.
Recheck before credential lookup and connection. Preserve an interrupted wait propagated by the
credential supplier even if throwing cleared the calling thread's flag. Skip subsequent logins.
If interruption occurs while waiting for a destination, skip its login. If the last RCPT reply arrives
after interruption, retain it and clean up the transaction. An interruption during reset, close or release of
the destination's scope also prevents success. This includes connection-only probes, even if the provider
returned normally. Keep any earlier failure and avoid attributing an interruption to an SMTP command without
evidence.

The initiating Mailer holds the whole inspection open until all individual findings are available. Releasing
that Mailer can still take time. Decide aggregate success only after release. If the inspection thread is
interrupted at that point, `MailRouteReport.isInterrupted()` is true and `isSuccessful()` is false, even if
every relay succeeded. Keep the individual reports unchanged. This distinction lets an administrator see
that the inspection stopped without attributing a fault to a working relay. The
[handoff checks](../../tools/mail-execution/README.md#connection-diagnostics) distinguish both releases.

Keep the existing probe admission, timeout and shutdown rules. A provider must opt in to recipient inspection separately
from capability reporting. An adapter without this support or a `CustomMailer` yields an unsupported report before connection.
Report support for the requested operation independently of the draft. If the draft cannot produce an SMTP
envelope, retain the local explanation on the recipient report. The connection report still describes provider
support. Discovering that support requires neither a connection nor credentials.
No send is started, so no receipt, retry, send observation or local allowance charge is created. The relay can account for diagnostic traffic.
Keeping probes independent of sending avoids hidden network activity and preserves the evidence from an unhealthy endpoint.

#### Which check was interrupted?

**Accepted 31 December 2026.** A relay can reject a login just as the application interrupts
the worker. An asynchronous caller cannot inspect that worker's thread flag. Give the caller
both facts on the individual report, even when it checks only one destination. Keep the
authentication failure and the human-readable explanation. No application should need to
parse prose or contact other servers to distinguish these outcomes.

For a recipient probe, read `isInterrupted()` at the level where the application needs to act.

| What happened | Embedded connection | Recipient check | All routes, if requested |
| --- | --- | --- | --- |
| The relay refused login without interruption | false | false | false |
| The worker stopped during a refused login | true | true | true |
| Setup succeeded, then recipient work, cleanup or the return from that destination was interrupted | false | true | true |
| The initiator first observed interruption after every destination returned | false | false | true |

`SmtpConnectionReport.isInterrupted()` covers the entire connection-only check, including
its cleanup and return. Inside a recipient probe it describes the connection part. If setup
has already succeeded when the next step is withheld, preserve that success.
`SmtpRecipientProbeReport.isInterrupted()` covers the whole recipient check, including an
interrupted setup. Local preparation can stop the recipient check before a connection is
attempted. An interrupted report cannot be successful. Keep `isComplete()` and
`areAllRecipientsAccepted()` about actual replies.

Carry the observation through provider reports, copies and serialization. Older snapshots
without a flag have no recorded interruption. Do not infer one from a failure phase, text,
timeout or cancelled future. A provider can report an interruption through the connector
before cleanup consumes the thread flag. Preserve the existing rules for checks that never
start and for routes that have no individual report.

#### Remembering an interruption across routes

Suppose the first relay answers the last recipient command just as the caller is interrupted.
The socket's cleanup code can consume the thread flag before the Mailer decides whether to contact
the second relay. A successful reset cannot give the inspection permission to continue. Contacting
another relay would disclose the sample addresses after the caller stopped the check.

The initiating inspection owns one record of interruption for the whole call. Once SJM observes an
interruption of the inspection thread or the adapter reports it, that fact survives every later
callback, exception and cleanup step. Use it to decide whether another command or route may start.
Keep completed replies, finish required cleanup and leave further checks unattempted. Restore the
thread's interrupt status on exit. Settle the destination's result after releasing its scope and the
overall result after releasing the initiator. An interruption first seen at the latter point leaves
earlier destination results intact.

This rule starts before the first relay. Remember an interruption visible when local work
returns, even on success. For example, the next address validator or Session lookup can clear
the flag. Check each handoff while capturing routes, resolving the envelope and sender,
looking up the provider and preparing the connection. This includes the separate lookups
for a token supplier and a fixed token. Two lookups of the same key can run different
application code. Record an interrupt between a direct lookup and an inherited fallback
as well as between different keys. A settings copy can call application code repeatedly,
from cloning through reading each inherited value. The managed adapter has the same
obligation when it rebinds a socket factory or replaces the write-timeout scheduler.
Remember the interruption even if a later call throws and the transport is never built.
The same rule applies while preparing envelope commands. If a probe has already connected,
keep its connection facts and close it without issuing new envelope commands.

A local validation error can still require provider discovery
to explain which checks are supported. Remember the interruption before making that call. During
connection setup, preserve a reply already received and check again before starting the next command,
including an authentication response. An ordinary validation error still allows another eligible route.

Observe the inspection thread when entering and leaving a callback, including on failure.
A socket can connect with the interrupt flag set and a greeting read can clear it. Finish the
pending read and keep its answer. It can take until the configured timeout. At the next handoff
under SJM's control, stop setup or the next diagnostic command. Keep required verification and
cleanup intact. An opaque call can raise and consume a signal without exposing it to SJM.

This is a cooperative stop. With [explicit socket-factory fallback](0021-mandatory-starttls-configuration-consistency.md),
Angus can try another physical connection to the same relay inside a call already in progress.
Leave the configured fallback policy intact. Once the stop is observed, SJM cannot authorize
another connection, a new diagnostic command or a visit to a later relay. An ordinary factory
failure still permits the configured fallback and inspection of other eligible relays.

**Shared stop record, accepted 30 December 2026.** A proxy may finish answering a login just as
the caller stops the inspection. The [authenticated SOCKS module](0043-direct-authenticated-socks-sockets.md)
must consult the inspection's record before asking the proxy to open a tunnel. Pass the same
invocation-local observation through the provider to this socket. The inspection retains responsibility
for the final status, later routes and restoration of the executing thread's interrupt flag.

Observation and refusal serve different purposes. Observe on entry to nested provider callbacks too.
For example, parsing a malformed reply can invoke close before the read returns. A cleanup writer
can consume the signal. Remember it and let the cleanup finish. Record separately when SJM actually
withheld a setup action. A provider can wrap that stop or return a login failure without its cause.
Attribute a phase only to an independently established failure. Keep genuine refusals even on an
interrupted inspection. Skipping optional metadata alone says nothing about the setup result.

For example, the relay can reject a login before the provider asks for credentials again.
Refusing that second lookup leaves the first refusal intact. A challenge awaiting an answer
has yet to settle the login. Keep cleanup evidence separate too. The provider may close
the connection while it is still reading a malformed recipient reply. A failed QUIT belongs
to cleanup. It cannot supply the missing recipient answer or replace a prior setup failure.

Give the existing [provider connector](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/spi/SmtpConnectionProbeAdapter.java)
an optional default method, `reportInterruption()`, so the adapter can report the event as soon as it observes it.
Keep `connect(Transport)` as the sole abstract method. An adapter can record the event before losing
the flag inside a provider call, including between reading the QUIT reply and closing the socket.
The connector belongs to this invocation. Existing adapters continue to work and SJM still checks
the thread flag at its own boundaries.

An interruption consumed entirely inside foreign code can be unknowable. A timeout, a failure on
another worker or cancellation of the returned future alone supplies no evidence that the inspection
thread was interrupted. An ordinary refusal still permits checking the next eligible relay.

### Checking from a pool borrower

**Accepted 29 December 2026.** Keep `testConnection()` on the normal health-check path, including
pool reuse. Keep probes on dedicated connections. Both take turns on each Mailer. A health check
can hold that turn while waiting for the callback's last pooled connection. If the callback now
asks for a probe, neither can finish until the wait breaks.

Apply the [borrower guard](0016-bounded-async-admission-and-shutdown.md#connection-checks-while-holding-a-pooled-connection)
at execution, before the first diagnostic wait. Reject the operation as a whole, including
`allRoutes()`, so no endpoint is contacted or reported as faulty. An offline delivery preview
remains available. A caller using a dedicated connection can still request diagnostics.

Check for physical pool work on this thread as well. A socket factory can call back before
the pool hands out its first connection. Even with a spare place, a health check waiting
for the same allocator can already hold the diagnostic turn. Let the factory return first.

Separate locks would leave the direct health-check wait intact. Opening another connection for
every health check would change what it tests and could exceed the configured pool limit.
An immediate-only borrowing policy would make the same callback succeed or fail with unrelated load.

## Alternatives and consequences

The dedicated connection and prohibition on debug-log parsing/reflection are explicit issue requirements. Reusing a pooled transport would mix diagnosis with send ownership and report whichever prior state the pool happened to retain. Introducing probes as a send preflight would add another connection without proving the subsequent connection has identical capabilities. Those causal tradeoffs explain the chosen boundary; the probe is not a new gate on ordinary sends.

Connection checks take turns on each Mailer. A running check holds a [lifecycle scope](../concurrency/02-mailer-lifecycle.md#closing-while-a-connection-check-is-running)
through cleanup. An asynchronous request enters that same check when the executor runs it. Provider I/O timeouts apply.
For all routes, keep the initiating operation alive and release each destination’s check before starting the next.
Reject a nested synchronous connection check from inside a check callback. Otherwise two credential suppliers could
each wait for the other Mailer’s check to finish.
Cancelling the returned future does not abort probe I/O. [ADR 0017](0017-deadlines-and-physical-cancellation.md) governs actual sends.

The probe API defaults to no authentication, but construction of a Mailer with a nonzero pool core size can separately warm/authenticate send connections. Probe isolation does not disable that existing behavior. Logging-only sending also does not prohibit a caller from explicitly requesting a connection probe.

## Implementation evidence

- [Probe requests](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SmtpProbeRequest.java) preserve the chosen input and explicit authentication for each invocation.
- [Angus recipient checks](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusRecipientProbe.java) collect each reply before reset and cleanup. [CLI process tests](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/CliProbeProcessTest.java) check one-shot and daemon execution.

- [SmtpConnectionProbe](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/SmtpConnectionProbe.java) owns provider selection and Session/credential isolation.
- [SmtpConnectionReport](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/SmtpConnectionReport.java), [AngusProbeTransport](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusProbeTransport.java) and [AngusProbeTlsObserver](../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusProbeTlsObserver.java) define report and provider boundaries.
- [Provider characterization tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpCapabilityProbeCharacterizationTest.java) cover greeting and capability capture, including invalidation of pre-TLS facts after a failed post-TLS EHLO.
- [Probe integration tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpConnectionProbeTest.java) and the [third-party provider fixture](../../modules/simple-java-mail/src/test/third-party-probe/org/simplejavamail/thirdpartyprobe/ThirdPartyProbeConsumer.java) exercise the report through the public probe boundary.
