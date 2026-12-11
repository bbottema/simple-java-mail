# ADR 0044: Separate durable queue hand-off from SMTP submission

- Status: Accepted. The architectural choices were agreed on 2026-12-09.
- Target: 10.0.0
- Implementation: Accepted for the 10.0.0 release.
- Tracking: [#988](https://github.com/bbottema/simple-java-mail/issues/988)

## Context

A shop can save an order and a request for a confirmation email in one database transaction. A worker can pick up that request after the shop has restarted. Two events matter to the shop. Its queue can accept the job now, and an SMTP server can accept the email later. The worker can even crash between SMTP acceptance and recording the result.

Applications already use queues, outboxes and job runners with their own transaction and recovery rules. The part they can share is how to turn a claimed job into an `Email`, send it and obtain the evidence needed to settle the job. The existing [transaction outbox example](../../tools/integration-patterns/transaction-outbox/README.md) illustrates the boundary.

Consider the same boundary on the receiving side. An archive may want the original EML alongside its extracted attachments. If two attachments share a filename, SJM can associate a problem reading a signature with the particular attachment that caused it. The archive chooses what to store and index. These existing import capabilities illustrate what mail expertise can contribute to a data pipeline. This decision applies that principle to outbound queued mail. [Source inspection and original content](0041-email-source-inspection-and-problems.md)

Two established integrations let callers choose when to compose mail. Symfony can pass a mail message to Messenger and defer rendering until the worker sends it. Rails can enqueue the mailer action and its arguments through Active Job. Both approaches are useful when the producer and worker run in different processes. [Symfony Mailer and Messenger](https://symfony.com/doc/current/mailer.html#sending-messages-async) · [Rails Action Mailer](https://api.rubyonrails.org/classes/ActionMailer/MessageDelivery.html#method-i-deliver_later)

A workflow may need only confirmation that its notification step ran. Camunda’s outbound email connector documents a successful SMTP send with `sent`, `subject` and `messageId`. Apache NiFi’s `PutEmail` processor routes a FlowFile to `success` or `failure`. Spring’s `JavaMailSender.send` returns `void`, and its `MailSendException` can expose the exceptions behind failed messages. A shop sending signed invoices has reason to examine both the message and envelope an adapter can submit and the evidence it makes available when something goes wrong. [Camunda SMTP response](https://docs.camunda.io/docs/components/connectors/out-of-the-box-connectors/email-outbound/#send-email) · [NiFi PutEmail relationships](https://nifi.apache.org/components/org.apache.nifi.processors.standard.PutEmail/) · [Spring mail sender](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/mail/javamail/JavaMailSender.html) · [Spring mail exception](https://docs.spring.io/spring-framework/docs/current/javadoc-api/org/springframework/mail/MailSendException.html)

## Decision

### SJM supplies the mail step in an application-owned workflow

Provide a plain Java worker that maps a claimed job to an `Email` and calls the configured `Mailer`. SJM owns the mail-specific part of this data integration. Its adapter preserves the caller’s choice of content and delivery envelope on the way in, and exposes the available submission evidence on the way out. Even a routine invoice can require the adapter to submit signed bytes exactly as supplied and include an archive recipient whose address is absent from the message headers.

The application owns process orchestration and business rules. It decides which job runs next and whether a mail problem should hold up a customer’s order. The application or its queue handles storage, claims, acknowledgements, redelivery and crash recovery. If it needs to correlate the enqueue acknowledgement with a later send result, it chooses the job ID.

For producers handing off an already composed `Email`, offer an optional Messaging Gateway bound to the application’s enqueue function. Producers that share a way of packaging mail can configure it once. A queue that already accepts their `Email` can also be called directly. The gateway passes the enqueue function’s result or exception straight back. A database insert can return a job ID or `void`, and a publisher can return its own acknowledgement stage. The queue defines what that acknowledgement means. A save can return a job ID while the transaction is still open. In that case the job becomes durable when the transaction commits.

### The worker’s input determines when the content becomes final

| What the application queues | What the worker does |
| --- | --- |
| An application job, such as an order ID and agreed revision | Calls an application-supplied, typed job-to-`Email` function before invoking the Mailer. The application supplies the renderer, data, locale and template version. |
| A composed `Email` | Restores the existing Java representation in a compatible worker. The body is already composed. The selected Mailer still applies its ordinary preparation, including configured templates and signing. |
| Editable EML | Uses a named helper to import the message for composition. The worker can add a localized footer and then submit the edited `Email`. |
| Finalized EML and its delivery envelope | Uses a separate named helper that requires both inputs. It submits the supplied message bytes exactly, using the explicit envelope recipients and any supplied envelope sender or delivery options. |

Choose the EML helper when wiring the worker. If one queue carries both kinds, the application can select the helper from its own job type for each item. For example, a signed invoice may show only the customer in `To` while its envelope also includes an archive mailbox. Inferring recipients from the headers would lose the archive copy. Adding a `Bcc` header would change the finalized bytes and could reveal the archive address. The exact helper follows the existing [exact EML contract](0013-exact-eml-submission.md).

The application chooses what it can persist and exchange with its workers. Java serialization is useful between compatible Java deployments. EML carries portable message content, and the application can store any envelope and job metadata alongside it. An application can queue versioned inputs and keep signing keys and template resolution in its worker.

### The worker reports the SMTP outcome

A successful call returns the `MailSubmissionReceipt` produced by the Mailer. If composing the `Email` fails, the caller can identify that the Mailer was never invoked. If the send fails, the worker propagates the original failure with any receipt it carries. Preserve the evidence available from this submission, including a receipt reporting acceptance even if cleanup failed. [Submission outcomes](0011-transport-neutral-submission-outcomes.md)

For example, suppose the relay accepts the invoice for the buyer, temporarily refuses the warehouse address, and confirms the transfer for the buyer. With partial sending enabled, the operation fails overall. Its receipt can still identify the buyer as accepted and the warehouse as a retry candidate. If the final reply is lost, the workflow can instead see uncertain acceptance and the risk of a duplicate. Keeping these facts accessible on the framework’s error path lets the application decide which items to retry or hold.

The application uses that evidence to decide whether to acknowledge, retry or hold a job for investigation. For example, if SMTP accepted the invoice and the worker died before saving the receipt, redelivery alone cannot establish that another send is safe. An SJM retry within a logical send uses the already prepared message. Queue redelivery is a new application decision. [Mail-send retries](0030-safe-bounded-mail-send-retries.md)

### Spring adapts the same worker

Keep Spring messaging types in the Spring integration module. Its endpoint passes the configured payload to the plain Java worker. A successful reply carries the receipt. When Spring wraps a failure, the flow must still be able to reach the original worker failure and its receipt. A custom service activator can already call SJM this way. The packaged endpoint makes that mapping available as a supported integration. The Spring application chooses the channel, message store and transaction boundaries. [SJM’s Spring integration](0005-spring-integration-and-boot-compatibility.md) · [Spring Integration service activators](https://docs.spring.io/spring-integration/reference/service-activator.html)

## Alternatives considered

- **Document each queue integration as a recipe.** A Java worker can call `mailer.sync().sendMail(composer.apply(job))` and receive the existing receipt or exception directly. That can be all a team needs. A packaged adapter earns its place when it also carries a finalized message and its separate envelope correctly or makes recipient and retry evidence accessible through the framework’s native success and error paths.
- **Provide only a Spring `JavaMailSender` adapter.** This would help applications already written to that interface. Its `void` send method has no return value through which to pass the SJM receipt. A reply-producing endpoint gives the flow direct access to that receipt, and the shared worker can also run outside Spring.
- **Publish an SJM job format or add a template engine.** Existing Java and EML representations cover composed mail. For deferred composition the application already knows which business inputs and template revisions it can reproduce. A typed function lets it use that knowledge directly.
- **Have SJM manage the queue through final delivery.** The library cannot atomically commit the application’s order, an SMTP server’s acceptance and the job’s settlement. Keeping these responsibilities with their owners preserves the evidence the application needs when any one of them fails.

## Consequences

The same worker can serve a Java queue consumer and a Spring messaging flow. The application can change its queue or persistence technology while keeping its composition and send logic. It must still choose what survives a restart and how to reconcile a send whose outcome it could not record. A queue acknowledgement, SMTP acceptance and delivery to the mailbox remain separate events.

Compare the stock connector, a direct call to SJM and the proposed adapter on the same signed invoice. Start with a successful send. Check what the developer must wire and whether the relay receives the original message bytes with both the buyer and the hidden archive mailbox in the envelope. Then exercise a partial send and a lost final reply to see which facts the workflow can act on.

A supported integration earns the durable hand-off point when an application can configure it to persist a job and let a worker consume it after the producer exits. Demonstrate that route across a restart, as the comparison expects for Symfony and Rails. How well the adapter preserves the resulting SMTP evidence is a separate question, answered by the invoice example. [Comparison rubric](../research/simple-java-mail-world-class-smtp-research.md#reading-the-comparison)
