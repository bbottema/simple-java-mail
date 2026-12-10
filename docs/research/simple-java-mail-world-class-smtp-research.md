# The world-class SMTP framework

**Comparison research · 10 December 2026**

**Simple Java Mail 10.0.0 across eight language ecosystems**

A relay accepts one invoice recipient and refuses another. The client finishes uploading the invoice, then loses the connection before its final DATA reply arrives. What can each client tell the person deciding whether to send it again?

SJM, Symfony Mailer and Rails Action Mailer each cover all three ready-made integration tasks. SJM’s worker can send a signed invoice with a separate delivery envelope and give the job runner the recipient results. MailKit leads on binary transfer, and Nodemailer gives a queue worker a direct capacity signal.

[SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html) · [Submission receipt](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSubmissionReceipt.java) · [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) · [Rails Active Job](https://github.com/rails/solid_queue/tree/v1.7.2) · [MailKit binary transfer](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) · [Nodemailer pool](https://nodemailer.com/smtp/pooled#event-idle)

**Release assumption.** The SJM 10.0.0 profile assumes the Integration Toolbox ships with the release. It also includes opt-in, negotiated envelope PIPELINING through Angus. On 8 December 2026 the upstream pull request was still open. Page 4 identifies the tested implementation and explains the protocol score.

[Queue hand-off (#988)](https://github.com/bbottema/simple-java-mail/issues/988) · [Angus implementation](https://github.com/eclipse-ee4j/angus-mail/pull/220) · [PIPELINING integration](https://github.com/bbottema/simple-java-mail/issues/699)

The comparison covers nine scored stacks, 18 tasks per stack and two additional clients from the August study. Peer versions and sources were reviewed on 8 December 2026. SJM’s queue hand-off was assessed on 10 December.

## Reading the comparison

**Unit of comparison.** We chose three tasks per area and give them equal weight. Each point answers one task for the identified stack, including its named project-maintained companions. The Ruby entry includes Rails Action Mailer and Active Job. The Python entry is the standard library.

**Three evidence states.** Provided (P) earns one point. Handled elsewhere (E) identifies a task supplied by application code, another transport or an external service. Unverified (?) preserves an open question. Each spoke therefore counts documented capabilities out of three. An open check can move a curve when new evidence arrives.

**Scope of the result.** Equal scores can leave different work for a team. For integrations we count a test sender, framework wiring and durable queue hand-off. For a signed invoice, also check who supplies the original bytes and delivery envelope and what the worker returns after a refusal. A later delivery report concerns a separate event.

| Stack | Version | SMTP | Messages | Workload | Recovery | Diagnostics | Integrations |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Simple Java Mail (Java) | 10.0.0 | 2 | 3 | 2 | 3 | 3 | 3 |
| MailKit + MimeKit (C# / .NET) | 5.0.0 | 3 | 3 | 1 | 1 (1 open) | 3 | 1 |
| Nodemailer (JavaScript / Node.js) | 10.6.4 | 2 | 2 | 3 | 1 (1 open) | 2 (1 open) | 1 |
| Symfony Mailer (PHP) | 8.2.0 | 1 | 3 | 2 | 1 | 2 (1 open) | 3 |
| PHPMailer (PHP) | 7.5.0 | 2 | 2 | 1 | 2 (1 open) | 2 (1 open) | 1 |
| email + smtplib (Python) | 3.15.3 | 2 | 1 | 1 | 1 | 2 | 1 |
| Mail + Rails Action Mailer (Ruby) | 2.9.1 / 8.1.4.1 | 2 | 1 | 1 | 0 (1 open) | 2 (1 open) | 3 |
| Lettre (Rust) | 0.11.25 | 1 | 2 | 1 | 1 | 2 | 1 |
| go-mail (Go) | 0.8.2 | 2 | 2 | 1 | 0 | 2 (1 open) | 1 |

Every numeric cell counts provided tasks out of three. Parentheses give the number still unverified. The profiles below identify all 18 results and their sources.

## Radar profiles

SJM is the first curve in each chart. All charts use the same clockwise axes and the same three-ring scale. The table above provides the numeric values.

### MailKit + MimeKit (C# / .NET) 5.0.0

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["MailKit + MimeKit (C# / .NET)"]{3,3,1,1,3,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Nodemailer (JavaScript / Node.js) 10.6.4

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["Nodemailer (JavaScript / Node.js)"]{2,2,3,1,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Symfony Mailer (PHP) 8.2.0

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["Symfony Mailer (PHP)"]{1,3,2,1,2,3}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### PHPMailer (PHP) 7.5.0

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["PHPMailer (PHP)"]{2,2,1,2,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### email + smtplib (Python) 3.15.3

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["email + smtplib (Python)"]{2,1,1,1,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Mail + Rails Action Mailer (Ruby) 2.9.1 / 8.1.4.1

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["Mail + Rails Action Mailer (Ruby)"]{2,1,1,0,2,3}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Lettre (Rust) 0.11.25

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["Lettre (Rust)"]{1,2,1,1,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### go-mail (Go) 0.8.2

```mermaid
radar-beta
  axis smtp["SMTP"], messages["Messages"], workload["Workload"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"]
  curve sjm["SJM 10.0.0"]{2,3,2,3,3,3}
  curve peer["go-mail (Go)"]{2,2,1,0,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

## Negotiated PIPELINING in the release profile

The release assumption applies to the command exchange. The workload and recovery checks still have their own evidence.

### The envelope round trip

On a multi-recipient submission, a sequential client waits for a reply after MAIL FROM and each RCPT TO. A client using RFC 2920 may group eligible commands after the relay advertises PIPELINING. It must still match each reply to its command in order. A refused warehouse address stays refused even when the buyer’s address succeeds.

[RFC 2920, §3.1](https://www.rfc-editor.org/rfc/rfc2920.html#section-3.1)

### What 10.0.0 receives credit for

The modeled Angus path groups MAIL FROM and RCPT TO when enabled. Use mail.smtp.pipelining for SMTP or STARTTLS and mail.smtps.pipelining for implicit TLS. The feature defaults off. Angus checks the current EHLO advertisement, including the fresh advertisement after STARTTLS, and falls back to sequential exchange on an ineligible socket, including a SOCKS connection. The implementation waits for envelope replies before issuing DATA or the first BDAT chunk.

[Angus #220](https://github.com/eclipse-ee4j/angus-mail/pull/220) · [SJM #699](https://github.com/bbottema/simple-java-mail/issues/699) · [SJM integration issue](https://github.com/bbottema/simple-java-mail/issues/699)

### What was actually exercised

The recorded 5 December focused Angus run at c6e639b passed 40 tests across eight classes. Earlier repeated-send checks covered plain SMTP, STARTTLS and implicit TLS. The downstream enabled/disabled Windows JDK 17 comparison used SJM 126994a and Angus e1fa8ff. Each reported 9,056 passes and four skips. These are historical verification results for those revisions. The release model assumes SJM ships with a compatible final Angus version.

[Upstream tests at c6e639b](https://github.com/eclipse-ee4j/angus-mail/blob/c6e639bb93f76737ca76eb6d92002a21e208d1e0/providers/angus-mail/src/test/resources/org/eclipse/angus/mail/smtp/README.md) · [Recorded SJM and Angus results](https://github.com/bbottema/simple-java-mail/blob/d86369532f87a61449816e7e56aef30124cd84aa/docs/research/699-angus-sslengine-completion-results.md) · [Angus CI run](https://github.com/eclipse-ee4j/angus-mail/actions/runs/47457240440)

### Why the SMTP spoke still reads 2/3

CHUNKING defines the BDAT transfer command. BINARYMIME adds a negotiated binary body mode. A client can pipeline envelope commands, use DATA for content and gain no binary-body capability. SJM’s managed transport test rejects a binary transfer declaration on a relay advertising BINARYMIME. Under the shared three checks SJM earns SMTPUTF8 and envelope DSN. PIPELINING is recorded separately for every profiled stack.

[RFC 3030, §§2-3](https://www.rfc-editor.org/rfc/rfc3030.html) · [SJM binary-body fixture](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpContentNegotiationCharacterizationTest.java) · [MailKit binary-body path](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs)

## Three failure boundaries for one invoice

The SMTP transcript, the application job and a later delivery report describe different moments. Choose the next action from the evidence that survived.

### Two contacts, one refusal

The buyer’s RCPT succeeds and the warehouse receives 450. SJM can continue to DATA when the sending policy allows partial progress. A confirmed transfer then leaves the declined address as a possible retry candidate. MailKit’s default refusal hook throws. An overriding request can continue and recover accepted and rejected lists. Python returns a refusal dictionary on partial success. These are three ways to preserve information the warehouse job can use.

[SJM partial send](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L221) · [MailKit request](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendRequest.cs) · [Python SMTP.sendmail](https://docs.python.org/3/library/smtplib.html#smtplib.SMTP.sendmail)

### The final 250 disappears

After the final DATA terminator has gone out, an EOF can leave the queue state at the relay unknowable to the client. SJM can issue UNKNOWN and flag DUPLICATE_RISK. Python can raise SMTPServerDisconnected. Capturing that exception still leaves the application with a reconciliation job. Save the original attempt, its envelope and its recipient evidence before deciding whether another submission is allowed.

[SMTP acceptance boundary](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.2.5) · [SJM unknown acceptance](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L464) · [Python disconnect during DATA](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L387-L411)

### A web process exits before SMTP starts

A producer saved a signed invoice and two delivery addresses in a JDBC-backed Spring queue, then exited. A separate worker sent the saved job. Both paths preserved the signed bytes. The stock Spring handler sent the invoice to the buyer named in its headers. The SJM endpoint used the separate envelope to include the archive mailbox and returned a receipt. Symfony routes mail through Messenger. Rails queues the mailer action with Active Job. Each stack earns the hand-off point when configured with persistent storage.

[Signed-invoice comparison](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/plans/988-integration-toolbox.md#signed-invoice-comparison) · [SJM worker and Spring endpoint](https://www.simplejavamail.org/integration-toolbox.html#section-spring-messaging) · [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) · [Rails and Solid Queue](https://github.com/rails/solid_queue/tree/v1.7.2)

## What the five additional profiles change

PHPMailer, CPython, Lettre and go-mail now have full check sheets. Ruby adds Rails, its Mail gem and the net-smtp adapter as an eighth ecosystem.

### A warehouse order reaches one of two contacts

PHPMailer can submit a renewal to the address the relay accepted and report each RCPT outcome through its callback even though the send reports the other refusal. Python’s standard sendmail() returns refused addresses after partial success. Lettre 0.11.25 can continue with allow_partial_recipients(true). Its optional tracing feature records refused addresses during RCPT. After DATA succeeds, the return value contains the final relay response. A worker that needs a stored refusal list must capture those trace events.

[PHPMailer callback and final result](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2317-L2366) · [CPython refusal loop](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) · [Lettre refusal tracing](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L126-L164)

### A refusal prevents content from leaving

Ruby net-smtp 0.5.2 stops its normal envelope exchange at the first RCPT refusal, before DATA. go-mail 0.8.2 collects the refused addresses, resets the envelope and skips the body for the whole send. The buyer still needs a copy in either example. go-mail also illustrates a later boundary: when DATA succeeds, the message retains its delivered flag and last server response even if a subsequent reset fails.

[Ruby envelope exchange](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L909-L931) · [go-mail envelope and final reply](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1753-L1776)

### Who owns the backlog and connections?

Mail 2.9.1 handles the Ruby message. Rails Action Mailer 8.1.4.1 adds deliver_later through Active Job. The checked Solid Queue 1.7.2 database backend allows a queued message to survive a restart. In Rust, Lettre’s pool maximum controls idle connections kept for reuse. Separate worker admission is needed to cap simultaneously active sends. These distinctions matter when a restart releases a backlog.

[Rails Action Mailer](https://github.com/rails/rails/blob/v8.1.4.1/actionmailer/lib/action_mailer/message_delivery.rb#L81-L106) · [Solid Queue 1.7.2](https://github.com/rails/solid_queue/tree/v1.7.2) · [Lettre pool size](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.SmtpTransport.html#connection-pool)

## How the 10.0.0 assessment changed

The August study proposed release gates. The 10.0.0 assessment follows the application-facing contracts and the stated provider assumption.

### What changed since the August study

The August study asked for clearer retry decisions, workload limits, telemetry and stronger extension handling. SJM added typed outcomes, managed execution, connection failover, bounded retries and live progress. The Integration Toolbox now carries those submission results back to an application that queues mail. With #988 included, ready-made integrations moves from two checks to three. Pool-capacity notification and binary-body transfer remain open opportunities for SJM.

[Original August research](https://github.com/bbottema/simple-java-mail/blob/4409b6d80ac64946870818cdd64d83ebe441a26d/docs/research/simple-java-mail-world-class-smtp-research.pdf) · [Competitive progress record](https://github.com/bbottema/simple-java-mail/blob/744853c6ba5efaf12c2fd2fa0e3197f43d918414/docs/archive/simple-java-mail-world-class-smtp-progress-report-v1.md) · [Submission retry tests](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java) · [Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html)

### Message integrity and operations

SJM can rehearse a message before SMTP, carry exact EML through the normal sending infrastructure, and apply DKIM, S/MIME or OpenPGP through optional modules. Its sending limits and per-stage observations help an application explain queue and relay delays. MimeKit also supplies substantial cryptographic APIs. For integration work, examine where the final bytes are fixed and which component signs or encrypts them.

[SJM rehearsal evidence](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailerRehearsalTest.java) · [Exact message inspection](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/email/internal/ExactEmailProtectionInspectionTest.java) · [MimeKit S/MIME](https://mimekit.net/docs/html/T_MimeKit_Cryptography_ApplicationPkcs7Mime.htm)

### How far the results travel

The chart records features available through the selected components. A configured queue bound, mandatory TLS policy, reusable session and signing identity each need application-specific settings. A custom transport can expose fewer facts than managed Angus. Operators comparing speed need the same relay, network delay, recipient list, payload, concurrency, pool size and success criteria. Report both uncertain submissions and confirmed relay acceptance in that experiment.

[SJM progress boundaries](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L678) · [SJM connection failover tests](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverSmtpContractTest.java) · [SMTP submission standard](https://www.rfc-editor.org/rfc/rfc6409.html)

## Simple Java Mail (Java) · 10.0.0

[Simple Java Mail (Java) 10.0.0](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/README.md)

**Envelope PIPELINING.** The release model credits negotiated envelope PIPELINING through Angus. Enable the SMTP or SMTPS property for an eligible socket. Sequential envelope handling remains available on other connections. [Command path](https://github.com/eclipse-ee4j/angus-mail/pull/220)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | By default, an address such as `josé@example.org` requires SMTPUTF8 on the sending connection. | [SJM + managed Angus](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/sending-and-execution.hbs#L66) |
| Request delivery status notifications on the envelope | Provided | Set an envelope ID, return-content preference and notification conditions on an email. | [SJM delivery options](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/email-composition.hbs#L1146) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The managed transport rejects a binary transfer encoding before MAIL FROM, even when the relay advertises BINARYMIME. Encode the attachment for transport. | [SJM transport test](https://github.com/bbottema/simple-java-mail/blob/a77c1c3d94563c43c4bed85ab78433feb2949322/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpContentNegotiationCharacterizationTest.java#L278) |

### Message construction and protection · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Give the builder the bodies and resources. SJM selects the multipart structure. | [SJM email builder](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/rfc-compliant.hbs#L116) |
| DKIM-sign outgoing mail | Provided | Use a signing domain, selector and private key on the message or as a Mailer default. | [SJM DKIM module](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/security.hbs#L618) |
| Encrypt message content for an S/MIME recipient | Provided | Encrypt with the recipient’s certificate, including attachments in the protected content. | [SJM S/MIME module](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/security.hbs#L717) |

### Pooling and pacing · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | A reusable Mailer leases connections from a bounded pool. | [SJM batch module](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/smtp-connection-pooling.hbs#L139) |
| Set an explicit sending rate | Provided | Set a message or recipient allowance per period. Mailers in one factory can share a rate group. | [SJM sending limits](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/sending-and-execution.hbs#L250) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | The dispatcher can inspect a queue snapshot and handle rejections. It decides when to claim another job. | [SJM async queue](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/debugging.hbs#L608) |

### Submission outcomes and recovery · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Opt into partial sending. The receipt records each recipient’s outcome and identifies eligible retry candidates. | [SJM submission receipt](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L221) |
| Expose uncertain acceptance after a lost final reply | Provided | A lost reply after message termination can yield `UNKNOWN` and `DUPLICATE_RISK`. The application can hold the job for review. | [SJM submission receipt](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L464) |
| Configure a second SMTP relay for failover | Provided | An eligible connection failure can select an approved backup. The same send keeps its deadline and produces one outcome. | [SJM Mailer](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/smtp-connection-failover.hbs#L102) |

### Diagnostics · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | `probeConnection(true)` reports greeting, TLS and authentication on a dedicated connection. | [SJM connection probe](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/debugging.hbs#L350) |
| Inspect an SMTP protocol trace | Provided | Enable the session debug output when investigating a protocol exchange. | [Jakarta Mail / Angus](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/debugging.hbs#L281) |
| Observe upload byte counts while a send is running | Provided | The live send handle exposes uploaded MIME bytes when the managed provider observes the transfer. | [SJM + managed Angus](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L678) |

### Ready-made integrations · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Supply a `CustomMailer` to handle the send at the application boundary. | [SJM custom Mailer](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/configuration.hbs#L1647) |
| Use a mail service wired by a first-party framework integration | Provided | Bind application properties and inject the configured Mailer into a Spring bean. | [SJM Spring Boot starter](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/spring.hbs#L185) |
| Hand a send to a durable queue through a first-party integration | Provided | Save the job in your queue. After restart, the worker sends the claimed job and returns the SMTP receipt. Your application controls storage and redelivery. | [SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html#section-hand-off-mail) · [Spring reply and error paths](https://www.simplejavamail.org/integration-toolbox.html#section-spring-messaging) · [Runnable outbox](https://www.simplejavamail.org/patterns/transaction-outbox.html#follow-one-job) |

## MailKit + MimeKit (C# / .NET) · 5.0.0

[MailKit + MimeKit (C# / .NET) 5.0.0](https://www.nuget.org/packages/MailKit/5.0.0)

**Envelope PIPELINING.** MailKit queues MAIL FROM and RCPT TO when the relay advertises PIPELINING, then reads the replies in order. [Command path](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2444-L2472)

### SMTP protocol coverage · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client negotiates SMTPUTF8 for an international envelope. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) |
| Request delivery status notifications on the envelope | Provided | `SmtpSendRequest` carries the envelope ID, return type and notification conditions, including a per-recipient hook. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendRequest.cs) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Provided | For a binary body and a capable relay, the client can request BODY=BINARYMIME and transfer the message with BDAT. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) |

### Message construction and protection · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | `BodyBuilder` combines the text and HTML bodies with linked resources and attachments. | [MimeKit](https://mimekit.net/docs/html/T_MimeKit_BodyBuilder.htm) |
| DKIM-sign outgoing mail | Provided | `DkimSigner` signs the selected headers on a MIME message. | [MimeKit.Cryptography](https://mimekit.net/docs/html/T_MimeKit_Cryptography_DkimSigner.htm) |
| Encrypt message content for an S/MIME recipient | Provided | `ApplicationPkcs7Mime.Encrypt` wraps a MIME entity for the specified recipients. | [MimeKit.Cryptography](https://mimekit.net/docs/html/T_MimeKit_Cryptography_ApplicationPkcs7Mime.htm) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Keep a connected, authenticated `SmtpClient` and send several messages through it. The application owns the client. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Set an explicit sending rate | Handled elsewhere | The sending loop owns the pace between calls on the connected client. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | The application owns the set of connected clients and signals when one becomes available. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |

### Submission outcomes and recovery · 1/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Override the request’s recipient-refusal hook to continue. `SmtpSendResult` carries the accepted and rejected addresses. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendResult.cs) |
| Expose uncertain acceptance after a lost final reply | Unverified | The result carries a received response. A typed acceptance-unknown outcome for a disconnect after upload is unverified. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendResult.cs) |
| Configure a second SMTP relay for failover | Handled elsewhere | The application selects the next endpoint and opens a client connection to it. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |

### Diagnostics · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Call `Connect` and `Authenticate` on a client, inspect its capabilities, then disconnect. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Inspect an SMTP protocol trace | Provided | Pass a `ProtocolLogger` to the SMTP client to capture an exchange. | [MailKit](https://mimekit.net/docs/html/T_MailKit_ProtocolLogger.htm) |
| Observe upload byte counts while a send is running | Provided | Supply `ITransferProgress` on the send request for byte counts during upload. | [MailKit](https://mimekit.net/docs/html/T_MailKit_ITransferProgress.htm) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | An application can depend on `ISmtpClient` or `IMailTransport` and supply its own test implementation. | [MailKit](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Register the SMTP client and its settings with the application’s dependency container. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | A worker must persist and reload its pending messages before calling the SMTP client. | [Application worker](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |

## Nodemailer (JavaScript / Node.js) · 10.6.4

[Nodemailer (JavaScript / Node.js) 10.6.4](https://github.com/nodemailer/nodemailer/tree/v10.6.4)

**Envelope PIPELINING.** With PIPELINING advertised, Nodemailer batches the envelope commands and the DATA command. It waits for permission before streaming message content. [Command path](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts#L2069-L2075)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | An international local part adds SMTPUTF8 to MAIL FROM when the relay advertises it. | [Nodemailer SMTP](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts) |
| Request delivery status notifications on the envelope | Provided | The message’s `dsn` options supply ENVID, RET, NOTIFY and ORCPT. | [Nodemailer SMTP](https://nodemailer.com/message/dsn) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The checked transport sends message content with DATA. Binary attachments can travel as encoded MIME parts. | [Nodemailer SMTP connection](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts) |

### Message construction and protection · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Set `text` and `html`, then give an inline attachment a content ID for the HTML to reference. | [Nodemailer composer](https://nodemailer.com/message/embedded-images) |
| DKIM-sign outgoing mail | Provided | Supply signing keys for the transporter or for an individual message. | [Nodemailer DKIM](https://nodemailer.com/dkim) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Supply the S/MIME envelope from a crypto library or plugin and submit the prepared message with `raw`. | [Nodemailer raw messages](https://nodemailer.com/message/custom-source) |

### Pooling and pacing · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Set `pool: true` and reuse the transporter. `maxConnections` bounds the pool. | [Nodemailer SMTP pool](https://nodemailer.com/smtp/pooled) |
| Set an explicit sending rate | Provided | `rateLimit` and `rateDelta` cap messages across the pool’s connections. | [Nodemailer SMTP pool](https://nodemailer.com/smtp/pooled#transport-options) |
| Notify an external queue when the pool has a free slot | Provided | Listen for `idle` and check `isIdle()` before pulling another job. | [Nodemailer SMTP pool](https://nodemailer.com/smtp/pooled#event-idle) |

### Submission outcomes and recovery · 1/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | A successful partial send returns `accepted`, `rejected` and the per-address `rejectedErrors`. | [Nodemailer SMTP](https://nodemailer.com/#response-object) |
| Expose uncertain acceptance after a lost final reply | Unverified | Errors carry connection or command context. A distinct acceptance-unknown disposition is unverified. | [Nodemailer SMTP errors](https://nodemailer.com/errors) |
| Configure a second SMTP relay for failover | Handled elsewhere | The pool reconnects to its configured host. The application chooses another transporter for a different relay. | [Nodemailer SMTP pool](https://nodemailer.com/smtp/pooled) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | `transporter.verify()` opens a connection and tests authentication. | [Nodemailer SMTP](https://nodemailer.com/smtp#verifying-the-configuration) |
| Inspect an SMTP protocol trace | Provided | Transport logging and the `debug` option expose the SMTP conversation. | [Nodemailer SMTP](https://nodemailer.com/smtp#debug-options) |
| Observe upload byte counts while a send is running | Unverified | The SMTP result includes `messageSize` and `messageTime` after sending. A public live SMTP upload counter is unverified. | [Nodemailer SMTP](https://nodemailer.com/#response-object) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Use the stream transport to capture the generated MIME message in a test. | [Nodemailer transports](https://nodemailer.com/transports/stream) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Create a transporter with the application’s configuration and share it with the services that send mail. | [Nodemailer](https://nodemailer.com/smtp) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | The pool can pull jobs from an external queue when ready. That queue owns persistence. | [External queue](https://nodemailer.com/smtp/pooled#event-idle) |

## Symfony Mailer (PHP) · 8.2.0

[Symfony Mailer (PHP) 8.2.0](https://github.com/symfony/mailer/tree/v8.2.0)

**Envelope PIPELINING.** Symfony’s SMTP transport reads each command reply before issuing the next envelope command. [Command path](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php#L199-L225)

### SMTP protocol coverage · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP transport checks the envelope for a Unicode local part and requests SMTPUTF8. | [Symfony Mailer](https://symfony.com/doc/8.2/mailer.html#email-addresses) |
| Request delivery status notifications on the envelope | Handled elsewhere | The standard transport builds its MAIL and RCPT commands without delivery-notification parameters. Adding them requires a transport extension. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The checked transport writes the encoded message through DATA. This binary transfer mode would need another transport. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php) |

### Message construction and protection · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Build the alternatives on `Email` and attach files or embed images with a content ID. | [Symfony Mime](https://symfony.com/doc/8.2/mailer.html#embedding-images) |
| DKIM-sign outgoing mail | Provided | `DkimSigner` signs a message before the transport submits it. | [Symfony Mime](https://symfony.com/doc/8.2/mailer.html#signing-messages) |
| Encrypt message content for an S/MIME recipient | Provided | `SMimeEncrypter` encrypts the message for a recipient certificate. | [Symfony Mime + OpenSSL](https://symfony.com/doc/8.2/mailer.html#encrypting-messages) |

### Pooling and pacing · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | The transport keeps its SMTP session across sends. Its restart and ping thresholds govern long-lived workers. | [Symfony SMTP transport](https://symfony.com/doc/8.2/mailer.html#other-options) |
| Set an explicit sending rate | Provided | `max_per_second` caps the transport’s message rate. | [Symfony SMTP transport](https://symfony.com/doc/8.2/mailer.html#other-options) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | Messenger workers consume queued jobs. A producer that needs SMTP pool capacity must coordinate that separately. | [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Handled elsewhere | A refused RCPT command interrupts the standard send before DATA. The application must arrange separate submissions to continue with other recipients. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | A transport exception and its debug information reach the caller. The application reconciles an invoice whose final reply went missing. | [Symfony Mailer](https://symfony.com/doc/8.2/mailer.html#handling-sending-failures) |
| Configure a second SMTP relay for failover | Provided | Configure a `failover(...)` transport with the approved SMTP endpoints. A transport failure can move delivery to the next one. | [Symfony Mailer](https://symfony.com/doc/8.2/mailer.html#high-availability) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Call `start()` on the configured ESMTP transport to open the session and perform its configured authentication, then `stop()`. | [Symfony ESMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/EsmtpTransport.php) |
| Inspect an SMTP protocol trace | Provided | Inspect `getDebug()` on a sent message or transport exception for the SMTP exchange. | [Symfony Mailer](https://symfony.com/doc/8.2/mailer.html#debugging-emails) |
| Observe upload byte counts while a send is running | Unverified | Message events cover preparation, success and failure. A live SMTP byte-progress event is unverified. | [Symfony Mailer events](https://symfony.com/doc/8.2/mailer.html#mailer-events) |

### Ready-made integrations · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | The framework’s test mailer collects messages and supplies assertions for sent or queued mail. | [Symfony FrameworkBundle](https://symfony.com/doc/8.2/mailer.html#write-a-functional-test) |
| Use a mail service wired by a first-party framework integration | Provided | Configure `framework.mailer` and inject `MailerInterface` into the consuming service. | [Symfony FrameworkBundle](https://symfony.com/doc/8.2/mailer.html#creating-sending-messages) |
| Hand a send to a durable queue through a first-party integration | Provided | Route `SendEmailMessage` to a persistent Messenger transport. A worker can consume it after the web process exits. | [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) |

## PHPMailer (PHP) · 7.5.0

[PHPMailer (PHP) 7.5.0](https://github.com/PHPMailer/PHPMailer/tree/v7.5.0)

**Envelope PIPELINING.** PHPMailer 7.5.0 sends each envelope command and reads its reply before issuing the next. An advertised PIPELINING extension leaves that sequence unchanged. [Command path](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1215-L1232)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Set `CharSet` to UTF-8. PHPMailer detects an international local part and requires the relay to advertise SMTPUTF8. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L1763-L1775) |
| Request delivery status notifications on the envelope | Provided | Set `dsn` for recipient notification conditions and use `dsnRet` and `dsnEnvid` for the envelope return preference and identifier. The relay must advertise DSN. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L392-L421) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The transport sends the MIME message through DATA. Sending unencoded BINARYMIME over BDAT requires a different transport. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L841-L918) |

### Message construction and protection · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Set an HTML body and `AltBody`, then add an embedded image and a file attachment. The composer nests the related, alternative and mixed parts. | [PHPMailer composer](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L3313-L3348) |
| DKIM-sign outgoing mail | Provided | Supply the signing domain, selector and private key to DKIM-sign the outgoing message. | [PHPMailer + OpenSSL](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L5566) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | The S/MIME send path signs MIME content with OpenSSL. Encrypting it for a recipient certificate requires a separate crypto step. | [PHPMailer S/MIME signing](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L3360-L3405) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Set `SMTPKeepAlive` to keep one authenticated session across sends on the same PHPMailer instance. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L22-L27) |
| Set an explicit sending rate | Handled elsewhere | The mailing-list worker owns the loop. It can delay the next send or draw against a rate allowance shared with other workers. | [Application sending loop](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L45-L91) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | A worker can fetch the next job after its synchronous send finishes. The application coordinates free workers and queue capacity. | [Application worker](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L45-L91) |

### Submission outcomes and recovery · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | After DATA succeeds for accepted recipients, `action_function` receives each address and its RCPT result. Refused addresses also appear in the send error. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2317-L2366) |
| Expose uncertain acceptance after a lost final reply | Unverified | The SMTP layer expects a 250 reply to the final dot and exposes error details. An explicit acceptance-unknown disposition is unverified. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L908-L919) |
| Configure a second SMTP relay for failover | Provided | List approved hosts in `Host`. During connection setup, `smtpConnect()` tries them in order until one is ready. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2405-L2519) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | The SMTP-check example connects, negotiates TLS, authenticates and quits before submitting a message. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/smtp_check.phps) |
| Inspect an SMTP protocol trace | Provided | Set `SMTPDebug` to `SMTP::DEBUG_SERVER` for client commands and server replies. `Debugoutput` selects the destination. | [PHPMailer SMTP debugger](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L423-L461) |
| Observe upload byte counts while a send is running | Unverified | DATA writes the message to the connection line by line. A public callback reporting live upload byte counts is unverified. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L841-L918) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | `setSMTPInstance()` accepts an SMTP object, including a test double that extends the SMTP class. | [PHPMailer SMTP injection](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2208-L2227) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Wire PHPMailer in your container. WordPress separately exposes its own configured instance through the `phpmailer_init` hook. | [Application container](https://developer.wordpress.org/reference/hooks/phpmailer_init/) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | The mailing-list example reads pending rows from a database and updates them after sending. Its worker owns persistence and restart decisions. | [Application job store](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L45-L91) |

## email + smtplib (Python) · 3.15.3

[email + smtplib (Python) 3.15.3](https://www.python.org/downloads/release/python-3153/)

**Envelope PIPELINING.** CPython’s sendmail() waits for the MAIL reply and each RCPT reply before issuing the next command, including when the relay advertises PIPELINING. [Command path](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L878-L911)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | `send_message()` requests SMTPUTF8 for an international envelope. It raises `SMTPNotSupportedError` if the relay lacks the extension. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.send_message) |
| Request delivery status notifications on the envelope | Provided | Check `has_extn('dsn')`, then pass ENVID or RET in `mail_options` and NOTIFY in `rcpt_options`. Individual `rcpt()` calls allow different options for each address. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The standard sender dot-stuffs the body and submits it with DATA. Binary attachments can travel as encoded MIME parts. | [smtplib DATA path](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L563-L590) |

### Message construction and protection · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Start with `set_content()`, add the HTML alternative, attach a related image to the HTML part and add the file to the outer message. | [email.message](https://docs.python.org/3.15/library/email.message.html#email.message.EmailMessage.add_attachment) |
| DKIM-sign outgoing mail | Handled elsewhere | Sign the serialized message with a separate component such as dkimpy, then pass the signed bytes to `sendmail()`. | [External DKIM signer](https://pypi.org/project/dkimpy/) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | An external crypto component can encrypt the prepared message for the recipient certificate and emit an S/MIME envelope for smtplib. | [External CMS encryption](https://cryptography.io/en/stable/hazmat/primitives/asymmetric/serialization/#cryptography.hazmat.primitives.serialization.pkcs7.PKCS7EnvelopeBuilder) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Call `login()` once and submit successive messages through the same SMTP object until `quit()` closes the session. | [smtplib.SMTP](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |
| Set an explicit sending rate | Handled elsewhere | The caller spaces `send_message()` calls and shares any allowance across its workers. | [Application sending loop](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.send_message) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | Each SMTP object represents a connection. The application coordinates its pool and wakes the next producer when a worker is free. | [Application worker pool](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | On partial success, `sendmail()` returns the refused recipients with their SMTP codes and reply text. If every address is refused it raises `SMTPRecipientsRefused`. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | EOF while waiting for the final DATA reply raises `SMTPServerDisconnected`. The application records the uncertainty and decides whether to resend. | [smtplib reply handling](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L387-L411) |
| Configure a second SMTP relay for failover | Handled elsewhere | The caller chooses a host when opening a connection and decides whether it is safe to try a second relay. | [smtplib.SMTP](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.connect) |

### Diagnostics · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Open a connection, negotiate TLS as required, call `login()` and then `quit()`. A successful login checks the credentials without submitting mail. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.login) |
| Inspect an SMTP protocol trace | Provided | `set_debuglevel(1)` prints the SMTP exchange. Level 2 includes timestamps. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.set_debuglevel) |
| Observe upload byte counts while a send is running | Handled elsewhere | The send audit event fires before `socket.sendall()`. A live count of bytes written needs instrumentation around the upload. | [smtplib upload path](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L355-L373) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Patch the SMTP class where the sending module looks it up. A test can supply a refusal result and inspect the send arguments. | [unittest.mock](https://docs.python.org/3.15/library/unittest.mock.html#where-to-patch) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | The application constructs SMTP with its host and connection settings. Django’s configured mail backend belongs to the Django stack. | [Application configuration](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | An SMTP call submits immediately. A worker must save pending messages and recover them from storage after restart. | [Application job store](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) |

## Mail + Rails Action Mailer (Ruby) · 2.9.1 / 8.1.4.1

[Mail + Rails Action Mailer (Ruby) 2.9.1 / 8.1.4.1](https://rubygems.org/gems/actionmailer/versions/8.1.4.1)

**Envelope PIPELINING.** net-smtp 0.5.2 writes each MAIL FROM and RCPT TO command and reads its reply before issuing the next. The send path stays sequential when the relay advertises PIPELINING. [Command path](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L1001-L1010)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client inspects the envelope addresses and adds SMTPUTF8 to MAIL FROM when an international address needs it and the relay advertises support. | [net-smtp 0.5.2](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L791-L798) |
| Request delivery status notifications on the envelope | Provided | Use the lower-level client with an encoded Mail message. After checking the DSN capability, pass a `Net::SMTP::Address` with NOTIFY options for each recipient. | [net-smtp envelope API](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L753-L782) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The SMTP client sends the encoded message with DATA. Binary attachments need a MIME transfer encoding on this path. | [net-smtp DATA transport](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L955-L979) |

### Message construction and protection · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Render text and HTML templates for the same notice. Add the logo with `attachments.inline` and the PDF with `attachments`. | [Action Mailer + Mail](https://guides.rubyonrails.org/action_mailer_basics.html#making-inline-attachments) |
| DKIM-sign outgoing mail | Handled elsewhere | Sign the outgoing message with a separate DKIM library or configure signing on the relay. | [Separate DKIM gem](https://rubygems.org/gems/dkim) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Application code can encrypt content for the recipient certificate with PKCS7 and package the resulting S/MIME message for delivery. | [Ruby OpenSSL](https://docs.ruby-lang.org/en/master/OpenSSL/PKCS7.html) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Pass an already authenticated Net::SMTP session to the smtp_connection delivery method and reuse it across sends. The application owns the session. | [Mail SMTPConnection](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp_connection.rb) |
| Set an explicit sending rate | Handled elsewhere | Set a messages-per-period policy in the dispatcher or relay. The standard adapter’s settings cover the connection and authentication. | [Action Mailer SMTP adapter](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp.rb#L83-L112) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | The adapter accepts a session supplied by the caller. A worker that manages a pool must signal when it returns a session. | [Mail SMTPConnection](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp_connection.rb) |

### Submission outcomes and recovery · 0/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Handled elsewhere | The standard send checks each RCPT reply and stops at the first refusal, before DATA. Continuing for a subset requires a different submission loop. | [net-smtp recipient exchange](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L909-L931) |
| Expose uncertain acceptance after a lost final reply | Unverified | The DATA operation flushes the body and reads the final response. A typed acceptance-unknown outcome for a disconnect during that read is unverified. | [net-smtp final reply](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L955-L979) |
| Configure a second SMTP relay for failover | Handled elsewhere | The adapter opens a session to its configured host. The application or its relay infrastructure chooses a backup endpoint. | [Mail SMTP adapter](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp.rb#L150-L181) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Start a TLS-configured Net::SMTP session with the credentials, then finish it. This exercises the login without submitting a message. | [net-smtp session](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L594-L645) |
| Inspect an SMTP protocol trace | Provided | Set debug_output before starting the session to trace the SMTP conversation. The trace can include credentials and message content. | [net-smtp debug output](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L432-L450) |
| Observe upload byte counts while a send is running | Unverified | The stream API lets callers supply the content. A live upload byte counter for an ordinary Action Mailer send is unverified. | [net-smtp DATA writer](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L932-L979) |

### Ready-made integrations · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Use Rails’s test delivery method to collect messages in memory, or register a custom method with add_delivery_method. | [Action Mailer delivery methods](https://github.com/rails/rails/blob/v8.1.4.1/actionmailer/lib/action_mailer/delivery_methods.rb#L19-L55) |
| Use a mail service wired by a first-party framework integration | Provided | Configure the mailer in Rails. Action Mailer supplies each outgoing Mail message with the configured delivery class and settings. | [Rails Action Mailer](https://github.com/rails/rails/blob/v8.1.4.1/actionmailer/lib/action_mailer/delivery_methods.rb#L57-L74) |
| Hand a send to a durable queue through a first-party integration | Provided | Action Mailer hands deliver_later to Active Job. With the database-backed Solid Queue adapter configured, queued jobs survive a web-process restart. | [Active Job + Solid Queue](https://github.com/rails/solid_queue/tree/v1.7.2) |

## Lettre (Rust) · 0.11.25

[Lettre (Rust) 0.11.25](https://github.com/lettre/lettre/releases/tag/v0.11.25)

**Envelope PIPELINING.** The SMTP send path waits for MAIL, then for each RCPT reply, before issuing DATA. The asynchronous transport awaits those exchanges in the same order. [Command path](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L189-L227)

### SMTP protocol coverage · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Non-ASCII envelope addresses trigger the SMTPUTF8 capability check. If advertised, Lettre adds SMTPUTF8 to MAIL FROM. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L96-L110) |
| Request delivery status notifications on the envelope | Handled elsewhere | The standard send path leaves RCPT options empty and builds MAIL options from the envelope encoding. DSN parameters require custom command handling. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L91-L132) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The standard transport issues DATA, dot-stuffs the content and reads the final reply. An unencoded BINARYMIME transfer would require a different send path. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L151-L163) |

### Message construction and protection · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Nest `mixed`, `alternative` and `related` parts to combine both bodies, inline resources and an attachment. | [Lettre message builder](https://docs.rs/lettre/0.11.25/lettre/message/struct.MultiPart.html) |
| DKIM-sign outgoing mail | Provided | Enable the `dkim` Cargo feature and sign the composed message with `Message::sign` and a `DkimConfig`. | [Lettre DKIM feature](https://docs.rs/lettre/0.11.25/lettre/message/struct.Message.html#method.sign) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Encrypt the MIME entity with a CMS/S/MIME implementation, then pass the prepared message bytes and SMTP envelope to `send_raw`. | [Lettre transport API](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/mod.rs#L125-L146) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Reuse one transport with the default `pool` feature. Successful connections return to the idle pool for subsequent sends. | [Lettre SMTP pool](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.SmtpTransport.html#connection-pool) |
| Set an explicit sending rate | Handled elsewhere | The worker paces message starts. Pool settings control how many idle connections to keep and when to retire them. | [Lettre pool configuration](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.PoolConfig.html#method.max_size) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | When its idle pool is empty, the transport opens another connection. An external queue needs its own concurrency permits to decide when to fetch work. | [Lettre SMTP pool](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.PoolConfig.html#method.max_size) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Enable `allow_partial_recipients(true)` and `tracing` to get a warning naming each refused address. A successful send returns the final SMTP response. Collect the warnings to retain the refusal list. | [Lettre partial sending + tracing](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L126-L164) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | The send returns a response or an error. If reading the final reply fails after upload, the application records the uncertainty and decides whether to retry. | [Lettre SMTP errors](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L318-L339) |
| Configure a second SMTP relay for failover | Handled elsewhere | Configure a transport for each approved relay. The application decides when it is safe to try another endpoint. | [Lettre SMTP transport](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.SmtpTransport.html#method.relay) |

### Diagnostics · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Call `test_connection()` on a fresh transport configured with the credentials to check. A new connection authenticates during setup and the probe issues NOOP. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/transport.rs#L247-L260) |
| Inspect an SMTP protocol trace | Provided | Enable `tracing` and a debug subscriber to inspect writes to the SMTP connection and the relay’s response lines. | [Lettre tracing feature](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L341-L412) |
| Observe upload byte counts while a send is running | Handled elsewhere | The SMTP send takes the formatted bytes and returns after the relay replies. Byte-by-byte upload reporting requires application instrumentation. | [Lettre SMTP send path](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L318-L339) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Substitute `StubTransport` to simulate a successful or failed send. Its message log lets a test inspect captured mail and envelopes. | [Lettre stub transport](https://docs.rs/lettre/0.11.25/lettre/transport/stub/struct.StubTransport.html) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Construct a reusable transport with a builder or `from_url` and register it in the application’s state. | [Lettre transport configuration](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.SmtpTransport.html#method.from_url) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | Enable `file-transport-envelope` to save EML and its envelope. The application owns the queue, claims and SMTP dispatch after restart. | [Lettre file transport](https://docs.rs/lettre/0.11.25/lettre/transport/file/struct.FileTransport.html#method.with_envelope) |

## go-mail (Go) · 0.8.2

[go-mail (Go) 0.8.2](https://github.com/wneessen/go-mail/releases/tag/v0.8.2)

**Envelope PIPELINING.** The SMTP client waits for the reply to each MAIL and RCPT command before issuing the next. The send path uses sequential envelope commands. [Command path](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L223-L246)

### SMTP protocol coverage · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client adds `SMTPUTF8` to MAIL FROM when the relay advertises support, unless explicitly disabled. | [go-mail SMTP client](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L395-L425) |
| Request delivery status notifications on the envelope | Provided | `WithDSN` requests notifications. Set RET for the envelope and NOTIFY for the recipients when the relay advertises DSN. | [go-mail DSN options](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#WithDSN) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The transport opens a DATA writer. Encode a binary attachment for MIME delivery. Sending binary MIME over BDAT requires another transport. | [go-mail SMTP DATA](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L487-L512) |

### Message construction and protection · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Build the plain body with `SetBodyString`, add HTML with `AddAlternativeString`, then use `EmbedReader` and `AttachReader` for the image and file. | [go-mail Msg](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#Msg) |
| DKIM-sign outgoing mail | Provided | `NewDKIMSigner` takes the domain, selector and private key. Set the signer on one message or on the client. | [go-mail DKIM signer](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#NewDKIMSigner) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | The built-in S/MIME implementation signs with RSA or ECDSA. Encrypting the message for a recipient certificate requires a separate CMS encryption step. | [go-mail S/MIME signing](https://github.com/wneessen/go-mail/blob/v0.8.2/smime.go#L25-L39) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Dial and authenticate once, then call `Send` repeatedly on that client. It serializes sends on the reused session. | [go-mail Client](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1433-L1457) |
| Set an explicit sending rate | Handled elsewhere | The client sends the supplied batch in a loop. A worker can take a rate-limiter token before each message. | [Application sender](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1488-L1504) |
| Notify an external queue when the pool has a free slot | Handled elsewhere | `Send` serializes access to a client. A dispatcher that owns several clients can signal when one is available. | [Application worker](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1449-L1457) |

### Submission outcomes and recovery · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Handled elsewhere | The client records RCPT failures, issues RSET and skips DATA for the whole envelope. The application can start a separate submission for the remaining recipients. | [go-mail recipient handling](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1753-L1776) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | A missing final 250 surfaces as `ErrSMTPDataClose`. The caller must reconcile whether the relay queued the message before its reply was lost. | [go-mail SendError](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1790-L1815) |
| Configure a second SMTP relay for failover | Handled elsewhere | The configured client can try a fallback port on the same host. The application selects another relay and owns that retry decision. | [go-mail Client](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1855-L1871) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | With authentication configured, `DialWithContext` opens the session and authenticates. Call `Close` after the check. | [go-mail Client](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1172-L1207) |
| Inspect an SMTP protocol trace | Provided | `WithDebugLog` enables an SMTP trace. `WithLogger` selects its destination, and authentication data is redacted by default. | [go-mail debug logger](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#WithDebugLog) |
| Observe upload byte counts while a send is running | Unverified | `Msg.WriteTo` returns the serialized byte count. A built-in callback reporting SMTP upload bytes while the send runs is unverified. | [go-mail DATA writer](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1785-L1808) |

### Ready-made integrations · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | `WithDialContextFunc` can substitute an in-memory connection that returns scripted SMTP replies. The project exercises its real client this way. | [go-mail test dialer](https://github.com/wneessen/go-mail/blob/v0.8.2/client_test.go#L4747-L4766) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Construct a client with `NewClient(host, options...)` and pass it to the services that send mail. The application wires its settings and lifetime. | [Application configuration](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#NewClient) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | `Send` takes messages for the open connection. A persistent job store and a worker must save and reload pending quotations across restarts. | [Application queue](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#Client.Send) |

## Two additional reference clients

Both clients appeared in the original landscape. Their distinct execution models are useful context for the eight international peers in the web comparison.

### Vert.x Mail Client (Java) · 5.2.3

A JVM application already using the Vert.x event loop can keep its SMTP client asynchronous end to end and reuse a connection pool. Its PIPELINING switch defaults on when the relay advertises the extension. It can group MAIL, RCPT and the DATA command while waiting for permission before content. With allowRcptErrors enabled, Vert.x can continue for accepted recipients. MailResult exposes the message ID and recipients. SJM’s release assumption narrows the envelope-round-trip gap. Its managed worker execution model and receipt-based recovery remain different design choices.

[Vert.x mail guide](https://vertx.io/docs/vertx-mail-client/java/) · [Tagged command path](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L127-L183) · [Tagged MailResult](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailResult.java)

### aiosmtplib (Python) · 5.1.3

For an asyncio worker, aiosmtplib offers awaited SMTP operations, TLS and authentication, and structured refusal errors. A successful sendmail() returns refused recipients and the server’s final message. Sending several coroutines through a single client still serializes its transactions. The tagged send path awaits MAIL, each RCPT and then DATA. More SMTP instances can run concurrently when an application supplies the scheduling.

[aiosmtplib release](https://pypi.org/project/aiosmtplib/5.1.3/) · [Return contract](https://aiosmtplib.readthedocs.io/en/stable/reference.html#aiosmtplib.SMTP.sendmail) · [Tagged command order](https://github.com/cole/aiosmtplib/blob/v5.1.3/src/aiosmtplib/smtp.py#L1438-L1483)

## Evidence and repeatability

Use the source links to audit a specific status. Use a shared SMTP fixture for claims about behavior under the same failure or latency conditions.

### A small refusal-and-disconnect experiment

For the Python refresh, a scripted socket peer exercised the tagged CPython 3.15.3 smtplib.py on a local Python 3.13.15 runtime. The fixture observed ENVID, SMTPUTF8 and BODY=8BITMIME on MAIL FROM, NOTIFY on RCPT, and a 450 refusal dictionary alongside an accepted recipient after a successful transfer. An EOF following the DATA terminator raised SMTPServerDisconnected. This checks the tagged module in that fixture. It supplies no cross-library timing data.

[Pinned Python envelope loop](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L878-L911) · [Pinned DATA exchange](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L563-L590)

### How to repeat a comparison

Pin the client, MIME and transport components. Use a disposable loopback relay with identical EHLO capabilities. Capture every envelope reply, the submitted MIME bytes and the final reply seen by the client. Include a lost-final-reply case, a temporary whole-message refusal and mixed recipients. A relay-side capture can show what emerged from a particular run; the caller can act only on the evidence exposed to it.

[SMTP transaction](https://www.rfc-editor.org/rfc/rfc5321.html#section-3.3) · [Delivery status parameters](https://www.rfc-editor.org/rfc/rfc3461.html) · [SJM replay boundary](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java)

### Following the evidence

The scorecard and eight peer radars follow the order of the capability sheets. Each task names the component that supplies it and links to the evidence. The historical links open the original August survey and the progress companion through its December update. Each points to the exact Git revision used here.

[Interactive comparison](https://www.simplejavamail.org/smtp-libraries-across-languages.html) · [Original study](https://github.com/bbottema/simple-java-mail/blob/4409b6d80ac64946870818cdd64d83ebe441a26d/docs/research/simple-java-mail-world-class-smtp-research.pdf) · [Progress record](https://github.com/bbottema/simple-java-mail/blob/744853c6ba5efaf12c2fd2fa0e3197f43d918414/docs/archive/simple-java-mail-world-class-smtp-progress-report-v1.md)
