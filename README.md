# Simple Java Mail

[![Maven Central](https://img.shields.io/maven-central/v/org.simplejavamail/simple-java-mail.svg?style=flat&label=Maven%20Central)](https://central.sonatype.com/artifact/org.simplejavamail/simple-java-mail)
[![Javadocs](https://javadoc.io/badge2/org.simplejavamail/maven-master-project/javadoc.svg)](https://javadoc.io/doc/org.simplejavamail/maven-master-project)
[![Java 11+](https://img.shields.io/badge/Java-11%2B-607d8b.svg?style=flat)](docs/DEVELOPMENT.md)
[![Apache-2.0](https://img.shields.io/badge/license-Apache--2.0-blue.svg?style=flat)](LICENSE)

**Simple to use. Built for the real world.**

Simple Java Mail builds well-formed MIME through a streamlined Java API. That same API covers reusable message rules, transport security, DKIM, S/MIME, OpenPGP/MIME, diagnostics, conversion, authenticated SOCKS, and advanced SMTP delivery.

## Send a first email

**Unreleased 10.0.0:** the dependency coordinates and examples in this README target **10.0.0**.
Until 10.0.0 is published, these coordinates require locally built and installed 10.0.0 artifacts.
For the published 9.x API and dependencies, see the [9.3.9 README](https://github.com/bbottema/simple-java-mail/blob/9.3.9/README.md).

Simple Java Mail is published to Maven Central. Start with `simple-java-mail`, the core dependency. Add a feature module only when you need it, using the same version as the core dependency. The 10.x libraries require Java 11 or newer; 9.x is the last line that runs on Java 8. After 10.0.0, 9.x is maintenance-only: new work goes to 10.x, while critical fixes may be backported when that can be done safely without dropping Java 8 support.

### Maven

```xml
<dependency>
    <groupId>org.simplejavamail</groupId>
    <artifactId>simple-java-mail</artifactId>
    <version>10.0.0</version>
</dependency>
```

### Gradle

```groovy
implementation 'org.simplejavamail:simple-java-mail:10.0.0'
```

### Build, send, and close

```java
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import java.util.concurrent.ExecutionException;

public class FirstSend {
    public static void main(String[] args) throws ExecutionException, InterruptedException {
        SimpleJavaMail mail = SimpleJavaMail.fromDefaults();
        Email email = mail.emailBuilder().startingBlank()
            .from("Sender", "sender@example.org")
            .to("Recipient", "recipient@example.net")
            .withSubject("It works")
            .withPlainText("Your first Simple Java Mail message.")
            .buildEmail();

        try (Mailer mailer = mail.mailerBuilder()
                .withSMTPServer(System.getenv("SMTP_HOST"), 587,
                    System.getenv("SMTP_USER"), System.getenv("SMTP_PASSWORD"))
                .withTransportStrategy(TransportStrategy.SMTP_TLS)
                .buildMailer()) {
            mailer.sync().sendMail(email);
        }
    }
}
```

Match the port and transport strategy to your SMTP service. In an application, build the Mailer once, reuse it, and close it during shutdown;
Spring manages that lifecycle for its Mailer bean. The standalone example above uses try-with-resources.

To change a built message, use `mail.emailBuilder().copying(email)` and build a replacement. Copies retain test-inbox routing and other metadata;
later builder edits take precedence over the copied content, including content interpreted from protected input.

## Add HTML and attachments

The following snippets assume your reusable `mail` factory and `mailer` are still in application scope.

```java
Email email = mail.emailBuilder().startingBlank()
    .from("sender@example.org")
    .to("Alice <alice@example.net>, Bob <bob@example.net>")
    .withSubject("Your report")
    .withPlainText("Your report is attached.")
    .withHTMLText("<p>Your report is <strong>attached</strong>.</p>")
    .withAttachment(java.nio.file.Path.of("report.pdf"))
    .buildEmail();
```

Email To/Cc/Bcc conveniences parse every mailbox in the supplied string. A supplied name, such as `.to("Accounts", addresses)`, overrides every embedded name.
The plural `recipientsBuilder()` shares complete-list interpretation, including quoted names, legacy separators and RFC group members.
Its default name fills missing names; its fixed name replaces embedded names. Use it for those policies or recipient-specific metadata.
Keep attachment files available until sending finishes.

Read attachment content with `resource.readAllBytes()` or `resource.readAllData(charset)`. These convenience methods close their own streams
and report I/O failures through `MailException`. For caller-managed streaming, use `resource.openStream()` in try-with-resources and handle
ordinary `IOException`. See [reading attachments](https://www.simplejavamail.org/features.html#section-reading-attachments).

## Send in the background

```java
MailSubmission send = mailer.async().sendMail(email);
send.getOutcome().thenAccept(outcome -> {
    outcome.getSubmissionReceipt().ifPresent(receipt -> System.out.println(receipt.getStatus()));
    outcome.getFailure().ifPresent(failure -> System.err.println(failure.getMessage()));
}).exceptionally(failure -> {
    System.err.println("Could not obtain or record the outcome: " + failure.getMessage());
    return null;
});
```

Use `getCompletion()` when you need a receipt on success and an exception on failure. Use `getOutcome()` to record this send’s receipt and failure together. Once the send has its observation ID, missing diagnostics cannot take that outcome away.
Use `outcome.isSuccessfulAndFullyAccepted()` when a job requires a clean send and confirmation for every recipient.
If you put jobs back when the Mailer is full, check `outcome.getAdmissionRejectionReason() == AsyncQueueRejectionReason.QUEUE_FULL`.
That identifies the refusal of this send, even when your application submits other work from a callback.
If the server accepted the message but closing the connection failed, the outcome keeps both the receipt and the cleanup error.
Check the receipt before considering a retry. SMTP acceptance still leaves final delivery open.
Synchronous operational failures throw `MailException`. Graceful Mailer shutdown drains admitted sends.
See [execution, failure handling, and lifecycle](https://www.simplejavamail.org/sending-and-execution.html).

## Configure once, reuse everywhere

A `Mailer` keeps SMTP settings, transport policy, defaults, overrides, validation, signing, proxy configuration, and delivery behavior out of individual call sites. Configure it with the [Java builder API](https://www.simplejavamail.org/configuration.html#section-programmatic-api-common), [property files, system properties, or environment variables](https://www.simplejavamail.org/configuration.html#section-config-properties), or let the [Spring module](https://www.simplejavamail.org/spring.html) create and inject it.

`SimpleJavaMail.fromDefaults()` resolves the conventional classpath file, environment variables, and system properties into one lazy immutable snapshot. For explicit source ordering or more than one mail setup in the same JVM, build a `SimpleJavaMailConfig` with `ConfigLoader.builder()`—including `withPropertiesFile(Path)` for filesystem configuration—and pass it to `SimpleJavaMail.withConfig(config)`.

Java timeout, worker keep-alive and pool lifetime settings use `Duration`. Debug output is configured as one immutable group:

```java
mailerBuilder
    .withConnectionConfig(ConnectionConfig.builder()
        .withSessionTimeout(Duration.ofSeconds(10))
        .build())
    .withAsyncExecutionConfig(AsyncExecutionConfig.builder()
        .withKeepAliveTime(Duration.ofSeconds(30))
        .build())
    .withDebugConfig(SessionDebugConfig.builder()
        .withEnabled(true)
        .withOutput(SessionDebugOutput.SLF4J)
        .build());
```

These settings accept whole milliseconds within the supported integer range; property and CLI values retain their numeric millisecond units.
Advanced settings use immutable groups: `ConnectionPoolConfig`, `AsyncExecutionConfig`, `SocksProxyConfig`, `SendingLimitsConfig`, `ConnectionConfig`, `TlsConfig` and `ValidationConfig`. Replacing a group replaces its supplied choices; omitted fields resolve from applicable configuration. Use `toBuilder()` to edit an existing group, or `useConfiguredDebugConfig()` / `useConfiguredTelemetryConfig()` on the Mailer builder to restore inherited choices. Builder group getters expose supplied choices; `mailer.getOperationalConfig()` exposes resolved settings. Explicit worker count and keep-alive choices also apply without the batch module.

`mailer.getOperationalConfig().getVerifyingServerIdentity()` returns nullable `Boolean`: true or false for a known configured setting,
and null when unspecified or unrecognized. A supplied Session's missing setting stays missing; inspection does not guess provider defaults
or prove runtime TLS security. See the [inspection migration guidance](https://www.simplejavamail.org/migration-notes-10.0.0.html#tls-identity-inspection).

Connection configuration is checked during `buildMailer()`. The default `ConnectionConflictPolicy.REJECT_CONFLICTS` rejects different explicit factory, Session, raw-property and Java choices for the same supported connection setting. Normal file/environment/Spring precedence resolves first, equivalent parsed values are compatible, and built-in defaults do not conflict. For deliberate customization, select `mailerBuilder.withConnectionConflictPolicy(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES)`: explicit typed Java members win over raw counterparts, while unspecified members retain applicable supplied values. A supplied Session keeps its omitted settings; raw SOCKS endpoints can combine with SJM proxy credentials for authenticated proxying. Locks and mandatory TLS rules apply in both modes. See [connection configuration conflicts](https://www.simplejavamail.org/understanding-configuration.html#connection-conflicts).

Authenticated SOCKS uses the optional client module to connect to the configured proxy. Remove local bridge port settings when migrating. See the [proxy migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html#proxy-bridge-port).

A known SOCKS proxy credential rejection stops failover by default, just like an SMTP login rejection. `withFailoverOnAuthenticationFailure(true)` permits another configured, eligible destination. Certificate verification has its own permission. See the [failover guide](https://www.simplejavamail.org/smtp-connection-failover.html).

Trusted-host lists with the same exact names are compatible even when ordered differently or repeated. Factory objects are compared by identity, and an untouched supplied Session keeps its omitted settings. Raw SOCKS host values can include a port; a separate raw port takes precedence over the embedded one.

A supplied Session keeps its native Authenticator, providers and address mapping. Declare `mail.transport.protocol` on it, or through
`withProperty(...)`, when asking SJM to interpret protocol-specific settings or probe a connection. Ordinary native sending can still use
its address mapping without that declaration. The active `mail.smtp.class` or `mail.smtps.class` provider selector participates in the same
conflict policy. OAuth connections leave username resolution to the selected provider.

Additional properties are assembled before SJM creates an owned Session. Use `withProperties(Properties)` to retain runtime objects such
as `mail.event.executor`; `withProperty(String, Object)` converts its value to text. For Session-scoped events on a Session you supply,
configure the executor before creating that Session. An ineffective late replacement fails at Mailer construction. See
[Session initialization and event delivery](https://www.simplejavamail.org/configuration.html#session-construction-properties).

Use [locked configuration](https://www.simplejavamail.org/configuration.html#section-locked-configuration) when selected centrally supplied values must stay fixed within that factory. For example, `simplejavamail.locked.smtp.host=relay.company.com` rejects a conflicting relay choice, while `simplejavamail.locked.defaults.bcc.address=archive@company.com` keeps that recipient in the actual delivery envelope. Ordinary settings remain customizable; an independently configured factory remains possible.

This leaves application code to describe each email while shared rules stay in one reusable place.

Email setters retain submitted choices. Ordinary `buildEmail()` creates the message without applying templates; use `buildEmailCompletedWithDefaultsAndOverrides(...)` for explicit completion, or let the selected Mailer apply its templates during preparation. Scalar values, recipient/resource additions and header lists keep their own documented precedence rules. Mailer construction captures its complete owned failover route and validates its configuration before allocating owned workers or pools. See [when configuration is resolved](https://www.simplejavamail.org/understanding-configuration.html#configuration-resolution-timing).

Automatic image settings are finalized at `buildEmail()`, before reading images. An ordinary inherited image-base URL is ignored when URL resolution is disabled, or when you replace or explicitly clear that base; a malformed selected base fails the build when URL resolution is enabled. Mandatory locks still apply. See [image configuration timing](https://www.simplejavamail.org/features.html#automatic-image-configuration-timing).

Malformed image URLs in the HTML follow the ordinary unresolved-image choice, including when a valid URL base is configured. Optional resolution leaves those references in the HTML; use `embeddedImageAutoResolutionMustBeSuccesful(true)` when they should stop construction. See [automatic-image resolution failures](https://www.simplejavamail.org/features.html#automatic-image-resolution-failure).

Message settings, including DKIM signing, use an `Email` template rather than a separate Mailer-specific feature API:

```java
Email defaults = mail.emailBuilder().startingBlank()
    .signWithDomainKey(dkimConfig)
    .buildEmail(); // a policy template does not need a sender or recipients

Mailer mailer = mail.mailerBuilder()
    .withEmailDefaults(defaults)
    .buildMailer();
```

This template replaces the factory's property-derived message defaults. To retain those defaults, first materialize them with `buildEmailCompletedWithDefaultsAndOverrides()` and edit a copy. See the [defaults and overrides guide](https://www.simplejavamail.org/configuration.html#section-config-mailer) for precedence, clearing, and per-email opt-outs. Actual sends still require a sender and recipients after defaults have been applied.

`useConfiguredEmailDefaults()` restores factory defaults; `withoutEmailDefaults()` removes ordinary defaults while retaining configuration locks.
On `EmailTemplateOptions.Builder`, repeated `dontApplyDefaultValueFor(...)` and `dontApplyOverrideValueFor(...)` calls accumulate exclusions. Use the corresponding `allow...ValueFor(...)` method to remove named exclusions, or `clearDefaultValueSuppressions()` / `clearOverrideValueSuppressions()` to remove all local exclusions. Empty suppression calls do nothing; global ignore flags and locks keep their meanings. Supply the completed options through `emailBuilder.withTemplateOptions(...)`.

Calendar method and text form one template value. Excluding either `CALENDAR_METHOD` or `CALENDAR_TEXT` skips that source's whole calendar while retaining the Email's own calendar; calendar transfer encoding stays independent.

If you control the SMTP relay, you can [approve its current and replacement public keys](https://www.simplejavamail.org/security.html#section-relay-key-pinning) during a rotation.
Use `TlsConfig.builder().withServerPublicKeyPins(currentPin, nextPin).build()` with mandatory TLS.
If you supply an SMTPS Session with a custom socket factory, set `mail.smtps.socketFactory.fallback=false` so a retry cannot hide a rejected key.
The [connection probe](https://www.simplejavamail.org/debugging.html#section-relay-key-check) shows which key answered and whether it matched.

### Spring Boot

Spring Boot 2.7 and 3.x applications can add the dedicated starter. It brings in `spring-module`, discovers the integration automatically, and creates
one `SimpleJavaMailConfig`, `SimpleJavaMail`, and `Mailer` bean without an `@Import`. The application supplies its own Boot line and therefore keeps its
Boot-managed Spring Framework and SLF4J versions. The starter coordinates below also target the unreleased current branch; build them locally until
10.0.0 is published:

```xml
<dependency>
    <groupId>org.simplejavamail</groupId>
    <artifactId>simple-java-mail-spring-boot-starter</artifactId>
    <version>10.0.0</version>
</dependency>
```

```groovy
implementation 'org.simplejavamail:simple-java-mail-spring-boot-starter:10.0.0'
```

Configure the Mailer through the usual keys and inject it directly:

```properties
simplejavamail.smtp.host=smtp.example.org
simplejavamail.smtp.port=587
simplejavamail.transportstrategy=SMTP_TLS
simplejavamail.smtp.username=${SMTP_USER}
simplejavamail.smtp.password=${SMTP_PASSWORD}
```

```java
@Service
class NotificationService {
    private final Mailer mailer;
    private final SimpleJavaMail mail;

    NotificationService(Mailer mailer, SimpleJavaMail mail) {
        this.mailer = mailer;
        this.mail = mail;
    }
}
```

Each bean backs off independently when the application supplies the same type. The auto-configured Mailer is closed with the application context; a
replacement follows the lifecycle declared or inferred by its own Spring bean definition. With no SMTP host at all, the context still starts with
`localhost` as a development fallback, but sending requires an SMTP server there. Plain Spring applications can continue to use `spring-module` with
`@Import(SimpleJavaMailSpringSupport.class)`.

## Add only what you need

Optional modules extend the same API and add their dependencies only when selected. Use the same Simple Java Mail version for every module. Some integration artifacts already depend on `simple-java-mail`; the modules guide notes when you do not need to declare it separately.

| Requirement | Artifact |
| --- | --- |
| Default Angus SMTP provider and delivery adapter (included transitively; exclude it only when replacing the provider) | `angus-mail-provider-module` |
| [DKIM domain signing](https://www.simplejavamail.org/modules.html#dkim-module) | `dkim-module` |
| [S/MIME signing, encryption, and reading](https://www.simplejavamail.org/modules.html#smime-module) | `smime-module` |
| OpenPGP/MIME signing, encryption, verification, and decryption | `openpgp-module` |
| [Pooled and clustered delivery](https://www.simplejavamail.org/modules.html#batch-module) | `batch-module` |
| [Authenticated SOCKS proxies](https://www.simplejavamail.org/modules.html#authenticated-socks-module) | `authenticated-socks-module` |
| [Outlook `.msg` parsing and conversion](https://www.simplejavamail.org/modules.html#outlook-module) | `outlook-module` |
| [Spring Boot auto-configuration](https://www.simplejavamail.org/spring.html) | `simple-java-mail-spring-boot-starter` |
| [Spring-managed configuration](https://www.simplejavamail.org/modules.html#spring-module) | `spring-module` |
| [Application-owned OpenTelemetry traces and metrics](https://www.simplejavamail.org/opentelemetry.html) | `open-telemetry-module` |
| [Command-line sending and validation](https://www.simplejavamail.org/modules.html#cli-module) | `cli-module` (Java 17+; the other modules require Java 11+) |
| [OSGi and Apache Karaf](https://www.simplejavamail.org/modules.html#karaf-module) | `karaf-module` |

The [modules guide](https://www.simplejavamail.org/modules.html) lists each coordinate, its main transitive dependencies, and the capabilities it enables.

## Advanced sending controls

Choose `mailer.sync().sendMail(email)` to finish on the caller thread or `mailer.async().sendMail(email)` to schedule SMTP work. Both produce a submission receipt, which you can ignore when only completion matters; asynchronous sends expose it through `MailSend.getCompletion()`. Sync failures throw directly, while async operational failures complete exceptionally. Destination selection, Email templates and validation run during executor execution for async sends. The two cached views share the same Mailer, pool and lifecycle. There is no Mailer-wide async default in 10.0.0; see the [execution-view migration](https://www.simplejavamail.org/migration-notes-10.0.0.html#explicit-send-mode).

For an approved alternative SMTP route, configure `.withFailoverMailer(alternative, FailoverPolicy.builder().build())`. [Connection failover](https://www.simplejavamail.org/smtp-connection-failover.html) works for sync/async sends with or without pooling and returns to the primary after recovery. Failover never replays a message after provider invocation. A separately configured [retry policy](https://www.simplejavamail.org/mail-send-retries.html) may retry a safely refused submission on the selected destination, without reopening failover. The selected Mailer owns ordinary Email templates and SMTP settings; mandatory message locks remain binding along the route. Busy pools still wait normally rather than triggering failover.

On managed Angus connections, sending also checks the prepared email against the server's advertised SIZE limit before submitting it. `receipt.getMessageSize()` and `receipt.getServerMaximumMessageSize()` show the measured content size and reliable server limit in bytes, or `null` when unavailable. An oversized email fails locally with these facts in its failure receipt. This is separate from your own `ValidationConfig.Builder.withMaximumEmailSize(...)` limit and offline rehearsal. See [message size diagnostics](https://www.simplejavamail.org/analyzing-send-results.html#section-message-size).

If the next invoice is still in your outbox, [let the Mailer tell you when to fetch it](https://www.simplejavamail.org/integration-toolbox.html#section-when-to-claim). Use `mailer.capacity()` to check for room or register a listener. Give each dispatcher its own listener with one callback. A signal lets you decide how much to take. With a finite built-in queue, a grant saves one place before you start signing the invoice.

```java
var invoices = mailer.capacity().listener()
    .onAdmissionGranted(billing::sendNextInvoice)
    .withGrantExpiry(Duration.ofSeconds(30))
    .registerPaused();
final AutoCloseable arrivals;
try {
    arrivals = outbox.onInvoiceArrived(invoices::wakeUp);
} catch (RuntimeException setupFailure) {
    invoices.close();
    throw setupFailure;
}
invoices.resume(); // Check for invoices already waiting, including any saved during setup.
```

Keep the claim token with the invoice, submit through the grant and [record the outcome against that claim](https://www.simplejavamail.org/integration-toolbox.html#section-track-claim). Return `PullResult.CONTINUE` to ask for the next place, or `PullResult.WAIT_FOR_WORK` when the outbox is empty. Wake the listener after committing work and when the outbox recovers from an outage. Even with one worker and zero waiting places this lets you process a series of invoices. A send started from an [inline completion](https://www.simplejavamail.org/sending-and-execution.html#section-inline-completion) can still find the worker busy.

Here the application’s subscription returns a handle. Call `arrivals.close()` to unsubscribe before retiring the dispatcher. Wait for `invoices.closeAsync()` to finish any active callbacks and return all unused grants. Once every producer has stopped, drain sends with `mailer.closeAsync()`, then finish the result writes before closing storage. Keep any executors you supply running through their part of shutdown. They must run accepted tasks and throw on rejection.

If a cancelled send or a retry whose worker failed to start still holds the last place, [inspect pending completions](https://www.simplejavamail.org/debugging.html#section-async-queue) to see whether results are waiting behind a slow callback. For a single expensive report, [reserve a place directly](https://www.simplejavamail.org/sending-and-execution.html#section-capacity) through `mailer.async().sendReservation()`.

Prefer to leave jobs in the database while every SMTP connection is busy? Use [`onAdmissionGrantedWhenPoolHasRoom`](https://www.simplejavamail.org/sending-and-execution.html#section-pool-grant) with the same handler. If your application already schedules each turn, call [`mailer.async().sendReservation().reserveIfPoolHasRoom()`](https://www.simplejavamail.org/sending-and-execution.html#section-scheduled-reservation). The Mailer keeps your place while you prepare the email. Other senders can still use the connections. If the job itself determines the Mailer, [Polar Meridian](https://www.simplejavamail.org/case-studies/polar-meridian.html#leave-most-of-the-queue-in-the-database) shows how to reserve after composition and before signing or charging quota.

For bursty background work, `AsyncExecutionConfig.builder().withQueueCapacity(100).rejectWhenFull().build()`, supplied with `withAsyncExecutionConfig(...)` bounds waiting async tasks and reports saturation through their futures and the mail-send observer. The [queue and backpressure guide](https://www.simplejavamail.org/sending-and-execution.html#section-async-queue) covers bounded admission waits, diagnostics, and graceful shutdown. The default remains unbounded; this is not a durable mail queue.

For an obsolete notification, retain its `MailSend` and call `requestCancellation()`. A total budget is opt-in with `withMailSendTimeout(Duration.ofSeconds(30))`. Neither a request nor a timeout proves non-acceptance: inspect the eventual completion and any receipt. See [deadlines and cancellation](https://www.simplejavamail.org/sending-and-execution.html#section-send-deadlines).

Who will receive an invoice? `email.getRecipients()` shows the draft. [Preview delivery addresses](https://www.simplejavamail.org/debugging.html#section-preview-envelope) to include hidden archive copies or a staging redirect before reading attachments. `previewDeliveryEnvelope` returns the common instructions when all configured routes agree. Use `previewDeliveryRoutes` to inspect differences.

```java
SmtpDeliveryEnvelope delivery = mailer.previewDeliveryEnvelope(invoice);
int recipientCount = delivery.getRecipients().size();

// Only use approved samples here. The relay sees the sender and delivery addresses.
SmtpRecipientProbeReport check = mailer.sync().probe()
        .withAuthentication().recipients(onboardingEmail);
```

A [recipient probe](https://www.simplejavamail.org/debugging.html#section-probe-recipients) reports each reply and resets before upload. A relay can still refuse the actual submission. For a simple connection check, call `mailer.sync().testConnection()`. To inspect the greeting, capabilities and TLS, use `mailer.sync().probe().connection()`. Both probe types support `async()`, optional authentication and explicit `allRoutes()`.

If a relay refuses a login as the worker stops, you can see both facts. Check `isInterrupted()` on the connection or recipient report alongside the failure and any replies. With `allRoutes()`, check the overall report too. The worker can stop after the last relay has finished. Try the [loopback demo](modules/simple-java-mail/src/test/java/demo/SmtpConnectionProbeDemoApp.java).

Use [`sjm probe` or `sjm probe-recipients`](https://www.simplejavamail.org/cli.html#section-probe) from the CLI, including in daemon mode. A successful report returns exit code 0. Failed and unsupported reports stay on stdout and return 3.

To match a later delivery-status notification to a particular send, retain `receipt.getEnvelopeId()`. The bundled Angus adapter generates a fresh UUID on each DSN-capable send; otherwise the value is `null` and sending continues normally. Use `SmtpDeliveryOptions.Builder.fixingEnvelopeId("order-42-attempt-1")` to supply a fixed value instead; that explicit request fails before submission if DSN is unsupported. ENVID is separate from Message-ID and leaves MIME bytes unchanged. Your application fetches later notifications; Simple Java Mail interprets their delivery reports when you convert them to Email. See the [ENVID usage and sample report](https://www.simplejavamail.org/features.html#section-dsn-envelope-id).

For a message whose later SMTP hops must also use TLS, supply `SmtpDeliveryOptions.builder().withTlsRequiredForOnwardDelivery().build()` through `withSmtpDeliveryOptions(...)`. The bundled Angus adapter sends it only when the actual first-hop connection uses authenticated TLS and advertises RFC 8689 REQUIRETLS after TLS negotiation; otherwise the attempt fails before `MAIL FROM`. `receipt.isRequireTlsUsed()` confirms that the parameter was actually issued, not that every later relay complied or that delivery occurred. Use `simplejavamail.defaults.requiretls=true` for an ordinary suppressible Email default. See [first-hop TLS versus onward REQUIRETLS](https://www.simplejavamail.org/security.html#section-requiretls).

Recipients can choose their own DSN notifications with `.withDeliveryStatusNotificationNotifyOptions(...)`; groups provide default/fixed/clear policies using the same pattern as S/MIME certificates. Explicit recipient preferences beat the Email fallback and require provider/DSN support. The managed Angus transport also adds ORCPT from actual envelope recipients when supported, without changing MIME content or requesting extra notifications. See [recipient DSN examples and provider boundaries](https://www.simplejavamail.org/features.html#section-dsn-recipients).

For an SMTP service with sending limits, configure counts and periods instead of adding sleeps around your calls:

```java
Mailer mailer = mail.mailerBuilder()
    .withSMTPServer("relay.example.org", 587, user, password)
    .withTransportStrategy(TransportStrategy.SMTP_TLS)
    .withSendingLimitsConfig(SendingLimitsConfig.builder()
        .withMessageRateLimit(30, Duration.ofMinutes(1))
        .withRecipientRateLimit(100, Duration.ofMinutes(1))
        .withRateLimitGroup("company-account")
        .withRateLimitBurstsAllowed(false)
        .build())
    .buildMailer();
```

These are example limits, not defaults: sending is unlimited unless you configure a rule. Both rules apply. Named groups share allowance between Mailers from the same factory; separate factories and processes remain independent. The limit counts attempted provider submissions, including rejections, not final delivery. BCC and delivery-list overrides count toward the recipient rule. An email larger than the entire recipient allowance fails instead of being split or waiting indefinitely.

Ordinary sends wait before borrowing a connection; simple batches and open-connection scopes keep their shared connection during waits, so consider your server's idle timeout. Cancellation and total send deadlines include rate waiting. Observers can inspect `outcome.getDiagnostics().orElseThrow().getRateLimitWait()` separately from scheduling and connection acquisition. See [the sending-limit guide and property examples](https://www.simplejavamail.org/sending-and-execution.html#section-sending-limits).

Choose message preflight by what your code needs back:

| Need | Call |
| --- | --- |
| Only stop if this Mailer cannot prepare the Email; no prepared details are needed | `mailer.validate(email)` |
| Inspect or retain the effective Email, EML bytes, size, Message-ID, or envelope addresses | `MailRehearsal rehearsal = mailer.rehearse(email)` |
| Check individual notification choices in delivery order, including repeated addresses | `rehearsal.getDeliveryEnvelope().getRecipients()` |
| Keep the message you inspected and its delivery envelope together for a later send | `Email ready = mail.integration().finalizeForQueue(rehearsal)` |

Both full calls perform the same no-SMTP preparation. `validate` returns `void`: successful preparation returns normally, and invalid preparation throws. A successful `rehearse` call has therefore already validated the Email—do not call `validate` first. The [complete getting-started guide](https://www.simplejavamail.org/download.html) explains each step.

Rehearsal uses the Mailer you call, not a future cluster or failover destination. A selected destination can apply different message rules.
`rehearse(...)` and `validate(...)` remain usable during and after `close()`; sending shutdown retains that Mailer's preparation settings and does not wait for standalone previews. Keep borrowed content available while preparing it, even after sending has closed.
Built Emails own their recipient/header metadata and copy supplied content arrays; later builder changes do not change an earlier Email.
Application-owned attachment data sources and forwarded MIME messages remain borrowed, so keep them stable while an operation consumes them.
For a file attachment, use `.withAttachment(Path.of("report.pdf"))` or `.withAttachment("Quarterly report.pdf", path)`. Each read opens a fresh read-only stream; building or copying an Email does not read the file. Keep its filesystem open until content consumption finishes.

When the application needs a durable checkpoint after SMTP submission, inspect the provider-neutral receipt returned by every single-email send:

```java
try {
    MailSubmissionReceipt receipt = mailer.sync().sendMail(email);

    database.markSubmitted(
        receipt.getEmailId(),
        receipt.getStatus(),
        receipt.getSubmittedAt());
} catch (MailSubmissionException failure) {
    MailSubmissionReceipt receipt = failure.getSubmissionReceipt().orElseThrow();
    log.warn("Submission {}: accepted={}, unsent={}, invalid={}",
        receipt.getStatus(),
        receipt.getAcceptedRecipients(),
        receipt.getValidUnsentRecipients(),
        receipt.getInvalidRecipients(),
        failure.getCause());
}
```

`ACCEPTED` confirms SMTP submission for all envelope recipients, not final mailbox delivery. Failed and partial attempts throw `MailSubmissionException` while preserving the original Jakarta Mail exception and the same recipient facts. `UNKNOWN` means the transport cannot tell whether the server accepted anything; do not automatically retry that outcome unless duplicate submission is acceptable or prevented. The [submission receipt guide](https://www.simplejavamail.org/features.html#section-submission-receipts) covers asynchronous and open-connection use.

Catch `MailSendException` to handle submission, timeout, cancellation and per-email cleanup failures together. Its `getSubmissionReceipt()` returns an `Optional`: missing facts do not prove that nothing was submitted. A cleanup failure can retain an `ACCEPTED` receipt. Preparation and admission failures retain their existing exception types.

Choose how an Email handles a recipient rejection with `SmtpDeliveryOptions.Builder.withSendingToAcceptedRecipients(true)` to continue for accepted recipients, or `false` to withhold content for everyone after a known rejection. Continuing still fails the overall send with a `PARTIALLY_ACCEPTED` receipt if the server accepts only some recipients. Clearing the choice allows defaults and existing provider behavior to apply again; it is not an explicit false.

Use `simplejavamail.defaults.sendtoacceptedrecipients` for a default, or `simplejavamail.locked.defaults.sendtoacceptedrecipients` to keep the choice fixed within a factory. Exact emails carry the choice without changing their bytes. See the [three-recipient walkthrough](https://www.simplejavamail.org/analyzing-send-results.html#section-partial-send) for both choices, output and advanced-provider compatibility.

For individual replies, inspect `receipt.getRecipientResults()`: each result retains the envelope address, its RCPT reply (including an optional enhanced status such as `4.2.0`), and its final submission disposition. A positive RCPT reply is not final message acceptance. `receipt.getRetryDisposition()` distinguishes known-safe retry candidates from permanent rejection, missing provider facts, and duplicate risk; `getRetryableRecipients()` returns candidates only for the safe-to-retry dispositions. These are inputs to your retry policy, not an automatic resend facility. The existing accepted/unsent/invalid lists remain available.

Logging-only receipts describe the intended recipients, including delivery overrides, with unknown acceptance and no SMTP replies. Generic To, Cc and Bcc setters update the same typed lists. A CustomMailer receipt captures that intent before your callback. If the finalized MIME recipient view cannot be read, the receipt keeps the existing typed recipient view.

Sending through an HTTP gateway? Inside `CustomMailer.sendMessage`, use [`mail.integration().resolveDeliveryEnvelope(email, message)`](https://www.simplejavamail.org/integration-toolbox.html#section-custom-handoff) to include private copies and delivery options that the visible headers alone can’t tell you about. Your callback decides how to map them to the gateway.

For cross-cutting audit and metrics code, configure one terminal observer on the reusable `Mailer`:

```java
Mailer mailer = mail.mailerBuilder()
    .withSMTPServer("smtp.example.org", 587, "user", "password")
    .withSendHandlers(MailSendHandlers.builder()
        .withResultObserver(outcome -> {
            Duration totalTime = Duration.between(
                outcome.getRequestedAt(), outcome.getCompletedAt());

            audit.record(
                outcome.getEffectiveMessageId(),
                outcome.isSuccessful(),
                totalTime);
        })
        .withProgressObserver(progress -> log.info("{}", progress))
        .build())
    .buildMailer();
```

`MailSendOutcome` describes the whole Simple Java Mail attempt, including preparation and asynchronous queue time; its optional `MailSubmissionReceipt` describes SMTP submission facts only. The callback is terminal, and concurrent sends can invoke it on different threads. The default result observer returns before send completion. `MailSendHandlers.Builder.withResultObserver(observer, applicationExecutor)` instead attempts handoff before completion, without waiting for callback or downstream work; the application owns the executor and its rejection policy.

The progress observer shows waiting, preparation, submission, upload where supported, retries and cleanup, without waiting for your callback. Its observation UUID matches `outcome.getObservationId()` across failover and retries; a separate send gets a new ID. Upload completion is not SMTP acceptance, and progress may be coalesced or delivered after the final result. See [live progress and final results](https://www.simplejavamail.org/analyzing-send-results.html#section-live-progress) and the manually runnable [observer demo](modules/simple-java-mail/src/test/java/demo/MailSendObserverDemoApp.java).

When callbacks need state belonging to one send, configure a factory on the reusable Mailer:

```java
mailerBuilder.withSendHandlersFactory(sendId -> MailSendHandlers.builder()
    .withProgressObserver(progress -> dashboard.update(sendId, progress))
    .withResultObserver(outcome -> audit.record(sendId, outcome))
    .build());
```

The factory runs once per logical send, before preparation or individual queue admission, and its handlers are reused across retries and failover. For an individual email, the send deadline starts after ID generation and handler creation. A reserved place can still expire during that setup. Shared handlers and factory-created handlers both receive events, with shared handlers first. Singles initialize on the caller thread; lazy batches initialize each reached email on the execution thread. IDs default to `UUID::randomUUID`; `withSendIdGenerator(...)` accepts a thread-safe supplier of unique, non-null UUIDs. The ID identifies observation and does not change Message-ID or MIME content.

`withSendHandlers(...)` replaces the shared group. Use its `toBuilder()` to retain one observer while changing the other; `clearResultObserver()` and `clearProgressObserver()` remove only their own callback and executor. On the Mailer builder, `clearSendHandlers()` removes shared handlers, `clearSendHandlersFactory()` removes the per-send factory, and `resetSendIdGenerator()` restores random UUIDs. None closes application-owned resources.

Managed Angus connections can also show a slow greeting, STARTTLS or authentication exchange, followed by sender/recipient handling and DATA permission.
Only setup caused by this email is reported; reused connections do not replay old work. Providers without those hooks keep coarse progress and send normally.
DNS, TCP, proxy and implicit-TLS work remain under acquisition where separate boundaries are unavailable.

## Safely retry a temporary SMTP refusal

To retain existing Java choices while editing, use `mailerBuilder.getMailSendRetryPolicy().toBuilder()`. The builder getter returns supplied
choices, including omissions and explicit clears, without resolving or validating an unfinished policy. Omitted fields inherit the factory's
captured properties when the Mailer is built. Read resolved settings from `mailer.getOperationalConfig().getMailSendRetryPolicy()`;
see the [preserving-edit example](https://www.simplejavamail.org/mail-send-retries.html).

```java
MailSendRetryPolicy retry = MailSendRetryPolicy.builder()
    .withMaximumAttempts(3)
    .withRetryDelay(Duration.ofSeconds(30))
    .withRetryBackoff(2, Duration.ofMinutes(5))
    .withRetryJitter(0.2)
    .build();
Mailer mailer = mail.mailerBuilder()
    .withSMTPServer("smtp.example.org", 587)
    .withMailSendRetryPolicy(retry)
    .buildMailer();
MailSend<MailSubmissionReceipt> send = mailer.async().sendMail(email);
```

This is opt-in and applies only to a safely refused temporary whole-envelope submission. Partial acceptance, a lost final reply, permanent rejection and cleanup failure never authorize automatic replay. `MailSendRetryPolicy` also groups `withWaitingCapacity(...)`, `withMaximumMessageSize(...)` and `withMemoryLimit(...)`; these resource settings alone do not enable retries. The selected Mailer supplies the schedule from its policy; the initiating Mailer supplies its own policy's resource limits and owns execution, deadline and final observer. All invocations use unchanged bytes, Message-ID and envelope. Ordinary async backoff releases the worker and connection; retained batch/callback scopes intentionally keep their connection. See [mail-send retries](https://www.simplejavamail.org/mail-send-retries.html) for limits, properties, Spring/CLI options, history and application-owned durable jobs.

## Submit already-finalized EML exactly

Ordinary EML conversion is the right choice when you want an editable `Email`: Simple Java Mail parses its meaning and later builds a fresh MIME message. Use exact EML when the existing wire representation itself is authoritative—for example, an archived message or output already protected by DKIM, S/MIME, or OpenPGP/MIME.

```java
Email email = mail.emailBuilder()
    .startingFromExactEml(Path.of("ready-to-send.eml"))
    .withEnvelopeRecipients("actual-recipient@example.org")
    .withEnvelopeSender("bounces@example.org") // optional
    .buildEmail();

MailSubmissionReceipt receipt = mailer.sync().sendMail(email);
```

The result remains an ordinary `Email`, so all getters and all existing send methods still apply. Its body and header getters keep the original parsed view; sending, conversion, and rehearsal use the copied input bytes unchanged. Exact mode bypasses defaults, overrides, composed-content validation, embedded-image resolution, MIME rebuilding, and outgoing signing or encryption.

`getInspection().getSmime()` and `getInspection().getOpenPgp()` report captured incoming observations, and the named field/resource inspections describe their actual coverage. Unavailable or inconclusive inspection leaves unestablished facts unknown; precise facts that were established remain available. When constructing from original EML, missing optional modules do not by themselves prevent relay. This inspection neither opens a new editable content view nor changes the authoritative EML; use ordinary conversion when supplying receive keys or reading unwrapped content.

A Java snapshot still needs the classes and modules stored in its object graph when restored. Current source/protection observations are core-owned, while other parts of a whole Email graph or older snapshots can still require optional producer classes; broader snapshot portability remains separate work. Retain original EML for relay independently of that graph.

Exact mode also retains headers normally removed during submission—including `Bcc`, `Resent-Bcc`, and `Content-Length`—so supply an already safe outbound message and always provide the real SMTP-envelope recipients separately. Copying this `Email` through the normal builder intentionally returns to composed-email behavior.

Exact EML must be non-empty, parseable, use canonical CRLF line endings, and end in CRLF. A missing Message-ID remains missing. The bundled Angus adapter supports full-byte preservation; another transport adapter must opt in explicitly. See the [exact EML guide](https://www.simplejavamail.org/features.html#section-exact-eml) and the manually runnable [file submission demo](modules/simple-java-mail/src/test/java/demo/ExactEmlSendDemoApp.java).

## Diagnostics, conversion, and integrations

Use the [SJM Integration Toolbox](https://www.simplejavamail.org/integration-toolbox.html) when an application queue or Spring Integration flow already
owns the job. A worker can compose the email from the job or submit finalized EML with an explicit envelope. It returns the Mailer’s submission receipt
and preserves any send failure. The application decides when to acknowledge a job and how to handle redelivery.

If you already have a place to send an invoice, prepare it separately and use that place. The same preparer works with an open connection.

```java
MailJobPreparer<Invoice> invoices = mail.integration().preparer(billing::composeInvoice);
var send = grant.sendMail(invoices.prepare(invoice));
```

For saved messages, choose `preparerForEditableEml(...)` to edit the draft or `preparerForExactEml(...)` to restore finished bytes with an explicit envelope.
To archive a message before submission, [finalize the full rehearsal](https://www.simplejavamail.org/integration-toolbox.html#section-finalize-for-queue)
and archive the returned Email’s bytes. Its envelope keeps recipients in order, even when two occurrences of the same address have different notification settings.

If you store EML and delivery instructions separately, save `ready.getDeliveryEnvelope()` with the exact bytes. This keeps hidden recipients, mandatory delivery notifications and the choice to continue after a recipient rejection together. Restore both parts for the same attempt.

```java
Email ready = mail.integration().finalizeForQueue(mailer, email);
archive.save(jobId, mail.converter().fromEmail(ready).toEmlBytes(), ready.getDeliveryEnvelope());

MailJobPreparer<StoredMail> restore = mail.integration()
    .preparerForExactEml(StoredMail::eml, StoredMail::deliveryEnvelope);
```

For application traces and metrics, add the optional `open-telemetry-module` and configure:

```java
mailerBuilder.withTelemetryConfig(MailSendTelemetryConfig.builder()
    .withEnabled(true)
    .withIntegration(OtelAdapter.wrap(openTelemetry))
    .build());
```

Alternatively, set `simplejavamail.telemetry.enabled=true` to use the application-global instance for Mailers from the configured factory.
Supplying an integration and enabling telemetry are independent choices. Your application owns the SDK and exporters;
the library records logical sends and actual submission attempts without depending on observer delivery. Endpoint attributes are opt-in.
See [OpenTelemetry setup, privacy and illustrative output](https://www.simplejavamail.org/opentelemetry.html).

For received delivery notifications, use the ordinary MIME/EML converter and inspect `notificationEmail.getDeliveryStatusReport()`.
Its recipient reports expose checked status-code components, reported addresses with optional `Recipient` views, and diagnostics with optional
`SmtpServerResponse` views. Unknown formats remain readable without asking application code to split protocol strings.
It exposes correlation and recipient facts without turning the notification into an instruction to resend.
See [Reading delivery reports](https://www.simplejavamail.org/delivery-reports.html).

Choose a source and target with `mail.converter().fromEml(emlPath).toEmail()`, or request `toEmailBuilder()` when you want to edit it.
The same entry point covers Email, MimeMessage, EML and Outlook sources, with receive-side options and direct MIME/EML routes.
Existing static conversion methods remain available; see [conversion examples](https://www.simplejavamail.org/features.html#section-converting).

Inspect imperfect received mail through the same Email. Supported incoming decryption makes selected body/file content usable through
ordinary getters; an independent attached message remains one attachment with its own passive child view. Inspection explains the exact
selected value's source and protection, while retained originals and Problems explain available history and processing limitations:

```java
Email received = mail.converter().fromEml(emlBytes)
    .withSmimeDecryption(recipientKeys)
    .toEmail();
int documentIndex = findRequiredDocument(received.getAttachments()); // application choice
received.getInspection().getAttachment(documentIndex); // metadata without another read
received.getInspection().getOriginalMessage();      // complete retained EML/MSG input, or null
received.getInspection().getOriginalAttachment(documentIndex); // original of the selected file, or null
received.getSourceData().getHeaders();              // captured header occurrences and other source history
received.getProblems();                            // actual processing issues, with original input identity
```

Choose the document occurrence your application expects. To require a verified partner signature and content recovered from encryption,
initialize approved keys from application configuration and check that selected document:

```java
ApprovedSigners partner = ApprovedSigners.builder()
    .addSmimeCertificate(configuredPartnerCertificate)
    .build();
ProtectionRequirements requirements = ProtectionRequirements.builder()
    .requireVerifiedSignatureFrom(partner)
    .requireDecryptedContent()
    .build();
ProtectionCheck check = requirements.check(received.getInspection().getAttachment(documentIndex));
if (check.isSatisfied()) {
    processDocument(received.getAttachments().get(documentIndex).readAllBytes());
} else {
    holdForReview(check.getOutcome(), check.getReasons());
}
```

These are application decisions over already captured evidence. Parsing successfully, a claimed From address or decrypting content does
not approve a signer. Unavailable verification/coverage can be indeterminate; a signature covering one body alternative does not protect
native fallback HTML or an independent child by implication. See the [receiving security workflow](https://www.simplejavamail.org/security.html#section-inspecting-received-protection).

Family lists retain historical observations from this source and its directly opened attachment payloads; they exclude independent child
Email body layers. A file signature appearing there does not sign the parent's plain text. Check the exact consumed field or attachment
through its `ValueInspection` rather than treating a family list as a whole-message verdict.

`forwarding(received)` renders the current interpreted view. `forwardingOriginal(received)` attaches complete retained input in its actual
format and fails when no complete original is available. Replies/forwards automatically reusing confidential content require suitable
outgoing encryption by default. `ReplyOptions.allowUnencryptedContent()` / `ForwardOptions.allowUnencryptedContent()` deliberately permit
it on their corresponding reply/interpreted-forward draft; `mail.converter().fromEmail(draft).allowUnencryptedContent().toEmlBytes()` permits only that conversion and leaves the
draft's later send protected by the default rule. Neither permission disables configured encryption, and safe outer subjects remain safe.

Original forwarding also needs outgoing protection when a child's retained original was extracted from confidential parent content and
does not contain the parent's encryption. A child's body encryption can still leave ancestor-private outer headers exposed; signing alone
does not provide confidentiality. An intact root encrypted original remains protected by the envelope it actually carries. Generated carrier
names, descriptions and Content-IDs stay neutral when confidential, while inspection preserves the original resource's actual metadata.

Original RTF remains available when an Outlook body becomes HTML; an expected successful conversion does not itself create a Problem.
If a malformed Sender supplies the existing fallback for a missing From, its recovery Problem points to that received Sender header.
From and Reply-To using the same fallback share one observation; an unused Sender is left alone.
When an embedded Outlook message is converted to an EML attachment, recovered address problems also appear in the parent Email's
`getProblems()`, linked to the child's original source and identity.
Delivery-report interpretation warnings link to the affected source part through `problem.getSources()`; an ambiguous report can identify
multiple conflicting parts. Reading those references does not fetch the report content again.
If the selected delivery-report read fails after consuming a prefix, that prefix remains in source inspection with incomplete capture and
a Problem linked to the affected part. Completed report facts can still be inspected; cancellation retains its exception behavior.
Ordinary copies and later edits preserve captured sources and each problem's original Message-ID/reference. For EML bytes, text or
MimeMessage outputs, optional result terminals such as `toEmlBytesResult()` return diagnostics alongside the artifact. Source content is
not automatically included in outgoing mail. See [source inspection](https://www.simplejavamail.org/features.html#section-source-inspection).

Defaults/overrides completion retains the submitted draft's source history and unchanged selected associations. Replaced values have
caller-supplied/unknown incoming facts; templates cannot supply received proof or disclosure permission. Retained input verification
does not verify the newly rendered output.

Choose [Tactical Patterns](https://www.simplejavamail.org/email-workload-field-guide.html) for a focused sending problem, or
[Strategic Patterns](https://www.simplejavamail.org/strategic-patterns.html) for runnable applications integrating jobs, brokers, workflows,
customer-specific mail routes, enterprise dispatch, non-SMTP handoff and optional AWS deployments.
The [portable example sources](tools/integration-patterns/README.md) build SJM inside containers and send only to a local synthetic SMTP fixture.

Jakarta Mail provides the standard mail API, and Angus Mail provides its transport implementation. You can still supply a `Session`, access the generated `MimeMessage`, set raw Jakarta Mail properties, or provide the final send operation.

[Get started](https://www.simplejavamail.org/download.html) · [Capabilities](https://www.simplejavamail.org/features.html) · [Modules](https://www.simplejavamail.org/modules.html) · [Javadocs](https://javadoc.io/doc/org.simplejavamail/maven-master-project) · [10.0 migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html) · [Compare libraries](https://www.simplejavamail.org/feature-matrix.html)

## What the API handles

| Job | Support |
| --- | --- |
| [Messages and MIME](https://www.simplejavamail.org/features.html#section-basic-usage) | Plain text and HTML alternatives, embedded images, attachments, calendar content, headers, encodings, and the corresponding multipart structure. |
| [Shared message rules](https://www.simplejavamail.org/configuration.html#section-config-mailer) | Recipient builders, address validation, defaults, overrides, bounce addresses, receipts, and maximum message size. |
| [Security](https://www.simplejavamail.org/security.html) | TLS and SMTPS, server identity and certificate checks, fixed or refresh-aware OAuth2 tokens, header-injection protection, DKIM, and S/MIME. |
| [Delivery](https://www.simplejavamail.org/configuration.html#section-batch-and-clustering) | Synchronous and asynchronous sends, terminal mail-send observation, provider-neutral submission outcomes and partial failures, a scoped open connection, simple batches, connection pools, and independently configured SMTP clusters. |
| [Diagnostics](https://www.simplejavamail.org/debugging.html) | Connection tests, message validation and rehearsal, configuration inspection, Jakarta Mail debug routing, logging integrations, and SMTP submission receipts. |
| [Conversion and interoperability](https://www.simplejavamail.org/features.html#section-converting) | Conversion between `Email`, `MimeMessage`, and EML; exact finalized-EML submission; send-ready serialization; Outlook `.msg` conversion; and custom sending logic. |

## Jakarta Mail remains available

Simple Java Mail handles the higher-level work involved in outbound email while keeping Jakarta Mail within reach. When needed, you can:

- [build a mailer around your own `Session`](https://www.simplejavamail.org/features.html#section-custom-session);
- [add raw Jakarta Mail properties](https://www.simplejavamail.org/features.html#section-custom-properties);
- [access the effective `Session`](https://www.simplejavamail.org/features.html#section-session-access);
- convert an `Email` to a `MimeMessage` for inspection or integration;
- [provide the final sending implementation](https://www.simplejavamail.org/features.html#section-custom-mailer).

## Documentation by task

| If you want to... | Start here |
| --- | --- |
| Send the first message | [Get started](https://www.simplejavamail.org/download.html) |
| Build rich content and recipients | [Capabilities](https://www.simplejavamail.org/features.html) |
| Configure an application | [Configuration](https://www.simplejavamail.org/configuration.html) |
| Protect transport and message content | [Security](https://www.simplejavamail.org/security.html) |
| Test, inspect, or diagnose a send | [Diagnostics](https://www.simplejavamail.org/debugging.html) |
| Understand multipart structures | [MIME and interoperability](https://www.simplejavamail.org/rfc-compliant.html) |
| Choose an optional artifact | [Modules](https://www.simplejavamail.org/modules.html) |
| Compare Java mail libraries | [Comparison](https://www.simplejavamail.org/feature-matrix.html) |
| Upgrade existing code | [10.0 migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html) |
| Understand the replaceable provider boundary in 10.0.0 | [Provider integration guide](https://www.simplejavamail.org/modules.html#mail-transport-adapter-spi) |
| Ask a question or contribute | [Help and contribute](https://www.simplejavamail.org/contact.html) |

## Current release

This branch documents **10.0.0 (unreleased)**. Its artifacts are not yet published to Maven Central.

[10.0 migration guide](https://www.simplejavamail.org/migration-notes-10.0.0.html) · [Complete release history](RELEASE_HISTORY.md)

Read the migration guide before upgrading from an older release when source compatibility, defaults, security behavior, or configuration precedence matters to your application.

## Develop and contribute

To develop or maintain Simple Java Mail, start with the [contributor and maintainer guide](docs/CONTRIBUTING.md).

Simple Java Mail is open source under the Apache License 2.0. It was first published in 2009 and is maintained by Benny Bottema with contributions from its users and the surrounding open-source projects.

- Use the [issue tracker](https://github.com/bbottema/simple-java-mail/issues) for reproducible bugs and concrete feature ideas.
- Use [Help and contribute](https://www.simplejavamail.org/contact.html) to choose the right public channel or arrange private follow-up for a sensitive report.

## License

Simple Java Mail is licensed under the [Apache License 2.0](LICENSE).
