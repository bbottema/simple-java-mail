# The world-class SMTP framework

**Comparison research · 27 December 2026**

**Simple Java Mail 10.0.0 across eight language ecosystems**

A relay accepts one invoice recipient and refuses another. The client finishes uploading the invoice, then loses the connection before its final DATA reply arrives. What can each client tell the person deciding whether to send it again?

SJM’s worker can send a signed invoice with a separate delivery envelope and give the job runner the recipient results. Vert.x can send from an event loop and group the `DATA` command with the envelope. Chilkat MailMan gives an operator direct tools to inspect SMTP and TLS. MailKit covers binary transfer, and Nodemailer signals when its pool has room for another job.

[SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html) · [Submission receipt](https://github.com/bbottema/simple-java-mail/blob/99f8ac77e3a3062145448d19f526851bca13eaa4/modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSubmissionReceipt.java) · [Vert.x mail client](https://vertx.io/docs/vertx-mail-client/java/) · [Chilkat2 Java MailMan](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html) · [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) · [Nodemailer pool](https://nodemailer.com/smtp/pooled#event-idle)

**One sending place, two queues.** When Billing and Orders are both ready, can the mailer wake a dispatcher, hold the last place before it fetches a job and give both queues a turn? The Dispatch spoke measures these separately from keeping connections open and setting the sending rate.

**One application, two proxy logins.** Network asks whether each client can use its own HTTP or SOCKS5 credentials and whether an application can supply a connection while the client handles SMTP and TLS. SJM’s optional SOCKS module connects directly through the proxy.

**One large invoice, several recipients.** With a compatible relay, SJM groups the envelope commands and can overlap non-final BDAT chunks. MailKit can transfer an unencoded binary body. The command comparison shows where each client waits.

[Dispatch walkthrough](https://www.simplejavamail.org/sending-and-execution.html#section-pull-dispatch) · [Authenticated SOCKS5](https://www.simplejavamail.org/configuration.html#section-proxy-bridge-ports) · [SMTP exchanges](https://www.simplejavamail.org/smtp-libraries-across-languages.html#pipelining)

The comparison covers 14 stacks across eight language ecosystems and 31 checks in ten areas. The interactive world comparison covers 11 stacks. The Java comparison adds Jakarta Mail with Angus, Spring Mail and Commons Email. The asyncio client aiosmtplib appears separately as a reference.

## Reading the comparison

**What earns a point.** Each task has equal weight within its spoke. SMTP has four checks, the other nine spokes have three each. A documented API, the named provider or a supported integration can supply a capability. The evidence identifies the relevant component and any wiring or subclass required.

**How to read the results.** Provided earns the point. Handled elsewhere means the application or another component supplies the step. Opt-in for a default-behavior check earns no default credit. Unverified means the evidence leaves a question open. The chart scales the confirmed checks to three stars per spoke. Each spoke stands on its own.

<!-- smtp-comparison:summary -->

I chose the checks and data points to make the comparison as fair as possible. I applied the same criteria to every stack and included tasks that other libraries handle better than Simple Java Mail.

| Stack | Version | SMTP | Messages | Pooling | Dispatch | Recovery | Diagnostics | Integrations | Relay tools | Network | TLS |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Simple Java Mail (Java) | 10.0.0 | 3/4 | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 | 3/3 |
| MailKit + MimeKit (C# / .NET) | 5.0.0 | 4/4 | 3/3 | 1/3 | 0/3 | 1/3 ? | 3/3 | 1/3 | 2/3 | 3/3 | 2/3 |
| Nodemailer (JavaScript / Node.js) | 10.6.4 | 3/4 | 2/3 | 3/3 | 1/3 | 1/3 ? | 2/3 ? | 1/3 | 1/3 | 3/3 | 2/3 |
| Symfony Mailer (PHP) | 8.2.0 | 1/4 | 3/3 | 2/3 | 2/3 | 1/3 | 2/3 ? | 3/3 | 2/3 | 0/3 | 2/3 |
| PHPMailer (PHP) | 7.5.0 | 2/4 | 2/3 | 1/3 | 0/3 | 2/3 ? | 2/3 ? | 1/3 | 3/3 | 1/3 | 2/3 |
| email + smtplib (Python) | 3.15.3 | 2/4 | 1/3 | 1/3 | 0/3 | 1/3 | 2/3 | 1/3 | 3/3 | 0/3 | 1/3 |
| Mail + Rails Action Mailer (Ruby) | 2.9.1 / 8.1.4.1 | 2/4 | 1/3 | 1/3 | 2/3 | 0/3 ? | 2/3 ? | 3/3 | 3/3 | 0/3 | 2/3 |
| Lettre (Rust) | 0.11.25 | 1/4 | 2/3 | 1/3 | 0/3 | 1/3 | 2/3 | 1/3 | 3/3 | 1/3 | 2/3 |
| go-mail (Go) | 0.8.2 | 2/4 | 2/3 | 1/3 | 0/3 | 0/3 | 2/3 ? | 1/3 | 3/3 | 1/3 | 2/3 |
| Eclipse Vert.x Mail Client (Java) | 5.2.3 | 1/4 | 2/3 | 2/3 | 0/3 | 1/3 | 1/3 | 2/3 | 0/3 | 2/3 | 2/3 |
| Chilkat MailMan (Java) | 11.8.0 | 2/4 ? | 3/3 | 1/3 | 0/3 | 1/3 | 2/3 ? | 0/3 | 3/3 | 2/3 ? | 2/3 |
| Jakarta Mail / Angus | with SJM 10.0.0 | 3/4 | 1/3 | 1/3 | 0/3 | 1/3 | 2/3 | 2/3 | 2/3 | 2/3 | 2/3 |
| Spring Mail | 7.1.0 | 2/4 | 1/3 | 2/3 | 2/3 | 2/3 | 2/3 | 3/3 | 2/3 | 2/3 | 2/3 |
| Commons Email | 2.0.0-M1 | 2/4 | 1/3 | 0/3 | 0/3 | 1/3 | 2/3 | 2/3 | 2/3 | 2/3 | 1/3 |

<!-- /smtp-comparison:summary -->

A question mark flags an unverified check. The individual profiles link to sources.

## Radar profiles

Each chart compares Simple Java Mail with one other stack. Rings mark one, two and three stars. A question mark in Markdown or a hollow dot in the PDF flags unverified evidence.

<!-- smtp-comparison:radars -->

### MailKit + MimeKit (C# / .NET) 5.0.0

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery ?"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["MailKit + MimeKit (C# / .NET)"]{3,3,1,0,1,3,1,2,3,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for MailKit + MimeKit in Recovery (1).

### Nodemailer (JavaScript / Node.js) 10.6.4

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery ?"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Nodemailer (JavaScript / Node.js)"]{2.25,2,3,1,1,2,1,1,3,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for Nodemailer in Recovery (1), Diagnostics (1).

### Symfony Mailer (PHP) 8.2.0

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Symfony Mailer (PHP)"]{0.75,3,2,2,1,2,3,2,0,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for Symfony Mailer in Diagnostics (1).

### PHPMailer (PHP) 7.5.0

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery ?"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["PHPMailer (PHP)"]{1.5,2,1,0,2,2,1,3,1,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for PHPMailer in Recovery (1), Diagnostics (1).

### email + smtplib (Python) 3.15.3

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["email + smtplib (Python)"]{1.5,1,1,0,1,2,1,3,0,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Mail + Rails Action Mailer (Ruby) 2.9.1 / 8.1.4.1

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery ?"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Mail + Rails Action Mailer (Ruby)"]{1.5,1,1,2,0,2,3,3,0,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for Mail + Rails Action Mailer in Recovery (1), Diagnostics (1).

### Lettre (Rust) 0.11.25

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Lettre (Rust)"]{0.75,2,1,0,1,2,1,3,1,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### go-mail (Go) 0.8.2

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["go-mail (Go)"]{1.5,2,1,0,0,2,1,3,1,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for go-mail in Diagnostics (1).

### Eclipse Vert.x Mail Client (Java) 5.2.3

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Eclipse Vert.x Mail Client (Java)"]{0.75,2,2,0,1,1,2,0,2,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Chilkat MailMan (Java) 11.8.0

```mermaid
radar-beta
  axis protocol["SMTP ?"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics ?"], integration["Integrations"], relay["Relay tools"], network["Network ?"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Chilkat MailMan (Java)"]{1.5,3,1,0,1,2,0,3,2,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

Open checks for Chilkat MailMan in SMTP (1), Diagnostics (1), Network (1).

### Jakarta Mail / Angus with SJM 10.0.0

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Jakarta Mail / Angus"]{2.25,1,1,0,1,2,2,2,2,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Spring Mail 7.1.0

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Spring Mail"]{1.5,1,2,2,2,2,3,2,2,2}
  min 0
  max 3
  ticks 3
  graticule polygon
```

### Commons Email 2.0.0-M1

```mermaid
radar-beta
  axis protocol["SMTP"], messages["Messages"], workload["Pooling"], dispatch["Dispatch"], recovery["Recovery"], diagnostics["Diagnostics"], integration["Integrations"], relay["Relay tools"], network["Network"], tls["TLS"]
  curve sjm["SJM 10.0.0"]{2.25,3,3,3,3,3,3,3,3,3}
  curve peer["Commons Email"]{1.5,1,0,0,1,2,2,2,2,1}
  min 0
  max 3
  ticks 3
  graticule polygon
```

<!-- /smtp-comparison:radars -->

## SMTP command comparison

A sender can save a round trip by grouping commands. The first two columns show how it presents the envelope. The next two show how it uploads content. The last asks whether a binary attachment can travel without MIME transfer encoding.

<!-- smtp-comparison:commands -->

| Client | Envelope PIPELINING | DATA in the group | CHUNKING via BDAT | Pipelined BDAT chunks | BINARYMIME |
| --- | --- | --- | --- | --- | --- |
| [Simple Java Mail](https://github.com/eclipse-ee4j/angus-mail/pull/220) | Yes | No | Yes | Yes | No |
| [MailKit + MimeKit](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2444-L2472) | Yes | No | Yes | No | Yes |
| [Nodemailer](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts#L2069-L2075) | Yes | Yes | No | No | No |
| [Symfony Mailer](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php#L199-L225) | No | No | No | No | No |
| [PHPMailer](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1215-L1232) | No | No | No | No | No |
| [email + smtplib](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L878-L911) | No | No | No | No | No |
| [Mail + Rails Action Mailer](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L1001-L1010) | No | No | No | No | No |
| [Lettre](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L189-L227) | No | No | No | No | No |
| [go-mail](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L223-L246) | No | No | No | No | No |
| [Eclipse Vert.x Mail Client](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L123-L183) | Yes | Yes | No | No | No |
| [Chilkat MailMan](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpPipelining) | Yes | Yes | Unverified | Unverified | Unverified |
| [Jakarta Mail / Angus](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1363-L1385) | Yes | No | Yes | Yes | No |
| [Spring Mail](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1288-L1305) | No | No | Yes | No | No |
| [Commons Email](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L1282-L1298) | No | No | Yes | No | No |

<!-- /smtp-comparison:commands -->

**How to read the table.** Yes means the client supports the behavior on a compatible connection, including when it requires configuration. No describes the reviewed send path. The sender still needs a positive reply to DATA before sending any content. A single BDAT LAST counts as CHUNKING and has no earlier chunks to overlap.

The SMTP spoke counts envelope PIPELINING and BINARYMIME alongside SMTPUTF8 and envelope DSN. Grouping DATA and overlapping chunks are separate details of the exchange. A faster exchange earns no extra points.

[Envelope grouping](https://www.rfc-editor.org/rfc/rfc2920.html#section-3.1) · [CHUNKING and BINARYMIME](https://www.rfc-editor.org/rfc/rfc3030.html#section-2) · [MailKit single final chunk](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2200-L2220) · [Angus chunk handling](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L3800-L3846)

## Where does the sender wait for a reply?

Sending to a buyer and a warehouse involves two different waits. First the client presents the sender and both recipients. Then it transfers the invoice. The two waits have different rules.

### The envelope round trip

On a multi-recipient submission, a sequential client waits for a reply after MAIL FROM and each RCPT TO. A client using RFC 2920 may group eligible commands after the relay advertises PIPELINING. It must still match each reply to its command in order. A refused warehouse address stays refused even when the buyer’s address succeeds.

[RFC 2920, §3.1](https://www.rfc-editor.org/rfc/rfc2920.html#section-3.1)

### Which commands travel together?

Angus groups `MAIL FROM` and `RCPT TO` on a compatible connection when the relay advertises PIPELINING. It checks every reply before issuing `DATA` or the first `BDAT`. Vert.x and Nodemailer can include `DATA` in the envelope group. They still wait for permission to upload.

Angus defaults `mail.smtp.pipelining` and `mail.smtps.pipelining` to off. SJM enables negotiation by default for Angus sessions it creates. A caller-supplied session keeps its own choice unless explicitly overridden. Incompatible sockets, including the checked SOCKS route, use sequential commands.

[Angus #220](https://github.com/eclipse-ee4j/angus-mail/pull/220) · [SJM #699](https://github.com/bbottema/simple-java-mail/issues/699) · [SJM session defaults](https://github.com/bbottema/simple-java-mail/blob/9aa8a08d8a86892e5c6aae70e7304d33458ada21/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpPipeliningConfigurationTest.java#L28-L76) · [Socket eligibility](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L250-L276)

### Can the client keep uploading while replies are coming back?

With a positive chunk size and a compatible relay advertising CHUNKING and PIPELINING, Angus lets up to 16 non-final chunks or 1 MiB of data remain unacknowledged, whichever limit comes first. Chunks larger than 512 KiB travel sequentially. Angus checks earlier replies before sending the final chunk. BINARYMIME independently permits an unencoded binary body.

[RFC 3030, §§2–3](https://www.rfc-editor.org/rfc/rfc3030.html#section-2) · [Angus #266](https://github.com/eclipse-ee4j/angus-mail/pull/266) · [SJM #990](https://github.com/bbottema/simple-java-mail/issues/990)

### What was actually exercised

The recorded 5 December focused Angus run at c6e639b passed 40 tests across eight classes. Earlier repeated-send checks covered plain SMTP, STARTTLS and implicit TLS. The downstream enabled/disabled Windows JDK 17 comparison used SJM 126994a and Angus e1fa8ff. Each reported 9,056 passes and four skips. These are historical verification results for those revisions. These runs exercised the envelope exchange. The separate chunk implementation is linked above.

[Upstream tests at c6e639b](https://github.com/eclipse-ee4j/angus-mail/blob/c6e639bb93f76737ca76eb6d92002a21e208d1e0/providers/angus-mail/src/test/resources/org/eclipse/angus/mail/smtp/README.md) · [Recorded SJM and Angus results](https://github.com/bbottema/simple-java-mail/blob/d86369532f87a61449816e7e56aef30124cd84aa/docs/research/699-angus-sslengine-completion-results.md) · [Angus CI run](https://github.com/eclipse-ee4j/angus-mail/actions/runs/47457240440)

### What earns SMTP credit

SJM and standalone Angus earn 3/4 for SMTPUTF8, envelope DSN and envelope PIPELINING. The managed transport requires binary attachments to be encoded. Vert.x earns 1/4. Chilkat earns 2/4 with binary-body transfer unverified. MailKit earns all four.

[RFC 3030, §§2-3](https://www.rfc-editor.org/rfc/rfc3030.html) · [SJM binary-body fixture](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpContentNegotiationCharacterizationTest.java) · [MailKit binary-body path](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs)

## When to claim a job and how to reach the relay

### Can the worker wait before taking an invoice?

Suppose signing a PDF takes ten seconds. An SMTP pool signal tells a producer when to look for work. A reserved place or a worker already available before the claim can avoid starting those ten seconds prematurely. A third check asks how the system shares limited capacity between two sources.

SJM supplies all three. Nodemailer can wake a producer as its pool frees up. With Spring Integration, two polling endpoints can share a bounded executor and receive work only after a worker starts. Symfony Messenger can fetch one message at a time from prioritized receivers. Rails Solid Queue caps database claims at free worker capacity and supports ordered queues. Strict priority may delay one source indefinitely. Taking turns gives eligible listeners opportunities without promising equal delivery counts.

[Shared Mailer](https://www.simplejavamail.org/sending-and-execution.html#section-sharing-a-mailer) · [Nodemailer idle event](https://nodemailer.com/smtp/pooled#event-idle) · [Spring poller](https://github.com/spring-projects/spring-integration/blob/v7.2.0/spring-integration-core/src/main/java/org/springframework/integration/endpoint/AbstractPollingEndpoint.java#L336-L351) · [Messenger worker](https://github.com/symfony/messenger/blob/v8.2.0/Worker.php#L145-L225) · [Solid Queue claims](https://github.com/rails/solid_queue/blob/v1.7.2/lib/solid_queue/worker.rb#L35-L49)

### Can the fifth connection open?

With a live limit of four, the fifth simultaneous sender must wait or be turned away. SJM, Nodemailer and Vert.x can enforce this in an SMTP pool. Lettre’s maximum limits idle connections kept after a send. If all connections are busy, a new send can open another. Pooling also scores connection reuse and an explicit sending rate. A worker count alone does not establish a pool limit.

[SJM pool size](https://www.simplejavamail.org/smtp-connection-pooling.html#option-mailer) · [Nodemailer limit](https://nodemailer.com/smtp/pooled#transport-options) · [Vert.x maximum](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L601-L646) · [Lettre idle limit](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/pool/mod.rs#L34-L44)

### Can two customers use different proxy credentials?

Set the route and credentials on each client. MailKit, Nodemailer and SJM support both authenticated HTTP tunnels and SOCKS5 logins. Nodemailer uses its supported socks package adapter. SJM uses the optional authenticated SOCKS module. Vert.x and Chilkat also expose both routes. A JVM-wide login cannot select different credentials per client.

The custom-connection check asks whether an application can supply a socket, stream or dialer and retain SMTP and at least one library-managed TLS mode. Each route is assessed on its own. A specific SSH tunnel, an already authenticated SMTP session or a private method alone does not qualify.

[MailKit proxy](https://mimekit.net/docs/html/P_MailKit_MailService_ProxyClient.htm) · [Nodemailer adapters](https://nodemailer.com/smtp/proxies) · [Direct SOCKS5](https://www.simplejavamail.org/configuration.html#section-proxy-bridge-ports) · [Vert.x proxy test](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/test/java/io/vertx/tests/mail/client/MailProxyTest.java#L55-L69) · [Chilkat SOCKS5](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SocksUsername)

## Pull-based dispatch with Nodemailer and Simple Java Mail

<!-- smtp-comparison:dispatch -->

Both libraries earn three stars for Pooling. They reuse connections, cap their number and limit the sending rate. Dispatch asks who holds your place while you fetch and prepare the next email.

### Billing and Orders both want the last place

One SMTP connection is free. Billing checks `isIdle()` and starts fetching an invoice. Before the database answers, Orders checks the same Nodemailer pool and sees the same opening. Both can take a job. If the connection is busy when the second email arrives, the pool queues it. Suppose instead that Billing and Orders ask a shared SJM Mailer for a grant. With one sending place left, only one dispatcher starts fetching. The other job stays in the database.

### When should the next job leave the queue?

| What you want to do | Nodemailer | Simple Java Mail |
| --- | --- | --- |
| Fetch work as the pool frees up | Listen for `idle` and check `isIdle()` before taking another job. | Use `onPoolCapacity` to wake your dispatcher. Check again with `hasPoolCapacity()`. |
| Start signing an invoice while all connections are busy | Your application decides how many invoices to prepare ahead of time. | Use `onAsyncCapacity` to find out when the Mailer can take work, even if the pool is full. |
| Hold a place before claiming a job | Coordinate the dispatchers in your application. Checking the pool leaves its capacity available to both. | With `onAdmissionGranted`, the callback gets a place for one send. Returning without using it gives the place back. |
| Check the pool again before taking the job | Call `isIdle()` again after your application gives a dispatcher its turn. | `onAdmissionGrantedWhenPoolHasRoom` rechecks the pool after securing a place. If the pool filled up, the Mailer waits before calling you. |
| Share openings between queues | Your dispatcher chooses which queue to read on each opening. | Register each queue separately. Waiting grant handlers take turns getting offers. Your application still chooses the job within each queue. |
| Limit parallel preparation or pause one queue | Set limits and pause workers in your queue consumer. | Set `withParallelism` per listener. You can `pause()`, `resume()` or `wakeUp()` one registration independently. |

For one dispatcher fetching ready-made emails, a signal may be all you need. If signing each invoice takes ten seconds, a grant lets you check that you have a place to send it before spending those ten seconds.

A grant holds one place on the Mailer’s built-in executor, which needs a finite queue for these callbacks. Other senders can still take an SMTP connection while you prepare the email. In either library, your application claims the job and decides when to acknowledge it.

[Nodemailer’s pull example](https://nodemailer.com/smtp/pooled#event-idle) · [What isIdle() checks](https://github.com/nodemailer/nodemailer/blob/5b2e8b47054ec6c29950ba4f566620193a9f5299/src/smtp-pool/index.ts#L731-L736) · [SJM signals and grants](https://www.simplejavamail.org/sending-and-execution.html#section-pull-dispatch) · [RelayDesk’s customer queues](https://www.simplejavamail.org/case-studies/relaydesk.html#when-a-customer-s-pool-has-room) · [Polar Meridian’s bulk mail](https://www.simplejavamail.org/case-studies/polar-meridian.html#leave-most-of-the-queue-in-the-database)

<!-- /smtp-comparison:dispatch -->

## Three failure boundaries for one invoice

The SMTP transcript, the application job and a later delivery report describe different moments. Choose the next action from the evidence that survived.

### Two contacts, one refusal

The buyer’s RCPT succeeds and the warehouse receives 450. SJM can continue to DATA when the sending policy allows partial progress. A confirmed transfer then leaves the declined address as a possible retry candidate. MailKit’s default refusal hook throws. An overriding request can continue and recover accepted and rejected lists. Python returns a refusal dictionary on partial success. These are three ways to preserve information the warehouse job can use.

[SJM partial send](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L221) · [MailKit request](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendRequest.cs) · [Python SMTP.sendmail](https://docs.python.org/3/library/smtplib.html#smtplib.SMTP.sendmail)

### The final 250 disappears

After the final DATA terminator has gone out, an EOF can leave the queue state at the relay unknowable to the client. SJM can issue UNKNOWN and flag DUPLICATE_RISK. Python can raise SMTPServerDisconnected. Capturing that exception still leaves the application with a reconciliation job. Save the original attempt, its envelope and its recipient evidence before deciding whether another submission is allowed.

[SMTP acceptance boundary](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.2.5) · [SJM unknown acceptance](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L464) · [Python disconnect during DATA](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L387-L411)

### A web process exits before SMTP starts

A producer saved a signed invoice and two delivery addresses in a JDBC-backed Spring queue, then exited. A separate worker sent the saved job. Both paths preserved the signed bytes. The stock Spring handler sent the invoice to the buyer named in its headers. The SJM endpoint used the separate delivery envelope to include the archive mailbox and returned a receipt with the application’s job ID in the reply headers. Symfony routes mail through Messenger. Rails queues the mailer action with Active Job. Each stack earns the hand-off point when configured with persistent storage.

[Signed-invoice comparison at implementation](https://github.com/bbottema/simple-java-mail/blob/62bfb15034e2b4fa358dbae2ebb3c8a2d656d215/docs/plans/988-integration-toolbox.md#signed-invoice-comparison) · [SJM worker and Spring endpoint](https://www.simplejavamail.org/integration-toolbox.html#section-spring-messaging) · [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) · [Rails and Solid Queue](https://github.com/rails/solid_queue/tree/v1.7.2)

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

The same ten spokes apply to Simple Java Mail 9.3.11 and 10.0.0, and to Angus 2.0.5 and the Angus transport used by SJM 10.

### What changed since the August study

The August study asked for clearer retry decisions, workload limits, telemetry and stronger extension handling. SJM added typed outcomes, managed execution, connection failover, bounded retries and live progress. The Integration Toolbox brings Integrations from 2/3 to 3/3. Its worker sends a claimed job through a configured Mailer and returns submission evidence to the job runner.

SJM already reused connections and limited the size of the live pool. Explicit rates raise Pooling from 2/3 to 3/3. [Capacity signals](https://www.simplejavamail.org/sending-and-execution.html#section-pull-dispatch), [grants before claiming work](https://www.simplejavamail.org/sending-and-execution.html#section-pool-grant) and [shared turns](https://www.simplejavamail.org/sending-and-execution.html#section-sharing-a-mailer) raise Dispatch from 0/3 to 3/3.

[Original August research](https://github.com/bbottema/simple-java-mail/blob/4409b6d80ac64946870818cdd64d83ebe441a26d/docs/research/simple-java-mail-world-class-smtp-research.pdf) · [Competitive progress record](https://github.com/bbottema/simple-java-mail/blob/744853c6ba5efaf12c2fd2fa0e3197f43d918414/docs/archive/simple-java-mail-world-class-smtp-progress-report-v1.md) · [Submission retry tests](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java) · [Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html)

### Message integrity and operations

SJM can [preview delivery addresses](https://www.simplejavamail.org/debugging.html#section-preview-envelope) across routes without reading attachments. It can rehearse a message, submit exact EML and apply DKIM, S/MIME or OpenPGP. MimeKit also supplies substantial cryptographic APIs. Check where each integration fixes the final bytes and which component protects them.

[SJM rehearsal evidence](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailerRehearsalTest.java) · [Exact message inspection](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/email/internal/ExactEmailProtectionInspectionTest.java) · [MimeKit S/MIME](https://mimekit.net/docs/html/T_MimeKit_Cryptography_ApplicationPkcs7Mime.htm)

### Where relay operators have a different choice

The [recipient probe](https://www.simplejavamail.org/debugging.html#section-probe-recipients) raises SJM’s Relay tools score from 2/3 to 3/3, level with Chilkat. On loopback, SJM recorded a login, one accepted and one refused recipient, then reset before upload. Chilkat’s `VerifyRecips` checks the same stage. Python, Ruby and PHPMailer expose named operations. SJM uses Angus for custom commands. Only an actual submission can establish content acceptance.

SJM earns 3/3 on TLS and Chilkat 11.8.0 earns 2/3. Both can require encryption and accept two approved relay keys during rotation. On a TLS connection, SJM checks the chain and hostname by default. Chilkat requires enabling both checks. SJM’s ordinary SMTP strategy can continue in plaintext if STARTTLS is absent. [SJM public-key pinning](https://www.simplejavamail.org/security.html#section-relay-key-pinning) requires mandatory TLS.

[Chilkat recipient check](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#VerifyRecips) · [Chilkat public-key pins](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#TlsPinSet) · [Chilkat certificate defaults](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireSslCertVerify) · [SJM transport strategies](https://www.simplejavamail.org/security.html#section-transport-strategy-tls) · [SJM connection probe](https://www.simplejavamail.org/debugging.html#section-smtp-capabilities)

### How far the results travel

The chart records features available through the selected components. A configured queue bound, mandatory TLS policy, reusable session and signing identity each need application-specific settings. A custom transport can expose fewer facts than managed Angus. Operators comparing speed need the same relay, network delay, recipient list, payload, concurrency, pool size and success criteria. Report both uncertain submissions and confirmed relay acceptance in that experiment.

[SJM progress boundaries](https://github.com/simple-java-mail/simplejavamail.org/blob/cbae9e665eb1d115d8f0c275b7c684bc3a3a8860/src/pages/analyzing-send-results.hbs#L678) · [SJM connection failover tests](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/FailoverSmtpContractTest.java) · [SMTP submission standard](https://www.rfc-editor.org/rfc/rfc6409.html)

### Growth on the same checks

Both SMTP scores rise with envelope PIPELINING. SJM already offered client-specific SOCKS5 credentials through a local bridge. Direct authentication removes that bridge and its port configuration, so the Network score stays at three. The new Dispatch spoke records when a job leaves the outbox.

<!-- smtp-comparison:growth -->

### Simple Java Mail

| Spoke | 9.3.11 | 10.0.0 |
| --- | --- | --- |
| SMTP | 2/4 | 3/4 |
| Pooling | 2/3 | 3/3 |
| Dispatch | 0/3 | 3/3 |
| Recovery | 1/3 | 3/3 |
| Diagnostics | 2/3 | 3/3 |
| Integrations | 2/3 | 3/3 |
| Relay tools | 2/3 | 3/3 |
| TLS | 2/3 | 3/3 |

### Eclipse Angus

| Spoke | 2.0.5 | with SJM 10 |
| --- | --- | --- |
| SMTP | 2/4 | 3/4 |

<!-- /smtp-comparison:growth -->

<!-- smtp-comparison:profiles -->

## Simple Java Mail (Java) · 10.0.0

[Simple Java Mail (Java) 10.0.0](https://www.simplejavamail.org/migration-notes-10.0.0.html)

**SMTP exchange.** SJM enables PIPELINING by default on Angus sessions it creates. Angus checks replies to `MAIL FROM` and `RCPT TO` before issuing `DATA` or the first `BDAT`. A supplied session keeps its setting unless explicitly overridden. [BDAT handling](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L250-L282)

### SMTP protocol coverage · 3/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | By default, an address such as `josé@example.org` requires SMTPUTF8 on the sending connection. | [SJM + managed Angus](https://www.simplejavamail.org/sending-and-execution.html#section-international-mail) |
| Request delivery status notifications on the envelope | Provided | Set an envelope ID, return-content preference and notification conditions on an email. | [SJM delivery options](https://www.simplejavamail.org/email-composition.html#section-delivery-status-notification) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The managed transport rejects a binary transfer encoding before MAIL FROM, even when the relay advertises BINARYMIME. Encode the attachment for transport. | [SJM transport test](https://github.com/bbottema/simple-java-mail/blob/a77c1c3d94563c43c4bed85ab78433feb2949322/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpContentNegotiationCharacterizationTest.java#L278) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | SJM enables PIPELINING by default on Angus sessions it creates. Angus checks replies to `MAIL FROM` and `RCPT TO` before issuing `DATA` or the first `BDAT`. A supplied session keeps its setting unless explicitly overridden. | [Angus envelope PIPELINING](https://github.com/eclipse-ee4j/angus-mail/pull/220) · [SJM session defaults](https://github.com/bbottema/simple-java-mail/blob/9aa8a08d8a86892e5c6aae70e7304d33458ada21/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpPipeliningConfigurationTest.java#L28-L76) |

### Message construction and protection · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Give the builder the bodies and resources. SJM selects the multipart structure. | [SJM email builder](https://www.simplejavamail.org/rfc-compliant.html#section-how) |
| DKIM-sign outgoing mail | Provided | Use a signing domain, selector and private key on the message or as a Mailer default. | [SJM DKIM module](https://www.simplejavamail.org/security.html#section-sending-dkim) |
| Encrypt message content for an S/MIME recipient | Provided | Encrypt with the recipient’s certificate, including attachments in the protected content. | [SJM S/MIME module](https://www.simplejavamail.org/security.html#section-smime-encrypt-statement) |

### Pooling and pacing · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | A reusable Mailer leases connections from a bounded pool. | [SJM batch module](https://www.simplejavamail.org/smtp-connection-pooling.html#option-mailer) |
| Set an explicit sending rate | Provided | Set a message or recipient allowance per period. Mailers in one factory can share a rate group. | [SJM sending limits](https://www.simplejavamail.org/sending-and-execution.html#section-sending-limits) |
| Cap simultaneous connections in a shared SMTP pool | Provided | Set `withMaxSize` on the pool to bound open connections to the relay, including connections in use. | [SJM pool settings](https://www.simplejavamail.org/smtp-connection-pooling.html#option-mailer) · [Two dispatchers, one opening](https://www.simplejavamail.org/smtp-libraries-across-languages.html#example-nodemailer) |

### Dispatching jobs from a queue · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Provided | Use `onPoolCapacity` to wake your dispatcher before it reads the outbox. Recheck with `hasPoolCapacity()`. | [SJM capacity signals](https://www.simplejavamail.org/sending-and-execution.html#section-pull-dispatch) · [Two dispatchers, one opening](https://www.simplejavamail.org/smtp-libraries-across-languages.html#example-nodemailer) |
| Secure a worker or sending place before claiming a job | Provided | A grant holds one place on a bounded Mailer while you prepare the email. You can also wait for a fresh pool check. SMTP connections stay available. | [SJM grant callbacks](https://www.simplejavamail.org/sending-and-execution.html#section-pool-grant) |
| Coordinate two sources sharing limited sending capacity | Provided | Register both queues on one Mailer. Eligible listeners take turns receiving offers. Each can pause independently. Send order can differ. | [SJM listener turns](https://www.simplejavamail.org/sending-and-execution.html#section-sharing-a-mailer) |

### Submission outcomes and recovery · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Opt into partial sending. The receipt records each recipient’s outcome and identifies eligible retry candidates. | [SJM submission receipt](https://www.simplejavamail.org/analyzing-send-results.html#section-partial-send) |
| Expose uncertain acceptance after a lost final reply | Provided | A lost reply after message termination can yield `UNKNOWN` and `DUPLICATE_RISK`. The application can hold the job for review. | [SJM submission receipt](https://www.simplejavamail.org/analyzing-send-results.html#section-unknown-acceptance) |
| Configure a second SMTP relay for failover | Provided | An eligible connection failure can select an approved backup. The same send keeps its deadline and produces one outcome. | [SJM Mailer](https://www.simplejavamail.org/smtp-connection-failover.html#section-policy) |

### Diagnostics · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | `probe().withAuthentication().connection()` reports greeting, TLS and authentication on a dedicated connection. | [SJM connection probe](https://www.simplejavamail.org/debugging.html#section-smtp-capabilities) |
| Inspect an SMTP protocol trace | Provided | Enable the session debug output when investigating a protocol exchange. | [Jakarta Mail / Angus](https://www.simplejavamail.org/debugging.html#section-debug-logging) |
| Observe upload byte counts while a send is running | Provided | The progress observer exposes uploaded MIME bytes when the managed provider observes the transfer. | [SJM progress observer + managed Angus](https://www.simplejavamail.org/analyzing-send-results.html#section-live-progress) |

### Ready-made integrations · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Supply a `CustomMailer` to handle the send at the application boundary. | [SJM custom Mailer](https://www.simplejavamail.org/configuration.html#section-custom-mailer) |
| Use a mail service wired by a first-party framework integration | Provided | Bind application properties and inject the configured Mailer into a Spring bean. | [SJM Spring Boot starter](https://www.simplejavamail.org/spring.html#section-spring-beans) |
| Hand a send to a durable queue through a first-party integration | Provided | The worker sends a job your application has claimed from durable storage. It returns the SMTP receipt on success and preserves any available receipt on failure. The Spring endpoint passes that result to the flow. Your application controls storage, acknowledgements and redelivery. | [SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html#section-send-claimed-job) · [Spring reply and error paths](https://www.simplejavamail.org/integration-toolbox.html#section-spring-messaging) · [Runnable outbox](https://www.simplejavamail.org/patterns/transaction-outbox.html#follow-one-job) |

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Inspect the EHLO capabilities on a fresh connection, including the snapshot after STARTTLS when available. | [SJM connection probe](https://www.simplejavamail.org/debugging.html#section-smtp-capabilities) |
| Try envelope recipients and stop before sending content | Provided | `probe().recipients(email)` tries MAIL and RCPT without uploading content. It resets a usable transaction and keeps replies already received. Use `allRoutes()` to compare relays. | [SJM recipient probe](https://www.simplejavamail.org/debugging.html#section-probe-recipients) |
| Issue a custom SMTP command and read its reply | Provided | Open a separate Angus transport from the Mailer’s Session. Its simpleCommand and getLastServerResponse expose the exchange. This is a provider API outside the managed send. | [Mailer Session + Angus SMTPTransport](https://github.com/bbottema/simple-java-mail/blob/99f8ac77e3a3062145448d19f526851bca13eaa4/modules/core-module/src/main/java/org/simplejavamail/api/mailer/Mailer.java#L55-L62) · [Angus SMTP command API](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L3322-L3340) |

### Network routes and proxy authentication · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set `mail.smtp.proxy.host`, port, user and password for the Session. Angus opens the HTTP tunnel. | [Angus HTTP proxy](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L836-L870) |
| Set SOCKS5 credentials per client | Provided | Give each Mailer its own proxy credentials. The optional module connects directly through the proxy without a local bridge or JVM-wide authenticator. | [SJM authenticated SOCKS5](https://www.simplejavamail.org/configuration.html#section-proxy-bridge-ports) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Supply the transport socket factory through Session properties. Angus applies the TLS settings independently. | [Angus transport socket](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L629-L646) |

### TLS to the submission relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | SMTP_TLS requires a STARTTLS upgrade and SMTPS starts inside TLS. The default SMTP strategy can continue in plaintext if STARTTLS is absent. | [SJM transport strategies](https://www.simplejavamail.org/security.html#section-transport-strategy-tls) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | With ordinary settings a TLS connection checks both the JVM trust chain and the relay hostname. | [Managed SJM TLS](https://www.simplejavamail.org/security.html#section-transport-strategy-smtp) |
| Configure overlapping public-key pins for relay key rotation | Provided | TlsConfig accepts overlapping SHA-256 SPKI fingerprints or X.509 certificates. Each new connection checks the relay key alongside trust and hostname verification. | [SJM relay key rotation](https://www.simplejavamail.org/security.html#section-relay-key-pinning) |

## MailKit + MimeKit (C# / .NET) · 5.0.0

[MailKit + MimeKit (C# / .NET) 5.0.0](https://www.nuget.org/packages/MailKit/5.0.0)

**SMTP exchange.** MailKit groups MAIL FROM and RCPT TO when available. It waits for their replies before DATA. For binary content it can send one `BDAT … LAST` command. [BDAT handling](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2200-L2220)

### SMTP protocol coverage · 4/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client negotiates SMTPUTF8 for an international envelope. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) |
| Request delivery status notifications on the envelope | Provided | `SmtpSendRequest` carries the envelope ID, return type and notification conditions, including a per-recipient hook. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpSendRequest.cs) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Provided | For a binary body and a capable relay, the client can request BODY=BINARYMIME and transfer the message with BDAT. | [MailKit SMTP](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | MailKit groups MAIL FROM and RCPT TO when available. It waits for their replies before DATA. For binary content it can send one `BDAT … LAST` command. | [SMTP command path](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2444-L2472) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | Synchronize access to a client and manage the number of connected clients in the application. | [MailKit SmtpClient](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L221-L236) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | The application owns the set of connected clients and signals when one becomes available. | [MailKit SMTP](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | Acquire a worker or a permit in the application before reading a job. | [MailKit sender](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | Your dispatcher selects the queue to read next. | [Application queues](https://mimekit.net/docs/html/T_MailKit_Net_Smtp_SmtpClient.htm) |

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

### Working directly with a relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Read Capabilities after connecting to see the negotiated SMTP features. | [MailKit SmtpClient](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L245-L260) |
| Try envelope recipients and stop before sending content | Handled elsewhere | Verify uses SMTP VRFY. A MAIL/RCPT trial without content would need a separate envelope exchange. | [Application envelope exchange](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L2750-L2788) |
| Issue a custom SMTP command and read its reply | Provided | A derived SmtpClient can invoke the documented protected SendCommand and receive an SmtpResponse. | [MailKit SMTP extension hook](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L742-L779) |

### Network routes and proxy authentication · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Give the proxy client its credentials and assign it to the SMTP client. | [MailKit HttpProxyClient](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Proxy/HttpProxyClient.cs#L78-L94) |
| Set SOCKS5 credentials per client | Provided | Set the SMTP client’s ProxyClient to a Socks5Client with its own NetworkCredential. | [MailKit Socks5Client](https://mimekit.net/docs/html/P_MailKit_MailService_ProxyClient.htm) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Pass a connected stream, expected host and TLS options to Connect. MailKit handles TLS and SMTP. | [MailKit stream connection](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L1684-L1724) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Select StartTls to require the upgrade, or SslOnConnect for implicit TLS. | [MailKit SecureSocketOptions](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/Net/Smtp/SmtpClient.cs#L1423-L1442) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | The default callback accepts only SslPolicyErrors.None, including the chain and expected host checks. | [MailKit TLS validation](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/MailService.cs#L453-L487) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | A ServerCertificateValidationCallback can check public keys and keep the standard TLS errors binding. The application owns the pin list and comparison. | [Application validation callback](https://github.com/jstedfast/MailKit/blob/5.0.0/MailKit/MailService.cs#L220-L239) |

## Nodemailer (JavaScript / Node.js) · 10.6.4

[Nodemailer (JavaScript / Node.js) 10.6.4](https://github.com/nodemailer/nodemailer/tree/v10.6.4)

**SMTP exchange.** With PIPELINING advertised, Nodemailer batches the envelope commands and the DATA command. It waits for permission before streaming message content.

### SMTP protocol coverage · 3/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | An international local part adds SMTPUTF8 to MAIL FROM when the relay advertises it. | [Nodemailer SMTP](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts) |
| Request delivery status notifications on the envelope | Provided | The message’s `dsn` options supply ENVID, RET, NOTIFY and ORCPT. | [Nodemailer SMTP](https://nodemailer.com/message/dsn) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The checked transport sends message content with DATA. Binary attachments can travel as encoded MIME parts. | [Nodemailer SMTP connection](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | With PIPELINING advertised, Nodemailer batches the envelope commands and the DATA command. It waits for permission before streaming message content. | [SMTP command path](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts#L2069-L2075) |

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
| Cap simultaneous connections in a shared SMTP pool | Provided | Set `maxConnections` on a pooled transporter to cap simultaneous connections. | [Nodemailer maxConnections](https://nodemailer.com/smtp/pooled#transport-options) · [Two dispatchers, one opening](https://www.simplejavamail.org/smtp-libraries-across-languages.html#example-nodemailer) |

### Dispatching jobs from a queue · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Provided | Listen for `idle` and check `isIdle()` before pulling another job. The check leaves the opening available to other senders. | [Nodemailer SMTP pool](https://nodemailer.com/smtp/pooled#event-idle) · [isIdle() implementation](https://github.com/nodemailer/nodemailer/blob/5b2e8b47054ec6c29950ba4f566620193a9f5299/src/smtp-pool/index.ts#L731-L736) · [Two dispatchers, one opening](https://www.simplejavamail.org/smtp-libraries-across-languages.html#example-nodemailer) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | A positive check leaves the opening available to others. Reserve a worker in the application before reading an expensive job. | [Nodemailer isIdle()](https://github.com/nodemailer/nodemailer/blob/5b2e8b47054ec6c29950ba4f566620193a9f5299/src/smtp-pool/index.ts#L731-L736) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The pool schedules submitted messages. Your producer chooses between external queues before fetching. | [Nodemailer idle handler](https://nodemailer.com/smtp/pooled#event-idle) |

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

### Working directly with a relay · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | The SMTP connection returns the server’s EHLO lines in the envelope result when available. They describe the connection used for that send. | [Nodemailer SMTP result](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts#L2834-L2850) |
| Try envelope recipients and stop before sending content | Handled elsewhere | The documented SMTPConnection send operation accepts an envelope and content together. verify checks the connection and credentials. | [Application SMTP client](https://nodemailer.com/smtp/smtp-connection) |
| Issue a custom SMTP command and read its reply | Handled elsewhere | Custom authentication has a command helper during AUTH. The ordinary SMTPConnection API exposes sending and reset. An arbitrary command exchange after login needs another implementation. | [Application SMTP client](https://nodemailer.com/smtp/smtp-connection) |

### Network routes and proxy authentication · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set the proxy URL with credentials. The transporter establishes the tunnel. | [HTTP CONNECT](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/http-proxy-client.ts#L214-L230) |
| Set SOCKS5 credentials per client | Provided | Register the optional `socks` package and supply credentials in the transporter’s SOCKS5 URL. | [SOCKS proxy adapter](https://nodemailer.com/smtp/proxies) · [Credential handling](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/mailer/index.ts#L682-L727) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Return the socket from a registered handler. Nodemailer can perform the TLS upgrade. | [Custom proxy handler](https://nodemailer.com/smtp/proxies) · [Connection handling](https://github.com/nodemailer/nodemailer/blob/v10.6.4/src/smtp-connection/index.ts#L814-L857) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Set requireTLS for a mandatory upgrade or secure for implicit TLS. | [Nodemailer SMTP](https://nodemailer.com/smtp#tls-options) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | Nodemailer connects through Node TLS. Its normal certificate validation checks the chain and the expected DNS name. When dialing an IP, supply the relay’s certificate name in tls.servername. | [Node.js TLS](https://nodemailer.com/smtp#tls-options) · [Node TLS identity verification](https://nodejs.org/api/tls.html#tlscheckserveridentityhostname-cert) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | Use tls.checkServerIdentity as part of an application callback that also checks approved public keys. The application maintains the pin list. | [Application Node TLS callback](https://nodejs.org/api/tls.html#tlscheckserveridentityhostname-cert) |

## Symfony Mailer (PHP) · 8.2.0

[Symfony Mailer (PHP) 8.2.0](https://github.com/symfony/mailer/tree/v8.2.0)

**SMTP exchange.** Symfony’s SMTP transport reads each command reply before issuing the next envelope command.

### SMTP protocol coverage · 1/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP transport checks the envelope for a Unicode local part and requests SMTPUTF8. | [Symfony Mailer](https://symfony.com/doc/8.2/mailer.html#email-addresses) |
| Request delivery status notifications on the envelope | Handled elsewhere | The standard transport builds its MAIL and RCPT commands without delivery-notification parameters. Adding them requires a transport extension. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The checked transport writes the encoded message through DATA. This binary transfer mode would need another transport. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | Symfony’s SMTP transport reads each command reply before issuing the next envelope command. | [SMTP command path](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php#L199-L225) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | One transport reuses its connection. Limit concurrent workers separately. | [Symfony SMTP transport](https://symfony.com/doc/8.2/mailer.html#other-options) |

### Dispatching jobs from a queue · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | Messenger workers consume queued jobs. A producer that needs SMTP pool capacity must coordinate that separately. | [Symfony Messenger](https://symfony.com/doc/8.2/mailer.html#sending-messages-async) |
| Secure a worker or sending place before claiming a job | Provided | Use a receiver that fetches one job per free worker. With parallel workers, set the fetch size to one to avoid taking a batch ahead of time. | [Messenger worker](https://github.com/symfony/messenger/blob/v8.2.0/Worker.php#L145-L225) · [Parallel limit](https://github.com/symfony/messenger/blob/v8.2.0/Execution/ParallelExecutionStrategy.php#L178-L187) |
| Coordinate two sources sharing limited sending capacity | Provided | Configure several receivers on the same worker in priority order. A busy higher priority queue can delay the others. | [Messenger receivers](https://github.com/symfony/messenger/blob/v8.2.0/Command/ConsumeMessagesCommand.php#L78-L92) |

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

### Working directly with a relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | A transport subclass can read negotiated capabilities through protected getCapabilities. A dedicated connection can also return the EHLO reply through executeCommand. | [Symfony ESMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/EsmtpTransport.php#L148-L165) |
| Try envelope recipients and stop before sending content | Handled elsewhere | The named sender and recipient operations are private to the submission path. A separate envelope check must drive commands and reset the transaction. | [Application envelope exchange](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php#L263-L275) |
| Issue a custom SMTP command and read its reply | Provided | executeCommand writes a command on the open transport, checks the expected reply codes and returns the full reply. | [Symfony SMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/SmtpTransport.php#L193-L206) |

### Network routes and proxy authentication · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | The SMTP stream connects to the relay. Arrange an HTTP tunnel separately. | [Symfony socket setup](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/Stream/SocketStream.php#L135-L165) |
| Set SOCKS5 credentials per client | Handled elsewhere | Source IP and context options leave SOCKS5 authentication to another component. | [Symfony socket settings](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/Stream/SocketStream.php#L118-L157) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Handled elsewhere | The stream abstraction is internal. A separate transport must own a custom connection. | [Symfony stream contract](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/Stream/AbstractStream.php#L16-L31) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Set require_tls on the SMTP DSN, or use smtps for TLS from connection setup. | [Symfony ESMTP transport](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/EsmtpTransportFactory.php#L31-L40) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | Symfony leaves PHP’s certificate and peer-name checks on by default. verify_peer=0 explicitly disables both. | [Symfony PHP stream](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/EsmtpTransportFactory.php#L51-L65) · [PHP SSL stream defaults](https://www.php.net/manual/en/context.ssl.php) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | The peer_fingerprint option checks a certificate digest. Overlapping SPKI hashes that survive certificate reissuance need a different TLS policy. | [PHP certificate fingerprint](https://github.com/symfony/mailer/blob/v8.2.0/Transport/Smtp/EsmtpTransportFactory.php#L55-L65) · [PHP fingerprint semantics](https://www.php.net/manual/en/context.ssl.php) |

## PHPMailer (PHP) · 7.5.0

[PHPMailer (PHP) 7.5.0](https://github.com/PHPMailer/PHPMailer/tree/v7.5.0)

**SMTP exchange.** PHPMailer 7.5.0 sends each envelope command and reads its reply before issuing the next. An advertised PIPELINING extension leaves that sequence unchanged.

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Set `CharSet` to UTF-8. PHPMailer detects an international local part and requires the relay to advertise SMTPUTF8. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L1763-L1775) |
| Request delivery status notifications on the envelope | Provided | Set `dsn` for recipient notification conditions and use `dsnRet` and `dsnEnvid` for the envelope return preference and identifier. The relay must advertise DSN. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L392-L421) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The transport sends the MIME message through DATA. Sending unencoded BINARYMIME over BDAT requires a different transport. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L841-L918) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | PHPMailer 7.5.0 sends each envelope command and reads its reply before issuing the next. An advertised PIPELINING extension leaves that sequence unchanged. | [SMTP command path](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1215-L1232) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | A caller can reuse a connection. Managing a set of concurrent connections needs a separate pool. | [PHPMailer SMTP instance](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2204-L2227) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | A worker can fetch the next job after its synchronous send finishes. The application coordinates free workers and queue capacity. | [Application worker](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L45-L91) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | The caller reads each row and prepares the email. It must secure its own worker. | [Mailing list example](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L38-L64) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | Use application scheduling to share workers between lists. | [Mailing list loop](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/examples/mailing_list.phps#L45-L91) |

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

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | After hello, getServerExtList returns the advertised SMTP extensions and parameters. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1379-L1408) |
| Try envelope recipients and stop before sending content | Provided | On a connected SMTP instance use mail, recipient for each address, then reset. The caller collects the per-recipient result. | [PHPMailer SMTP](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1041-L1123) · [Reset the envelope](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1195-L1206) |
| Issue a custom SMTP command and read its reply | Provided | An SMTP subclass can call protected sendCommand with the command and expected reply codes, then read getLastReply. | [PHPMailer SMTP extension hook](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L1208-L1234) |

### Network routes and proxy authentication · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | Create a tunnel separately. SMTPOptions supplies stream context options for a socket connection. | [PHPMailer connection](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L417-L450) |
| Set SOCKS5 credentials per client | Handled elsewhere | Per-customer SOCKS5 login needs an application adapter. | [PHPMailer connection](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L417-L450) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Override `getSMTPConnection` and install the subclass with `setSMTPInstance`. PHPMailer can still perform STARTTLS. | [PHPMailer SMTP subclass](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L407-L448) · [SMTP instance](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2217-L2227) · [TLS upgrade](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L509-L549) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Set SMTPSecure to ENCRYPTION_STARTTLS or ENCRYPTION_SMTPS. The explicit upgrade fails when the TLS exchange cannot complete. | [PHPMailer SMTP security](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/PHPMailer.php#L2440-L2503) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | The normal SSL context checks both the certificate and the peer name. PHPMailer passes application-supplied overrides through SMTPOptions. | [PHP SSL stream](https://www.php.net/manual/en/context.ssl.php) · [PHPMailer stream setup](https://github.com/PHPMailer/PHPMailer/blob/v7.5.0/src/SMTP.php#L417-L455) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | PHP can pin a whole certificate by fingerprint. An overlapping public-key pin list requires application TLS support. | [PHP stream options](https://www.php.net/manual/en/context.ssl.php) |

## email + smtplib (Python) · 3.15.3

[email + smtplib (Python) 3.15.3](https://www.python.org/downloads/release/python-3153/)

**SMTP exchange.** CPython’s sendmail() waits for the MAIL reply and each RCPT reply before issuing the next command, including when the relay advertises PIPELINING.

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | `send_message()` requests SMTPUTF8 for an international envelope. It raises `SMTPNotSupportedError` if the relay lacks the extension. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.send_message) |
| Request delivery status notifications on the envelope | Provided | Check `has_extn('dsn')`, then pass ENVID or RET in `mail_options` and NOTIFY in `rcpt_options`. Individual `rcpt()` calls allow different options for each address. | [smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The standard sender dot-stuffs the body and submits it with DATA. Binary attachments can travel as encoded MIME parts. | [smtplib DATA path](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L563-L590) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | CPython’s sendmail() waits for the MAIL reply and each RCPT reply before issuing the next command, including when the relay advertises PIPELINING. | [SMTP command path](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L878-L911) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | Use an application pool to limit how many sessions are open at once. | [smtplib.SMTP](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | Each SMTP object represents a connection. The application coordinates its pool and wakes the next producer when a worker is free. | [Application worker pool](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | The application secures a worker before preparing a message for sendmail. | [smtplib.sendmail](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.sendmail) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The calling worker chooses the queue and claims the job. | [smtplib interface](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |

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

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | After ehlo(), read esmtp_features or use has_extn to check a named extension. | [Python smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.ehlo) |
| Try envelope recipients and stop before sending content | Provided | Use mail(), rcpt() for each intended address, and rset(). Read each reply without calling data(). | [Python smtplib](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L511-L563) |
| Issue a custom SMTP command and read its reply | Provided | docmd accepts a command and optional arguments and returns the reply code and text. | [Python smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.docmd) |

### Network routes and proxy authentication · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | Source binding selects a local address. The caller must provide an HTTP tunnel separately. | [smtplib connection](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP) |
| Set SOCKS5 credentials per client | Handled elsewhere | The standard connection options leave SOCKS5 authentication to the application. | [smtplib connection](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L311-L348) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Handled elsewhere | The connection helper `_get_socket` is private. The public SMTP constructor takes a host and port. | [smtplib socket creation](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L311-L348) |

### TLS to the submission relay · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Use SMTP_SSL or call starttls before login or sending. starttls raises an error when the server does not advertise the upgrade. | [Python smtplib](https://docs.python.org/3.15/library/smtplib.html#smtplib.SMTP.starttls) |
| Verify the certificate chain and relay hostname by default on TLS | Opt-in | In CPython 3.15.3 both SMTP_SSL and starttls use the unverified standard-library context when omitted. Pass ssl.create_default_context() to enable normal chain and hostname checks. | [Python SSL context](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L780-L795) · [CPython default context alias](https://github.com/python/cpython/blob/v3.15.3/Lib/ssl.py#L796-L806) · [SMTP_SSL context](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L1029-L1038) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | An SSLContext configures normal trust. Additional SPKI extraction, matching and overlapping keys belong to the application. | [Application TLS code](https://docs.python.org/3.15/library/ssl.html#ssl.SSLSocket.getpeercert) |

## Mail + Rails Action Mailer (Ruby) · 2.9.1 / 8.1.4.1

[Mail + Rails Action Mailer (Ruby) 2.9.1 / 8.1.4.1](https://rubygems.org/gems/actionmailer/versions/8.1.4.1)

**SMTP exchange.** net-smtp 0.5.2 writes each MAIL FROM and RCPT TO command and reads its reply before issuing the next. The send path stays sequential when the relay advertises PIPELINING.

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client inspects the envelope addresses and adds SMTPUTF8 to MAIL FROM when an international address needs it and the relay advertises support. | [net-smtp 0.5.2](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L791-L798) |
| Request delivery status notifications on the envelope | Provided | Use the lower-level client with an encoded Mail message. After checking the DSN capability, pass a `Net::SMTP::Address` with NOTIFY options for each recipient. | [net-smtp envelope API](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L753-L782) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The SMTP client sends the encoded message with DATA. Binary attachments need a MIME transfer encoding on this path. | [net-smtp DATA transport](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L955-L979) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | net-smtp 0.5.2 writes each MAIL FROM and RCPT TO command and reads its reply before issuing the next. The send path stays sequential when the relay advertises PIPELINING. | [SMTP command path](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L1001-L1010) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | The application supplies the open session. Solid Queue limits jobs independently of the number of open SMTP connections. | [Mail SMTPConnection](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp_connection.rb#L7-L45) |

### Dispatching jobs from a queue · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | The adapter accepts a session supplied by the caller. A worker that manages a pool must signal when it returns a session. | [Mail SMTPConnection](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp_connection.rb) |
| Secure a worker or sending place before claiming a job | Provided | With `deliver_later`, a worker limits database claims to available threads or fibers before the mailer action runs. | [Solid Queue worker](https://github.com/rails/solid_queue/blob/v1.7.2/lib/solid_queue/worker.rb#L35-L49) · [Action Mailer](https://github.com/rails/rails/blob/v8.1.4.1/actionmailer/lib/action_mailer/message_delivery.rb#L81-L106) |
| Coordinate two sources sharing limited sending capacity | Provided | Let one worker poll several queues in a chosen order. A constantly busy first queue can delay later ones. | [Solid Queue priority](https://github.com/rails/solid_queue/blob/v1.7.2/README.md#L310-L318) |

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

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | On a started Net::SMTP session, capabilities and capable? expose what the relay advertised. | [Ruby net-smtp](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L289-L305) |
| Try envelope recipients and stop before sending content | Provided | Use mailfrom, rcptto and rset on a Net::SMTP connection. Handle each refusal before moving to the next address. | [Ruby net-smtp](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L888-L931) |
| Issue a custom SMTP command and read its reply | Provided | get_response sends one SMTP command line and returns the parsed server response. | [Ruby net-smtp](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L982-L996) |

### Network routes and proxy authentication · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | The SMTP client opens a TCP socket. An HTTP tunnel needs separate setup. | [net-smtp connection](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L656-L685) |
| Set SOCKS5 credentials per client | Handled elsewhere | The SMTP adapter leaves SOCKS5 authentication to the application. | [net-smtp connection](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L656-L685) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Handled elsewhere | Mail accepts an existing SMTP session. The underlying net-smtp socket factory is private. | [Mail SMTPConnection](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp_connection.rb#L7-L45) · [Socket creation](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L656-L685) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Use implicit TLS or enable_starttls: :always to require an upgrade for this delivery method. | [Mail SMTP delivery settings](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp.rb#L124-L176) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | Mail uses Net::SMTP.default_ssl_context. Its OpenSSL defaults verify the peer, and net-smtp sets the expected hostname before the handshake. | [Mail + net-smtp](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp.rb#L186-L199) · [net-smtp TLS peer name](https://github.com/ruby/net-smtp/blob/v0.5.2/lib/net/smtp.rb#L695-L709) · [Ruby OpenSSL defaults](https://github.com/ruby/openssl/blob/v3.3.2/lib/openssl/ssl.rb#L21-L29) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | Mail exposes OpenSSL verification and CA settings. A rotating set of public-key hashes requires additional verifier code. | [Application TLS configuration](https://github.com/mikel/mail/blob/2.9.1/lib/mail/network/delivery_methods/smtp.rb#L186-L199) |

## Lettre (Rust) · 0.11.25

[Lettre (Rust) 0.11.25](https://github.com/lettre/lettre/releases/tag/v0.11.25)

**SMTP exchange.** The SMTP send path waits for MAIL, then for each RCPT reply, before issuing DATA. The asynchronous transport awaits those exchanges in the same order.

### SMTP protocol coverage · 1/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Non-ASCII envelope addresses trigger the SMTPUTF8 capability check. If advertised, Lettre adds SMTPUTF8 to MAIL FROM. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L96-L110) |
| Request delivery status notifications on the envelope | Handled elsewhere | The standard send path leaves RCPT options empty and builds MAIL options from the envelope encoding. DSN parameters require custom command handling. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L91-L132) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The standard transport issues DATA, dot-stuffs the content and reads the final reply. An unencoded BINARYMIME transfer would require a different send path. | [Lettre SMTP](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L151-L163) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | The SMTP send path waits for MAIL, then for each RCPT reply, before issuing DATA. The asynchronous transport awaits those exchanges in the same order. | [SMTP command path](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L189-L227) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | The maximum applies when returning connections. A send can open another connection whenever the idle list is empty. | [Lettre idle limit](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/pool/mod.rs#L34-L44) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | When its idle pool is empty, the transport opens another connection. An external queue needs its own concurrency permits to decide when to fetch work. | [Lettre SMTP pool](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.PoolConfig.html#method.max_size) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | Acquire an application permit before reading the job. The transport obtains a connection during the send. | [Lettre pool](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/pool/sync_impl.rs#L152-L187) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The pool reuses connections. The calling workers coordinate external job sources. | [Lettre transport](https://docs.rs/lettre/0.11.25/lettre/transport/smtp/struct.SmtpTransport.html) |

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

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | server_info() exposes the server information and recognized extensions for this connection. | [Lettre SmtpConnection](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L44-L57) |
| Try envelope recipients and stop before sending content | Provided | Use SmtpConnection::command with Mail, Rcpt and Rset. Read each response and finish without sending DATA. | [Lettre SMTP commands](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/commands.rs#L47-L103) · [Lettre Rset](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/commands.rs#L201-L213) |
| Issue a custom SMTP command and read its reply | Provided | command accepts a Display value, writes its bytes and reads the SMTP response. A custom command supplies its own CRLF. | [Lettre SmtpConnection](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/connection.rs#L336-L347) |

### Network routes and proxy authentication · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | Establish the HTTP tunnel yourself before handing the stream to the client. | [Lettre connection](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L61-L72) |
| Set SOCKS5 credentials per client | Handled elsewhere | The application or a proxy library negotiates SOCKS5 before supplying the stream. | [Lettre connection](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L61-L72) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Pass a stream to `connect_with_transport` on the lower-level async client, then ask it to negotiate STARTTLS. | [Lettre Tokio stream](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L61-L72) · [TLS upgrade](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/async_connection.rs#L261-L296) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | relay uses implicit TLS and starttls_relay requires an upgrade before sending. | [Lettre SmtpTransport](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/transport.rs#L85-L124) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | The TLS builder uses its default trust store and starts with both invalid-certificate and invalid-hostname exceptions disabled. | [Lettre TLS parameters](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/tls.rs#L215-L236) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | The builder can add trusted roots. Adding SPKI checks with overlapping keys requires separate TLS policy code. | [Lettre TLS trust settings](https://github.com/lettre/lettre/blob/v0.11.25/src/transport/smtp/client/tls.rs#L238-L262) |

## go-mail (Go) · 0.8.2

[go-mail (Go) 0.8.2](https://github.com/wneessen/go-mail/releases/tag/v0.8.2)

**SMTP exchange.** The SMTP client waits for the reply to each MAIL and RCPT command before issuing the next. The send path uses sequential envelope commands.

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | The SMTP client adds `SMTPUTF8` to MAIL FROM when the relay advertises support, unless explicitly disabled. | [go-mail SMTP client](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L395-L425) |
| Request delivery status notifications on the envelope | Provided | `WithDSN` requests notifications. Set RET for the envelope and NOTIFY for the recipients when the relay advertises DSN. | [go-mail DSN options](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#WithDSN) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The transport opens a DATA writer. Encode a binary attachment for MIME delivery. Sending binary MIME over BDAT requires another transport. | [go-mail SMTP DATA](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L487-L512) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | The SMTP client waits for the reply to each MAIL and RCPT command before issuing the next. The send path uses sequential envelope commands. | [SMTP command path](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L223-L246) |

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
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | One client serializes sends on its connection. The caller limits the number of clients. | [go-mail client](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1433-L1474) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | `Send` serializes access to a client. A dispatcher that owns several clients can signal when one is available. | [Application worker](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1449-L1457) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | Arrange a worker before claiming a job. Send receives the messages after preparation. | [go-mail Send](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1449-L1475) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The caller selects jobs from its queues and passes messages to the client. | [go-mail Send](https://pkg.go.dev/github.com/wneessen/go-mail@v0.8.2#Client.Send) |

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

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Call DialToSMTPClientWithContext to obtain the connected client. Extension looks up an advertised capability and its parameter. | [go-mail smtp.Client](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L586-L605) |
| Try envelope recipients and stop before sending content | Provided | Mail, Rcpt and Reset let a caller collect the relay’s responses without opening a DATA writer. | [go-mail smtp.Client](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L404-L455) · [Reset](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L605-L615) |
| Issue a custom SMTP command and read its reply | Provided | The SMTP client exports Text for extensions. Use its textproto command and response methods on that connection. | [go-mail text protocol connection](https://github.com/wneessen/go-mail/blob/v0.8.2/smtp/smtp.go#L46-L56) · [Go text protocol commands](https://pkg.go.dev/net/textproto#Conn.Cmd) |

### Network routes and proxy authentication · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Handled elsewhere | A custom dialer must establish the HTTP tunnel. | [go-mail dialer](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L775-L795) |
| Set SOCKS5 credentials per client | Handled elsewhere | A custom dialer can negotiate SOCKS5 on behalf of the application. | [go-mail dialer](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L775-L795) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Use `WithDialContextFunc` to supply a connection and let the client negotiate STARTTLS. | [go-mail dial hook](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1215-L1297) · [TLS upgrade](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L1900-L1921) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Use TLSMandatory with the SMTP client. It is also the default policy in this release. | [go-mail TLS policy](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L31-L44) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | The default tls.Config supplies the relay’s ServerName and leaves Go’s normal trust and hostname verification enabled. | [Go TLS client](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L308-L325) · [Go TLS verification](https://pkg.go.dev/crypto/tls#Config) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | WithTLSConfig accepts a custom Go TLS policy. An application can add VerifyConnection to check its own set of SPKI hashes. | [Application tls.Config](https://github.com/wneessen/go-mail/blob/v0.8.2/client.go#L524-L541) · [Go TLS callbacks](https://pkg.go.dev/crypto/tls#Config) |

## Eclipse Vert.x Mail Client (Java) · 5.2.3

[Eclipse Vert.x Mail Client (Java) 5.2.3](https://github.com/vert-x3/vertx-mail-client/tree/5.2.3)

**SMTP exchange.** Vert.x enables PIPELINING by default. When EHLO advertises it, the client groups `MAIL FROM`, the `RCPT TO` commands and `DATA`. It processes the replies before uploading the MIME content.

### SMTP protocol coverage · 1/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Handled elsewhere | The tagged send path adds SIZE when available. Internationalized local parts need a transport that negotiates SMTPUTF8. | [Vert.x envelope builder](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L79-L140) |
| Request delivery status notifications on the envelope | Handled elsewhere | The tagged send path builds `RCPT TO` from the address alone. Envelope DSN needs another transport. | [Vert.x envelope builder](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L123-L140) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The 5.2.3 send implementation writes MIME through DATA. Use another transport for the checked BINARYMIME and BDAT task. | [Vert.x DATA path](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L250-L303) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | Vert.x enables PIPELINING by default. When EHLO advertises it, the client groups `MAIL FROM`, the `RCPT TO` commands and `DATA`. It processes the replies before uploading the MIME content. | [Vert.x command grouping](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L123-L183) |

### Message construction and protection · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Set the text and HTML alternatives and supply inline resources and file attachments separately. | [Vert.x MailMessage](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailMessage.java#L312-L410) |
| DKIM-sign outgoing mail | Provided | Enable DKIM and configure the domain, selector and private key on `MailConfig`. | [Vert.x DKIM](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L749-L823) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Supply MIME encryption with another library. The checked message API builds bodies and attachments. | [Vert.x MailMessage](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailMessage.java) |

### Pooling and pacing · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | With keep-alive enabled, clients using the same named pool reuse authenticated SMTP connections. | [Vert.x shared MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L50-L81) |
| Set an explicit sending rate | Handled elsewhere | The pool caps simultaneous connections. Apply a message or recipient rate in the application. | [Vert.x connection pool](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L607-L652) |
| Cap simultaneous connections in a shared SMTP pool | Provided | Limit open SMTP connections across clients that share the same named pool. | [MailConfig maxPoolSize](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L601-L646) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | `sendMail` returns a future. An external queue uses its own admission policy when deciding when to fetch another job. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | The client takes a prepared MailMessage. Your dispatcher secures a worker before fetching the job. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | Applications can share the connection pool. A dispatcher still chooses between external job sources. | [Shared MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L61-L97) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Enable `allowRcptErrors`. The successful result lists accepted addresses. Compare with the requested addresses to find refusals; the result does not carry their SMTP reply codes. | [Vert.x MailResult](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/test/java/io/vertx/tests/mail/internal/MailPipeliningTest.java#L134-L164) · [MailResult contract](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailResult.java) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | A lost final reply fails the future. The application reconciles whether the relay queued the message before retrying. | [Vert.x final DATA reply](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L295-L312) |
| Configure a second SMTP relay for failover | Handled elsewhere | Each client configures an SMTP host. The application chooses another relay and decides when a retry is safe. | [Vert.x MailConfig](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L415-L435) |

### Diagnostics · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Handled elsewhere | The public client opens and authenticates SMTP connections as part of sending. A standalone login check uses a separate probe. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) |
| Inspect an SMTP protocol trace | Provided | Enable `MailConfig.setLogActivity(true)` and configure the network logger to inspect the protocol exchange. | [Vert.x network logging](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L377-L386) |
| Observe upload byte counts while a send is running | Handled elsewhere | The future reports completion or failure. A live upload byte count needs separate instrumentation. | [Vert.x send result](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L279-L303) |

### Ready-made integrations · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | The framework’s mailer can collect messages in a `MockMailbox` during tests. | [Quarkus 4.0.1 Mailer](https://quarkus.io/guides/mailer-reference#testing-email-sending) · [Quarkus 4.0.1 dependencies](https://central.sonatype.com/artifact/io.quarkus/quarkus-bom/4.0.1) |
| Use a mail service wired by a first-party framework integration | Provided | Configure the mailer in Quarkus and inject the configured Vert.x `MailClient` into the application. | [Quarkus 4.0.1 Mailer](https://quarkus.io/guides/mailer-reference#using-the-underlying-vert-x-mail-client) · [Quarkus 4.0.1 dependencies](https://central.sonatype.com/artifact/io.quarkus/quarkus-bom/4.0.1) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | The application persists the job and calls the Vert.x client after claiming it. This profile covers the mail client and the Quarkus mailer extension. | [Application queue](https://quarkus.io/guides/mailer-reference#execution-model) |

### Working directly with a relay · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Handled elsewhere | The send implementation negotiates capabilities internally. MailClient and MailResult do not expose an EHLO capability query or report. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) · [Vert.x MailResult](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailResult.java#L63-L93) |
| Try envelope recipients and stop before sending content | Handled elsewhere | The public operation takes a complete MailMessage. Checking RCPT and resetting before DATA requires another client. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) |
| Issue a custom SMTP command and read its reply | Handled elsewhere | The mail client exposes sendMail and close. A custom command and reply would need a separately managed connection. | [Vert.x MailClient](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailClient.java#L83-L96) |

### Network routes and proxy authentication · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set HTTP proxy options on MailConfig, including the proxy credentials. | [Vert.x HTTP tunnel](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L388-L391) · [Proxy handler](https://github.com/eclipse-vertx/vert.x/blob/5.2.3/vertx-core/src/main/java/io/vertx/core/net/impl/tcp/ChannelProvider.java#L190-L220) |
| Set SOCKS5 credentials per client | Provided | Pass SOCKS5 credentials through ProxyOptions for the client. | [Vert.x mail proxy example](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/test/java/io/vertx/tests/mail/client/MailProxyTest.java#L55-L69) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Handled elsewhere | MailConfig exposes network settings. The pool creates the underlying network client and opens its own sockets. | [Vert.x SMTP pool](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPConnectionPool.java#L62-L78) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Choose StartTLSOptions.REQUIRED or implicit TLS. The required upgrade fails if the relay cannot provide it. | [Vert.x MailConfig](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/StartTLSOptions.java#L24-L40) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | With the ordinary TLS configuration and trustAll off, the pool selects HTTPS endpoint identification and uses the configured trust roots. | [Vert.x SMTP pool setup](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPConnectionPool.java#L63-L76) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | MailConfig accepts TrustOptions. The application supplies the trust manager if its policy needs overlapping public-key pins. | [Application Vert.x trust options](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/MailConfig.java#L298-L310) |

## Chilkat MailMan (Java) · 11.8.0

[Chilkat MailMan (Java) 11.8.0](https://chilkatsoft.com/release_notes_v11_8_0.asp)

**SMTP exchange.** Chilkat documents PIPELINING on by default when EHLO advertises it. The Java loopback grouped `MAIL FROM`, `RCPT TO` and `DATA`. Disable `SmtpPipelining` to use `AllOrNone`. [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed)

### SMTP protocol coverage · 2/4 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Handled elsewhere | In the Java loopback, both send methods rewrote the Unicode local part even though the relay advertised SMTPUTF8. Use a transport that negotiates SMTPUTF8 for that mailbox. | [Chilkat2 Java envelope](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendMimeBd) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Request delivery status notifications on the envelope | Provided | Set ENVID, RET and NOTIFY. The Java loopback observed them on the envelope with DSN advertised. | [Chilkat MailMan DSN settings](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#DsnEnvid) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Unverified | The Java binary fixture used DATA with CHUNKING and BINARYMIME advertised. A negotiated BINARYMIME and BDAT path is unverified. | [Chilkat SendMimeBd](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendMimeBd) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | Chilkat documents PIPELINING on by default when EHLO advertises it. The Java loopback grouped `MAIL FROM`, `RCPT TO` and `DATA`. Disable `SmtpPipelining` to use `AllOrNone`. | [Chilkat2 Java PIPELINING](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpPipelining) |

### Message construction and protection · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Add plain-text and HTML alternatives, related resources and file attachments to the email. | [Chilkat Email](https://www.chilkatsoft.com/refdoc/java2_EmailRef.html#AddHtmlAlternativeBody) · [Related files](https://www.chilkatsoft.com/refdoc/java2_EmailRef.html#AddRelatedFile) · [File attachments](https://www.chilkatsoft.com/refdoc/java2_EmailRef.html#AddFileAttachment) |
| DKIM-sign outgoing mail | Provided | Use the SDK’s Dkim class to sign the finished MIME with a domain, selector and private key before handing it to MailMan. | [Chilkat Dkim](https://www.chilkatsoft.com/refdoc/java2_DkimRef.html#DkimSign) |
| Encrypt message content for an S/MIME recipient | Provided | Enable S/MIME encryption on the email and supply the recipient certificate. | [Chilkat Email and MailMan](https://www.chilkatsoft.com/refdoc/java2_EmailRef.html#SendEncrypted) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | A MailMan instance keeps its SMTP connection open for subsequent sends. The application manages the instance lifetime. | [Chilkat MailMan](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#CloseSmtpConnection) |
| Set an explicit sending rate | Handled elsewhere | Pace calls to `sendEmail` from the worker or scheduler. | [Application send rate](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendEmail) |
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | MailMan can retain a connection. The application limits the number of active instances. | [MailMan connection](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#CloseSmtpConnection) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | MailMan retains a connection per instance. The application manages any shared pool and tells its queue when to fetch another job. | [Application pool and queue](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#CloseSmtpConnection) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | A worker in the application must obtain capacity before it takes the job. | [MailMan send](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendEmail) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The dispatcher chooses the next source and limits the workers it can use. | [MailMan send](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendEmail) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | The loopback returned success after one refusal. The SMTP log retained that address’s RCPT reply. Correlate commands and replies in the application. | [Chilkat SmtpSessionLog](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSessionLog) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | The loopback raised an exception with `ConnectionLost` after the final dot. The application decides whether the relay may already have queued the message. | [Chilkat SMTP failure](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpFailReason) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Configure a second SMTP relay for failover | Handled elsewhere | Configure the relay host on the instance. The application selects another host and decides when to retry. | [Chilkat SmtpHost](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpHost) |

### Diagnostics · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Check the configured relay connection and SMTP credentials without submitting an email. | [Chilkat VerifySmtpLogin](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#VerifySmtpLogin) |
| Inspect an SMTP protocol trace | Provided | Read the accumulated SMTP commands and replies from the instance. | [Chilkat SmtpSessionLog](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSessionLog) |
| Observe upload byte counts while a send is running | Unverified | The Java loopback reported percentages and SMTP phase events. A cumulative upload byte count remains unverified. | [Chilkat ProgressListener](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#ProgressInfo) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |

### Ready-made integrations · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Handled elsewhere | Wrap the MailMan instance for substitution or point the mail client at a test relay. | [Application test adapter](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendEmail) |
| Use a mail service wired by a first-party framework integration | Handled elsewhere | Provide the JAR, platform native library and licence in your application and create the MailMan instance. | [Chilkat2 Java setup](https://chilkatsoft.com/chilkat2-java.asp) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | The application persists and claims mail jobs before calling MailMan. | [Application queue](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendEmail) |

### Working directly with a relay · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Inspect the EHLO reply on a dedicated SMTP connection through SmtpSendRawCommand. IsSmtpDsnCapable also provides a named DSN query. | [Chilkat SMTP connection](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSendRawCommand) · [DSN capability query](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#IsSmtpDsnCapable) |
| Try envelope recipients and stop before sending content | Provided | Pass the intended recipients to VerifyRecips. The loopback observed the rejected address and RSET before any DATA. | [Chilkat VerifyRecips](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#VerifyRecips) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Issue a custom SMTP command and read its reply | Provided | Issue an application-specified SMTP command and read the server’s response on the MailMan connection. | [Chilkat SmtpSendRawCommand](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSendRawCommand) |

### Network routes and proxy authentication · 2/3 · 1 unverified

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set the proxy endpoint, authentication method and credentials on MailMan. | [MailMan HTTP proxy](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#HttpProxyHostname) |
| Set SOCKS5 credentials per client | Provided | Set SocksVersion to 5 and configure a username and password on each MailMan. | [MailMan SOCKS5](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SocksUsername) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Unverified | MailMan accepts an existing SSH tunnel. A general socket or stream hook retaining its TLS handling is unverified. | [Chilkat SSH tunnel](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#UseSshTunnel) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Set StartTLS to require the upgrade, or SmtpSsl for implicit TLS. StartTLSifPossible selects the opportunistic case. | [Chilkat StartTLS](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#StartTLS) |
| Verify the certificate chain and relay hostname by default on TLS | Opt-in | In 11.8.0 RequireSslCertVerify and RequireHostnameMatch both default to false. Enable both to require the normal chain and name checks. | [Chilkat Java TLS settings](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireSslCertVerify) · [Independent hostname check](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireHostnameMatch) · [Java loopback observations](https://github.com/bbottema/simple-java-mail/blob/codex/10.0.0/docs/research/simple-java-mail-world-class-smtp-research.md#what-the-chilkat-loopback-showed) |
| Configure overlapping public-key pins for relay key rotation | Provided | Configure a current and replacement SHA-256 SPKI fingerprint on MailMan. Enable certificate and hostname verification as well. | [Chilkat TlsPinSet](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#TlsPinSet) |

## Jakarta Mail / Angus · with SJM 10.0.0

[Jakarta Mail / Angus with SJM 10.0.0](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java)

**SMTP exchange.** Angus leaves PIPELINING off by default. Enable it for compatible connections to group MAIL and RCPT. With CHUNKING and a positive chunk size it can overlap non-final BDAT chunks. [BDAT handling](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L250-L282)

### SMTP protocol coverage · 3/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Enable `mail.mime.allowutf8` to request SMTPUTF8 when the relay advertises it. | [Angus SMTP](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1840-L1855) |
| Request delivery status notifications on the envelope | Provided | Set `mail.smtp.dsn.notify` and `mail.smtp.dsn.ret` on the Session for a relay that supports DSN. | [Angus DSN settings](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.dsn.notify) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | BDAT carries MIME that the client has already encoded. The transport does not negotiate BODY=BINARYMIME. | [Angus body transfer](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1370-L1385) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Provided | Angus leaves PIPELINING off by default. Enable it for compatible connections to group MAIL and RCPT. With CHUNKING and a positive chunk size it can overlap non-final BDAT chunks. | [Angus command handling](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1363-L1385) |

### Message construction and protection · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Use `MimeMultipart` and `MimeBodyPart` to build the alternative and related bodies, set a Content-ID for the image and add an attachment. | [Jakarta Mail MIME API](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/internet/MimeMultipart.html) |
| DKIM-sign outgoing mail | Handled elsewhere | Supply a DKIM signer that signs the serialized message before SMTP submission. | [Jakarta Mail message API](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/internet/MimeMessage.html) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Supply an S/MIME library to encrypt the MIME entity with the recipient’s certificate. | [Jakarta Mail security FAQ](https://eclipse-ee4j.github.io/angus-mail/FAQ#security) |

### Pooling and pacing · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Connect and authenticate once, then call `sendMessage` repeatedly on the open transport. Close it when the application is finished. | [Jakarta Mail Transport](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html) |
| Set an explicit sending rate | Handled elsewhere | The caller controls the pace between calls on the connected transport. | [Application sender](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | Each Transport manages its own connection. The application limits how many it opens. | [Jakarta Mail Transport](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | The application manages its connected transports and signals when one becomes available to a worker. | [Application connection pool](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | Arrange a worker or permit before taking the job. The transport accepts a prepared message. | [Transport.sendMessage](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The caller selects jobs and divides its workers between sources. | [Application dispatcher](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Enable `mail.smtp.sendpartial`. Inspect the sent and unsent recipient lists and the chained SMTP address failures. | [Angus partial sending](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.sendpartial) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | If the final reply is lost, the caller must decide whether resending could create a duplicate. | [Angus reply handling](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L3409-L3453) |
| Configure a second SMTP relay for failover | Handled elsewhere | A transport connects to one host. The application chooses another relay and decides when to use it. | [Angus connection settings](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.host) |

### Diagnostics · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Open and authenticate a transport with the credentials you want to check, then close it without sending. | [Angus Transport](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html) |
| Inspect an SMTP protocol trace | Provided | Enable `Session.setDebug(true)` to capture Angus protocol logging. | [Jakarta Mail Session debug](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Session.html#setDebug(boolean)) |
| Observe upload byte counts while a send is running | Handled elsewhere | Measuring live progress requires instrumentation around the provider’s content stream. | [Angus upload path](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1363-L1385) |

### Ready-made integrations · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Install a test transport provider on a dedicated Session and route SMTP sends to it. | [Jakarta Mail transport providers](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Session.html#setProvider(jakarta.mail.Provider)) |
| Use a mail service wired by a first-party framework integration | Provided | A Jakarta EE container can supply a configured mail Session as a resource. Use it to create the message and open its transport. | [Jakarta EE Mail Session](https://jakarta.ee/specifications/platform/10/jakarta-platform-spec-10.0#a1863) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | Persist the pending job and have a worker reload it and call the transport after restart. | [Application queue](https://jakarta.ee/specifications/mail/2.1/apidocs/jakarta.mail/jakarta/mail/Transport.html) |

### Working directly with a relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Query the connected transport with `supportsExtension` and `getExtensionParameter`. | [Angus extensions](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L3541-L3562) |
| Try envelope recipients and stop before sending content | Handled elsewhere | The provider handles the envelope inside a send. For a separate trial, manage MAIL, RCPT and RSET yourself. | [Application envelope exchange](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1823-L1852) |
| Issue a custom SMTP command and read its reply | Provided | Call `simpleCommand` for the code and `getLastServerResponse` for the reply. | [Angus SMTPTransport](https://github.com/eclipse-ee4j/angus-mail/blob/e86c28147862a02e461062528dedb0a3fa64a48a/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L3322-L3340) |

### Network routes and proxy authentication · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set `mail.smtp.proxy.host`, port, user and password for the Session. Angus opens the HTTP tunnel. | [Angus HTTP proxy](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L836-L870) |
| Set SOCKS5 credentials per client | Handled elsewhere | The stock provider accepts a SOCKS host and port. Supplying per-client credentials needs an adapter. | [Angus SOCKS settings](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L872-L888) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Use `mail.smtp.socketFactory.transport` for the underlying socket. Angus handles the TLS wrapper separately. | [Angus transport socket](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/package-info.java#L629-L646) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Select SMTPS, or enable and require STARTTLS on the SMTP Session. | [Angus TLS policy](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.starttls.required) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | With ordinary settings Angus checks the server certificate and the expected host name on TLS connections. | [Angus socket verification](https://github.com/eclipse-ee4j/angus-mail/blob/26538441bda7eea336195c1a199cedf82b21d05f/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java#L911-L978) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | A supplied TLS factory can add a public-key pin policy. The provider’s trust-host setting names hosts rather than keys. | [Application SSL factory](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.ssl.socketFactory) |

## Spring Mail · 7.1.0

[Spring Mail 7.1.0](https://github.com/spring-projects/spring-framework/releases/tag/v7.1.0)

**SMTP exchange.** Spring Boot 4.2.0 selects Angus 2.0.5. It sends envelope commands sequentially and waits for each BDAT reply. [BDAT handling](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L2847-L2865)

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Pass `mail.mime.allowutf8=true` through `spring.mail.properties`. Spring Boot 4.2.0 uses Angus 2.0.5, which negotiates SMTPUTF8. | [Spring Boot mail properties](https://github.com/spring-projects/spring-boot/blob/v4.2.0/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/io/email.adoc) · [Angus SMTPUTF8 handling](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1754-L1762) |
| Request delivery status notifications on the envelope | Provided | Pass `mail.smtp.dsn.notify` and `mail.smtp.dsn.ret` through `spring.mail.properties` to request DSNs on the envelope. | [Angus DSN settings through Spring](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.dsn.notify) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | Angus can use BDAT for CHUNKING with encoded MIME. Use a transport with BINARYMIME support to send a binary body directly. | [Angus SMTP](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1292-L1305) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | Spring Boot 4.2.0 selects Angus 2.0.5. It sends envelope commands sequentially and waits for each BDAT reply. | [Angus 2.0.5 send path](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1288-L1305) · [Boot provider version](https://github.com/spring-projects/spring-boot/blob/v4.2.0/platform/spring-boot-dependencies/build.gradle#L38-L47) |

### Message construction and protection · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Create a multipart message, set its plain and HTML alternatives, then add the inline image and attachment. | [Spring MimeMessageHelper](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/MimeMessageHelper.java#L52-L79) |
| DKIM-sign outgoing mail | Handled elsewhere | The sender submits the MIME message through Jakarta Mail. Supply a DKIM signer before handing it to the transport. | [Spring JavaMailSender](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L401-L414) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Use a separate S/MIME library to encrypt the content with the recipient’s certificate. | [Spring MimeMessageHelper](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/MimeMessageHelper.java) |

### Pooling and pacing · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Provided | Pass several messages in one `send` call. Spring reuses the authenticated transport within that batch and closes it at the end of the call. | [Spring JavaMailSenderImpl](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L367-L426) |
| Set an explicit sending rate | Provided | Attach `RateLimiterRequestHandlerAdvice` to the mail adapter. Configure how many sends can start per period using its Resilience4j limiter. | [Spring Integration rate limiter advice](https://docs.spring.io/spring-integration/reference/7.2/handler-advice/classes.html#rate-limiter-advice) · [Spring Integration mail adapter](https://docs.spring.io/spring-integration/reference/7.2/mail.html#configuring-outbound-channel-adapters) |
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | A batch reuses one connection. Limit concurrent calls in the application or add a pool. | [Spring batch sending](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L367-L426) |

### Dispatching jobs from a queue · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | The sender manages a transport per batch. A dispatcher that owns multiple workers signals when it has capacity for another job. | [Spring JavaMailSenderImpl](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L367-L426) |
| Secure a worker or sending place before claiming a job | Provided | Use a bounded executor. Fetch the job and send the email synchronously in the same worker task. | [Spring Integration poller](https://github.com/spring-projects/spring-integration/blob/v7.2.0/spring-integration-core/src/main/java/org/springframework/integration/endpoint/AbstractPollingEndpoint.java#L336-L351) · [Receive and handle](https://github.com/spring-projects/spring-integration/blob/v7.2.0/spring-integration-core/src/main/java/org/springframework/integration/endpoint/AbstractPollingEndpoint.java#L443-L478) · [Spring Integration mail adapter](https://docs.spring.io/spring-integration/reference/7.2/mail.html#configuring-outbound-channel-adapters) |
| Coordinate two sources sharing limited sending capacity | Provided | Give both endpoints the same bounded executor and poll one message per task. The executor schedules their turns. | [Polling endpoints](https://github.com/spring-projects/spring-integration/blob/v7.2.0/spring-integration-core/src/main/java/org/springframework/integration/config/ConsumerEndpointFactoryBean.java#L394-L405) · [Executor queue](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context/src/main/java/org/springframework/scheduling/concurrent/ThreadPoolTaskExecutor.java#L317-L331) |

### Submission outcomes and recovery · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Enable `mail.smtp.sendpartial` on the underlying Session. The failed-message map on `MailSendException` retains Angus’s recipient details. | [Angus partial sending through Spring](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L413-L440) · [Angus partial send settings](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.sendpartial) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | Spring retains the provider failure for each message. The application has to account for a missing final reply when deciding whether to resend. | [Spring MailSendException](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L413-L440) |
| Configure a second SMTP relay for failover | Provided | Wire mail adapters for the two relays to an ordered `DirectChannel`. Use a failover predicate to limit the fallback to failures your application can safely retry. | [Spring Integration channel failover](https://docs.spring.io/spring-integration/reference/7.2/channel/configuration.html#channelWithFixedOrderSequenceFailover) · [Spring Integration mail adapter](https://docs.spring.io/spring-integration/reference/7.2/mail.html#configuring-outbound-channel-adapters) |

### Diagnostics · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Call `testConnection()` on the configured sender. It opens and closes an authenticated connection without sending a message. | [Spring JavaMailSenderImpl](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L340-L354) |
| Inspect an SMTP protocol trace | Provided | Pass `mail.debug=true` through `spring.mail.properties` to enable the underlying Session trace. | [Spring Boot mail properties](https://github.com/spring-projects/spring-boot/blob/v4.2.0/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/io/email.adoc) |
| Observe upload byte counts while a send is running | Handled elsewhere | The send delegates upload to the transport. Live byte counts need separate instrumentation. | [Spring JavaMailSenderImpl](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L401-L418) |

### Ready-made integrations · 3/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Inject a test double that implements `JavaMailSender` so the application can exercise its send path without SMTP. | [Spring JavaMailSender](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSender.java#L35-L59) |
| Use a mail service wired by a first-party framework integration | Provided | With the mail starter and `spring.mail.host` configured, Boot supplies a `JavaMailSender` the application can inject. | [Spring Boot mail starter](https://github.com/spring-projects/spring-boot/blob/v4.2.0/documentation/spring-boot-docs/src/docs/antora/modules/reference/pages/io/email.adoc) |
| Hand a send to a durable queue through a first-party integration | Provided | A JDBC-backed `QueueChannel` stores a serializable payload such as `SimpleMailMessage`. A polling outbound mail adapter sends the queued messages. | [Spring Integration persistent queue](https://docs.spring.io/spring-integration/reference/7.2/channel/configuration.html#persistent-queuechannel-configuration) · [Spring Integration mail adapter](https://docs.spring.io/spring-integration/reference/7.2/mail.html#configuring-outbound-channel-adapters) |

### Working directly with a relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Obtain the Session from JavaMailSenderImpl and open its Angus transport to query negotiated extensions. | [Spring sender Session + Angus](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L148-L163) · [Angus extensions](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L2581-L2608) |
| Try envelope recipients and stop before sending content | Handled elsewhere | MAIL and RCPT helpers belong to the send implementation. Application code can run and reset an envelope using the generic command API. | [Application envelope exchange](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L1736-L1750) |
| Issue a custom SMTP command and read its reply | Provided | Use a separate provider connection from the sender’s Session for simpleCommand and its reply. | [Spring sender Session + Angus](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L148-L163) · [Angus command API](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java#L2414-L2431) |

### Network routes and proxy authentication · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set the HTTP proxy host, port, user and password on the Session. Angus sends CONNECT. | [Angus HTTP proxy](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java#L283-L308) |
| Set SOCKS5 credentials per client | Handled elsewhere | Session properties select the SOCKS host and port. The application supplies authentication separately. | [JDK SOCKS socket](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java#L310-L335) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Pass a Session with an Angus socket factory. Angus can upgrade the connection with STARTTLS. | [Spring mail Session](https://github.com/spring-projects/spring-framework/blob/v7.1.0/spring-context-support/src/main/java/org/springframework/mail/javamail/JavaMailSenderImpl.java#L113-L163) · [Provider factory](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java#L328-L365) |

### TLS to the submission relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Select SMTPS, or enable and require STARTTLS on the SMTP Session. | [Angus TLS policy](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.starttls.required) |
| Verify the certificate chain and relay hostname by default on TLS | Provided | The default SSL factory uses the JVM trust roots. Angus enables endpoint identity checking by default in 2.0.5. | [Angus 2.0.5 SocketFetcher](https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java#L626-L649) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | A supplied TLS factory can add a public-key pin policy. The provider’s trust-host setting names hosts rather than keys. | [Application SSL factory](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.ssl.socketFactory) |

## Commons Email · 2.0.0-M1

[Commons Email 2.0.0-M1](https://commons.apache.org/proper/commons-email/changes-report.html#a2.0.0-M1)

**SMTP exchange.** The Jakarta Mail 2.0.1 provider used by this artifact sends MAIL and RCPT sequentially. [BDAT handling](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L2812-L2830)

### SMTP protocol coverage · 2/4

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Send to an internationalized mailbox | Provided | Supply a Session with `mail.mime.allowutf8=true`. The provider used by the Jakarta artifact adds SMTPUTF8 when the relay advertises it. | [Jakarta Mail 2.0.1 provider](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L1751-L1758) · [Commons Email setMailSession](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#setMailSession(jakarta.mail.Session)) |
| Request delivery status notifications on the envelope | Provided | Supply a Session with `mail.smtp.dsn.notify` and `mail.smtp.dsn.ret`. The provider uses them when the relay advertises DSN. | [Jakarta Mail 2.0.1 DSN settings](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/package.html#L400-L413) |
| Send an unencoded binary MIME body using BINARYMIME and BDAT | Handled elsewhere | The default provider can use BDAT for CHUNKING with encoded MIME. BINARYMIME needs a different transport. | [Jakarta Mail 2.0.1 SMTP provider](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/package.html#L157-L164) |
| Group SMTP envelope commands when the relay advertises PIPELINING | Handled elsewhere | The Jakarta Mail 2.0.1 provider used by this artifact sends MAIL and RCPT sequentially. | [Jakarta Mail 2.0.1 send path](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L1282-L1298) |

### Message construction and protection · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Combine text, HTML, an inline image and an attachment | Provided | Use `setTextMsg`, `setHtmlMsg`, and `embed`, then attach the file with the inherited `attach` method. | [Commons Email HtmlEmail](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/HtmlEmail.html) |
| DKIM-sign outgoing mail | Handled elsewhere | Build the message and pass it to a DKIM signing layer in the application. | [Commons Email MIME message](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#getMimeMessage()) |
| Encrypt message content for an S/MIME recipient | Handled elsewhere | Use another library to encrypt the MIME content with the recipient’s certificate before you submit it. | [Commons Email MIME message](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#setMessage(jakarta.mail.internet.MimeMessage)) |

### Pooling and pacing · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Reuse authenticated SMTP connections between sends | Handled elsewhere | Each send calls static `Transport.send`. For connection reuse, build the MIME messages with Commons Email and send them through a transport you keep open. | [Commons Email sendMimeMessage](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |
| Set an explicit sending rate | Handled elsewhere | Pace calls to `Email.send()` in the application or its dispatcher. | [Application sender](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |
| Cap simultaneous connections in a shared SMTP pool | Handled elsewhere | Each send opens its own transport. The application limits simultaneous calls. | [Commons Email send](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |

### Dispatching jobs from a queue · 0/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Wake a producer when the SMTP pool has room | Handled elsewhere | Commons Email submits individual messages. A dispatcher manages its own workers and signals when one is free. | [Application worker pool](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |
| Secure a worker or sending place before claiming a job | Handled elsewhere | The caller secures a worker before fetching an email job. | [Commons Email send](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |
| Coordinate two sources sharing limited sending capacity | Handled elsewhere | The application schedules work from each source. | [Commons Email send](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |

### Submission outcomes and recovery · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Identify refused recipients after a partial submission | Provided | Enable `mail.smtp.sendpartial` in the Session. `EmailException` retains the Jakarta Mail failure and its recipient details as the cause. | [Jakarta Mail partial sending through Commons Email](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) · [Jakarta Mail 2.0.1 partial send settings](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/package.html#L424-L432) |
| Expose uncertain acceptance after a lost final reply | Handled elsewhere | The send wraps provider failures in `EmailException`. The application accounts for any missing final reply before trying again. | [Commons Email sendMimeMessage](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |
| Configure a second SMTP relay for failover | Handled elsewhere | Configure a host or supply a Session. To switch relays, the application selects another configuration and decides when to retry. | [Commons Email SMTP settings](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#setHostName(java.lang.String)) |

### Diagnostics · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Check SMTP credentials without submitting a message | Provided | Get the configured Session with `getMailSession()`. Open and authenticate its SMTP transport, then close it without sending. | [Commons Email Session + Jakarta Mail Transport](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#getMailSession()) · [Jakarta Mail 2.0.1 SMTP authentication](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/package.html#L46-L104) |
| Inspect an SMTP protocol trace | Provided | Use `setDebug(true)` before building the default Session or enable debug on a Session you supply. | [Commons Email setDebug](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L796-L859) |
| Observe upload byte counts while a send is running | Handled elsewhere | Upload runs inside the Jakarta Mail transport. Add instrumentation to observe byte counts during the send. | [Commons Email sendMimeMessage](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |

### Ready-made integrations · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Substitute the sender or transport in a test | Provided | Supply a Session configured to use a test transport provider. Commons Email sends the built message through that Session. | [Commons Email setMailSession](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L503-L513) |
| Use a mail service wired by a first-party framework integration | Provided | Use `setMailSessionFromJNDI` to look up a mail Session configured by the Jakarta EE container. | [Commons Email JNDI Session](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#setMailSessionFromJNDI(java.lang.String)) |
| Hand a send to a durable queue through a first-party integration | Handled elsewhere | Persist the email job and have a worker call `send()` when it claims the job. | [Application queue](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1067-L1086) |

### Working directly with a relay · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Read which extensions the connected relay advertises | Provided | Open the SMTP transport from getMailSession and query supportsExtension for the current connection. | [Commons Email Session + Jakarta provider](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L2550-L2574) |
| Try envelope recipients and stop before sending content | Handled elsewhere | The provider’s submission code owns MAIL and RCPT. Testing recipients separately requires orchestrating raw commands. | [Application envelope exchange](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L1851-L1864) |
| Issue a custom SMTP command and read its reply | Provided | The provider connection available from getMailSession exposes simpleCommand and getLastServerResponse. | [Commons Email Session + Jakarta provider](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/smtp/SMTPTransport.java#L2383-L2408) |

### Network routes and proxy authentication · 2/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Tunnel SMTP through an authenticated HTTP proxy | Provided | Set proxy credentials on the supplied Session. The Jakarta provider negotiates HTTP CONNECT. | [Jakarta Mail HTTP proxy](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/util/SocketFetcher.java#L794-L837) · [Supply a Session](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1339-L1355) |
| Set SOCKS5 credentials per client | Handled elsewhere | The Session specifies the SOCKS host and port. It has no client-specific SOCKS login. | [Jakarta Mail SOCKS settings](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/util/SocketFetcher.java#L281-L307) |
| Supply a socket, stream or dialer and retain SMTP and TLS | Provided | Supply the connection factory through the Session and let the provider handle STARTTLS. | [Jakarta Mail socket factory](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/util/SocketFetcher.java#L299-L333) · [STARTTLS](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/util/SocketFetcher.java#L459-L497) |

### TLS to the submission relay · 1/3

| Check | Result | What the application gets | Evidence |
| --- | --- | --- | --- |
| Require encryption before submitting mail | Provided | Use implicit TLS, or enable STARTTLS and setStartTLSRequired(true). | [Commons Email TLS settings](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1576-L1640) |
| Verify the certificate chain and relay hostname by default on TLS | Opt-in | Hostname checking needs setSSLCheckServerIdentity(true). Both the wrapper flag and its Jakarta Mail 2.0.1 provider’s identity check default to false. | [Commons Email identity settings](https://github.com/apache/commons-email/blob/rel/commons-email-2.0.0-M1/commons-email2-jakarta/src/main/java/org/apache/commons/mail2/jakarta/Email.java#L1560-L1573) · [Provider default](https://github.com/jakartaee/mail-api/blob/2.0.1/mail/src/main/java/com/sun/mail/util/SocketFetcher.java#L605-L611) |
| Configure overlapping public-key pins for relay key rotation | Handled elsewhere | Attach a configured Session with the application’s verifying and pinning TLS factory. | [Application TLS setup](https://commons.apache.org/proper/commons-email/commons-email2-jakarta/apidocs/org/apache/commons/mail2/jakarta/Email.html#setMailSession(jakarta.mail.Session)) |

<!-- /smtp-comparison:profiles -->

## Java SMTP choices

Vert.x supplies event-loop SMTP, Chilkat supplies native protocol and TLS tools, and SJM supplies an application-level Mailer. The choice depends on what the sending application needs to own.

### A worker already runs on the Vert.x event loop

Eclipse Vert.x Mail Client 5.2.3 sends through a named pool and returns a future. With PIPELINING enabled by default and advertised by EHLO, the tagged implementation groups `MAIL FROM`, the `RCPT TO` commands and `DATA`. It interprets their replies before uploading the MIME content. The tagged tests cover ordered replies and mixed recipient acceptance. `allowRcptErrors` can turn that mixed outcome into a successful `MailResult` listing accepted addresses. The tagged send path uses DATA for MIME transfer.

[Vert.x mail guide](https://vertx.io/docs/vertx-mail-client/java/) · [Tagged command path](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/main/java/io/vertx/ext/mail/impl/SMTPSendMail.java#L123-L183) · [Tagged pipelining tests](https://github.com/vert-x3/vertx-mail-client/blob/5.2.3/src/test/java/io/vertx/tests/mail/internal/MailPipeliningTest.java)

### An operator needs direct SMTP and TLS controls

Chilkat2 Java MailMan 11.8.0 is a commercial SDK with a JAR and platform native library. Its Java reference documents negotiated PIPELINING by default. `AllOrNone` requires disabling PIPELINING and governs SMTP recipient refusal before upload. `VerifyRecips` tries envelope recipients and stops before content. Its result tells you what that relay accepted at RCPT. Final delivery remains a later event.

[Java package](https://chilkatsoft.com/chilkat2-java.asp) · [Pipelining](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpPipelining) · [AllOrNone](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#AllOrNone) · [VerifyRecips](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#VerifyRecips)

MailMan’s documented tools include SPKI pin sets (`TlsPinSet`), explicit SNI, server certificate retrieval, `SmtpSessionLog`, SSH tunneling and arbitrary SMTP commands. Its certificate-chain and hostname checks defaulted to off in the assessed Java package. The vendor describes pinning as an additional check alongside normal certificate and hostname verification.

[SPKI pins](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#TlsPinSet) · [Certificate chain](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireSslCertVerify) · [Hostname matching](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireHostnameMatch) · [SNI](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SniHostname) · [Peer certificate](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#GetServerCert) · [SMTP log](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSessionLog) · [SSH](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SshOpenTunnel) · [Raw commands](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSendRawCommand)

### The application needs a send result it can act on

SJM supplies recipient outcomes, explicit uncertainty and retry guidance, plus progress, cancellation, deadlines and optional OpenTelemetry. Its exact EML path preserves the supplied bytes with a separate envelope. It also supplies envelope DSN, connection reuse, sending limits and connection failover.

A [delivery preview](https://www.simplejavamail.org/debugging.html#section-preview-envelope) resolves each route’s addresses locally. A [recipient probe](https://www.simplejavamail.org/debugging.html#section-probe-recipients) asks the relay about those addresses without uploading content. Only the latter earns the recipient check under Relay tools. Neither establishes delivery.

Angus supplies HTTP CONNECT through `mail.smtp.proxy.*`. For authenticated SOCKS5, the optional SJM module now connects directly through the proxy. The old setup ran a local bridge. The new one keeps credentials on the Mailer and leaves TLS to Angus. Applications no longer have to allocate a listening port for each bridge.

[SJM 9 bridge](https://github.com/bbottema/simple-java-mail/blob/9.3.11/modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailerGenericBuilder.java#L172-L199) · [Direct SOCKS configuration](https://www.simplejavamail.org/configuration.html#section-proxy-bridge-ports) · [Angus transport and TLS factories](https://github.com/eclipse-ee4j/angus-mail/pull/228)

[Send results](https://www.simplejavamail.org/analyzing-send-results.html) · [Exact EML](https://www.simplejavamail.org/email-conversion.html#section-exact-eml) · [Execution and limits](https://www.simplejavamail.org/sending-and-execution.html) · [Failover](https://www.simplejavamail.org/smtp-connection-failover.html#section-policy) · [Connection probe](https://www.simplejavamail.org/debugging.html#section-smtp-capabilities) · [Recipient probe contract](https://github.com/bbottema/simple-java-mail/issues/1002) · [Telemetry](https://www.simplejavamail.org/opentelemetry.html) · [Angus proxy properties](https://eclipse-ee4j.github.io/angus-mail/docs/api/org.eclipse.angus.mail/org/eclipse/angus/mail/smtp/package-summary.html#mail.smtp.proxy.host)

## What the Chilkat loopback showed

The vendor’s 11.8.0 Windows x64 Java download ran on JDK 17 against a local SMTP fixture. The fixture scripted EHLO, recipient and final replies and captured the DATA content after undoing dot-stuffing. These observations describe that specific package and exchange.

### Prepared MIME and the delivery envelope

`sendMimeBd` used the supplied envelope sender and sent to both the buyer and the archive address. For CRLF-terminated MIME inputs the relay received an extra final CRLF, including for a body with 8-bit text and a line starting with a dot. The binary fixture used `DATA` even with `CHUNKING` and `BINARYMIME` advertised. A negotiated BDAT path remains unverified. With SMTPUTF8 advertised, both `sendEmail` and `sendMimeBd` sent `jos-dma@example.test` for `josé@example.test` and omitted the SMTPUTF8 parameter.

[Chilkat SendMimeBd](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SendMimeBd) · [SMTP transparency](https://www.rfc-editor.org/rfc/rfc5321.html#section-4.5.2) · [SMTPUTF8 envelope](https://www.rfc-editor.org/rfc/rfc6531.html#section-3.2)

### PIPELINING, refusal and an ambiguous send

With PIPELINING advertised, the fixture saw `MAIL FROM`, both `RCPT TO` commands and `DATA` before releasing the first envelope reply. With the advertisement absent, the client exchanged the commands sequentially. The DSN case included ENVID and RET on MAIL and NOTIFY on RCPT. A mixed send reported success after final `250` and retained the rejected RCPT exchange in `SmtpSessionLog`. With `AllOrNone` enabled and PIPELINING disabled, it stopped before DATA. `VerifyRecips` returned the refused address and reset the envelope. Dropping the final reply yielded `ConnectionLost`. The client had already uploaded the MIME and the application would have to reconcile acceptance before retrying.

[Chilkat SMTP log](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpSessionLog) · [Failure reasons](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#SmtpFailReason) · [Chilkat DSN](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#DsnEnvid)

### What the callbacks reported

MailMan’s listener reported connection and SMTP phase events. The 630 KB MIME test also returned incremental percentage values through `percentDone`. A cumulative upload byte count remains unverified. The Java package reported both server certificate-chain and hostname checks disabled by default. The fixture read these defaults directly and used plaintext for its SMTP exchanges.

[Chilkat progress listener](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#ProgressInfo) · [Chilkat TLS flags](https://www.chilkatsoft.com/refdoc/java2_MailManRef.html#RequireSslCertVerify)

## Adoption signals

The 11 December research snapshot records public counts, with different scopes and times of collection. GitHub counts are for the specific repositories below. MvnRepository’s indexed dependents and overall rank describe its catalog. None of these measures enters the scorecard.

| Project | GitHub stars | Forks | MvnRepository dependents | MvnRepository rank in the research snapshot |
| --- | --- | --- | --- | --- |
| Simple Java Mail | 1,288 | 273 | 81 | #4,755 |
| Vert.x Mail Client | 40 | 40 | 63 | #4,532 |
| HubSpot NioSmtpClient | 34 | 24 | 1 | #208,382 |

[SJM repository](https://github.com/bbottema/simple-java-mail) · [SJM Maven listing](https://mvnrepository.com/artifact/org.simplejavamail/simple-java-mail) · [Vert.x Mail Client repository](https://github.com/vert-x3/vertx-mail-client) · [Vert.x Maven listing](https://mvnrepository.com/artifact/io.vertx/vertx-mail-client) · [NioSmtpClient repository](https://github.com/HubSpot/NioSmtpClient) · [NioSmtpClient Maven listing](https://mvnrepository.com/artifact/com.hubspot/NioSmtpClient)

The snapshot found 23 Stack Overflow questions tagged `simple-java-mail`. It found no dedicated Vert.x mail-client tag. The 14,687 stars on Vert.x core and 2,717 questions tagged `vert.x` describe the wider framework. Catalog ranks can vary across captures.

[SJM questions](https://stackoverflow.com/questions/tagged/simple-java-mail) · [Vert.x core](https://github.com/eclipse-vertx/vert.x) · [Vert.x questions](https://stackoverflow.com/questions/tagged/vert.x) · [SJM Maven listing](https://mvnrepository.com/artifact/org.simplejavamail/simple-java-mail)

Chilkat reported about 25,000 customers across its product line in June 2008. The snapshot counted about 27.1 million lifetime downloads across its NuGet packages, 323 questions tagged `chilkat` and 35 tagged `chilkat-email`, which covers SMTP, IMAP and POP3. Java SMTP deployment counts and exact-name search volumes remain unverified.

[Chilkat customers](https://www.chilkatsoft.com/customers.asp) · [Chilkat NuGet profile](https://www.nuget.org/profiles/chilkat) · [Chilkat questions](https://stackoverflow.com/questions/tagged/chilkat) · [Chilkat Email questions](https://stackoverflow.com/questions/tagged/chilkat-email)

## Additional reference client

The Python asyncio client from the August landscape gives another point of comparison for the execution model.

### aiosmtplib (Python) · 5.1.3

For an asyncio worker, aiosmtplib offers awaited SMTP operations, TLS and authentication, and structured refusal errors. A successful sendmail() returns refused recipients and the server’s final message. Sending several coroutines through a single client still serializes its transactions. The tagged send path awaits MAIL, each RCPT and then DATA. More SMTP instances can run concurrently when an application supplies the scheduling.

[aiosmtplib release](https://pypi.org/project/aiosmtplib/5.1.3/) · [Return contract](https://aiosmtplib.readthedocs.io/en/stable/reference.html#aiosmtplib.SMTP.sendmail) · [Tagged command order](https://github.com/cole/aiosmtplib/blob/v5.1.3/src/aiosmtplib/smtp.py#L1438-L1483)

## Evidence and repeatability

The scored profiles identify the library versions assessed. The research uses vendor documentation, tagged source and focused loopback observations.

### A small refusal-and-disconnect experiment

For the Python refresh, a scripted socket peer exercised the tagged CPython 3.15.3 smtplib.py on a local Python 3.13.15 runtime. The fixture observed ENVID, SMTPUTF8 and BODY=8BITMIME on MAIL FROM, NOTIFY on RCPT, and a 450 refusal dictionary alongside an accepted recipient after a successful transfer. An EOF following the DATA terminator raised SMTPServerDisconnected. This checks the tagged module in that fixture. It supplies no cross-library timing data.

[Pinned Python envelope loop](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L878-L911) · [Pinned DATA exchange](https://github.com/python/cpython/blob/v3.15.3/Lib/smtplib.py#L563-L590)

### How to repeat a comparison

Pin the client, MIME and transport components. Use a disposable loopback relay with identical EHLO capabilities. Capture every envelope reply, the submitted MIME bytes and the final reply seen by the client. Include a lost-final-reply case, a temporary whole-message refusal and mixed recipients. A relay-side capture can show what emerged from a particular run; the caller can act only on the evidence exposed to it.

[SMTP transaction](https://www.rfc-editor.org/rfc/rfc5321.html#section-3.3) · [Delivery status parameters](https://www.rfc-editor.org/rfc/rfc3461.html) · [SJM replay boundary](https://github.com/bbottema/simple-java-mail/blob/f3aa13691fa3d869de7328a05027fc1635506477/modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java)

### Following the evidence

The scorecard and thirteen peer radars follow the order of the capability sheets. The website’s shared comparison data defines the checks for both the Java and cross-language pages. Each profile links the score to its component and evidence. The current progress assessment appears under “How the 10.0.0 assessment changed.” The historical links open the August survey and the former standalone companion at their recorded Git revisions.

[Shared comparison data](https://github.com/simple-java-mail/simplejavamail.org/blob/codex/10.0.0-content/src/_data/smtpComparison.mjs) · [Per-stack evidence](https://github.com/simple-java-mail/simplejavamail.org/tree/codex/10.0.0-content/src/_lib/smtp-peers)

[Interactive comparison](https://www.simplejavamail.org/smtp-libraries-across-languages.html) · [Original study](https://github.com/bbottema/simple-java-mail/blob/4409b6d80ac64946870818cdd64d83ebe441a26d/docs/research/simple-java-mail-world-class-smtp-research.pdf) · [Progress record](https://github.com/bbottema/simple-java-mail/blob/744853c6ba5efaf12c2fd2fa0e3197f43d918414/docs/archive/simple-java-mail-world-class-smtp-progress-report-v1.md)
