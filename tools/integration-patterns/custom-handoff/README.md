# Prepare with SJM, hand off anywhere

Normal Email/Mailer calls use SJM preparation, validation and S/MIME, then CustomMailer hands the prepared package to HTTPS. There is no SMTP server in this
stack. The receiving application can process/archive a communication without sending mail. This is transport independence, not another outbox tutorial.

## Start here

[Prepare the case-study sources](../README.md#prepare-the-case-study-sources) before building. The Docker image needs both the Java checkout and its website helpers.

From the matching SJM checkout root, run Docker's Linux containers. This starts HTTPS, not SMTP; no real account or host Java installation is involved.

```text
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml up --build -d --wait
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml run --rm scenario
```

## Follow one job

Start with [`HandoffApplication.submit`](src/main/java/org/simplejavamail/examples/handoff/HandoffApplication.java), where an ordinary Email/Mailer call reaches `HandoffTransport.sendMessage`. Follow that callback into [`HandoffPackage`](src/main/java/org/simplejavamail/examples/handoff/HandoffPackage.java) and then [`HandoffReceiver`](src/main/java/org/simplejavamail/examples/handoff/HandoffReceiver.java). The package keeps MIME bytes and envelope recipients separate; the receiver verifies/decrypts before storage. Only then look at the HTTPS or RabbitMQ plumbing. That order makes clear which work SJM still does when SMTP is absent.

Inspect the application evidence at [localhost:8787/jobs](http://localhost:8787/jobs). The scenario also queries the receiver inside Docker, so no host HTTP client is needed.

`HANDED_OFF` means the callback succeeded. If you enable logging-only mode, a successful run reports `LOGGING_ONLY` because no callback ran. Keep `HELD` packages for review, especially when the receiver may have stored the package before the acknowledgement was lost.

## Try a lost confirmation

The HTTPS scenario deliberately stores a package and loses its confirmation. Expect a held application job even though the receiver retained the package. A successful callback reports `UNKNOWN` **SMTP** acceptance because no SMTP service was involved; it does not mean the HTTPS request failed.

For the independently consuming RabbitMQ variation, add `-f tools/integration-patterns/custom-handoff/rabbitmq.yaml` to all commands. Publication confirms
broker acceptance, not consumer processing. HTTPS verification uses the image's synthetic development CA, without changing host trust or disabling checks.
Invalid consumer packages are rejected into `prepared-mail.dead`, not discarded or endlessly redelivered. The broker scenario injects one and checks retention.

To switch from a finished HTTPS run:

```text
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml down --volumes --remove-orphans
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml -f tools/integration-patterns/custom-handoff/rabbitmq.yaml up --build -d --wait
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml -f tools/integration-patterns/custom-handoff/rabbitmq.yaml run --rm scenario
```

Look at the order inside `sendMessage`. First, [`integration.resolveDeliveryEnvelope(email, message)`](https://www.simplejavamail.org/integration-toolbox.html#section-custom-handoff) finds every destination, including the archive. Then the demo writes the invoice without the outer Bcc header. Reading only the exported invoice would miss the private copy.

The application package contains MIME bytes, sender, ordered envelope recipients, a checksum and an application idempotency key. Hidden recipients are
separate from visible MIME; no Email/Mailer/SDK/private-key object is serialized. The sender retains its prepared package so restart need not regenerate it.
The composed-message example omits the outer Bcc header at serialization, like SMTP, without rebuilding its protected body. An exact-EML integration
must instead preserve its authoritative representation and establish a compatible hidden-envelope contract.
The receiving application verifies/decrypts the synthetic protected message and writes encrypted storage before confirming acceptance.

The receiver checks its required plain-text body through `ProtectionRequirements`, with full verified signature coverage from the explicitly
approved local signing key, decryption and its deliberate all-signatures requirement. The synthetic certificate is application configuration;
availability of the receive key or a claimed From address cannot approve a sender. That selected-body rule does not assert coverage of every
unselected field. See the [protected-partners receiving workflow](../protected-partners/README.md) for one exact attachment decision.

The scenario checks duplicate input and hidden-envelope recipients. HTTPS additionally rejects a package and loses confirmation after successful storage.
Neither is silently retried. SJM's successful callback receipt still has UNKNOWN SMTP acceptance; a failed callback may have no receipt. Gateway storage,
broker publication, consumer processing, SMTP acceptance and delivery are different facts.

This particular gateway has no DSN/REQUIRETLS/recipient-rejection contract and rejects those explicit options. Other callbacks must map or reject them too.
Filesystem storage and SFTP can implement the same seam, but are documentation alternatives, not extra runnable implementations here.

Development tokens/keys/certificates, local files and gateway schema are not production trust, storage durability across disk failure or a general SJM SPI.
Canonical code is in this module; the shared fixture contains the executable scenario. No host Java/Maven, real credentials or paid service is needed.

## Stop the receiver

The HTTPS receiver allows one second for responses when it stops accepting connections. A handler can still be saving a package after the client disconnects. `HandoffReceiver.close()` waits for that work to finish. Interrupting the caller during the grace period or the handler wait leaves the write running. The caller gets its interrupt signal back after the wait.

A stuck write can delay shutdown. If the process is forced to stop, inspect the stored package and its ID before deciding whether to repeat the handoff. A missing reply alone cannot settle that decision.

For the ordinary HTTPS stack:

```text
docker compose -f tools/integration-patterns/custom-handoff/compose.yaml down --volumes --remove-orphans
```

Keep the RabbitMQ variation file on cleanup if you used it. [The shared notes](../README.md) explain fresh runs, image caching and development certificates.
