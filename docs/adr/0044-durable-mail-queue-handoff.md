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

### Separate preparation from sending when the application owns the send path

A dispatcher can already hold a [place on a Mailer](0045-capacity-signals-for-pull-based-dispatch.md) or have an open SMTP connection. Calling a synchronous worker would bypass the place or open another connection. Share the job-to-Email step with the worker. A preparer runs on its caller's thread, builds one `Email` and returns it to the application. The existing sender, grant or reservation owns admission and submission.

The application can therefore reuse one preparation rule for ordinary, asynchronous and scoped sends. Adding an asynchronous worker for every input would duplicate these choices and still leave a dispatcher needing a way to inspect the email first. Preparation failures remain distinct from send failures. An unsuccessful preparation consumes no grant and produces no submission receipt.

When the application must approve the actual content before saving the job, it can [finalize a full rehearsal](0046-finalizing-mail-for-queued-submission.md). The resulting exact Email also works with the existing worker for Email payloads.

### Keep delivery instructions with a custom handoff

The prepared message alone can leave out a required archive copy or show addresses that a delivery override replaced. A `CustomMailer` can ask `mail.integration().resolveDeliveryEnvelope(email, message)` for the delivery instructions from that same invocation. Use the same address resolution as SMTP submission and the same envelope value as a [finalized rehearsal](0046-finalizing-mail-for-queued-submission.md). Reading this information must not recompose, serialize, protect or submit the message.

The application maps or rejects delivery options before handing off the package. It protects confidential addresses, preserves exact bytes and decides what its gateway's acknowledgement means. Neither a nested mail operation's receipt nor a successful HTTP response establishes SMTP acceptance for this send.

### The worker reports the SMTP outcome

A successful call returns the `MailSubmissionReceipt` produced by the Mailer. If composing the `Email` fails, the caller can identify that the Mailer was never invoked. If the send fails, the worker propagates the original failure with any receipt it carries. Preserve the evidence available from this submission, including a receipt reporting acceptance even if cleanup failed. [Submission outcomes](0011-transport-neutral-submission-outcomes.md)

For example, suppose the relay accepts the invoice for the buyer, temporarily refuses the warehouse address, and confirms the transfer for the buyer. With partial sending enabled, the operation fails overall. Its receipt can still identify the buyer as accepted and the warehouse as a retry candidate. If the final reply is lost, the workflow can instead see uncertain acceptance and the risk of a duplicate. Keeping these facts accessible on the framework’s error path lets the application decide which items to retry or hold.

An application can register Billing and Orders on the same Mailer and retire either one independently. [Closing a registration](0045-capacity-signals-for-pull-based-dispatch.md#closing-one-listener-registration) prevents another invocation from entering. An already running handler can still claim a job. Once retirement completes, those handlers have finished and the registration holds no unused place. A send that already used its grant can still be in flight. [Execution ownership](0047-predictable-mail-execution.md#9-make-completed-retirement-meaningful) distinguishes all three lifetimes.

When stopping the whole dispatcher, first retire its registrations, then drain the Mailer. Keep storage workers and the database available until the last admitted send has handed off its result and the application has finished the writes. If the storage executor rejects an update, leave the claim for reconciliation.

The application uses that evidence to decide whether to acknowledge, retry or hold a job for investigation. For example, if SMTP accepted the invoice and the worker died before saving the receipt, redelivery alone cannot establish that another send is safe. An SJM retry within a logical send uses the already prepared message. Queue redelivery is a new application decision. [Mail-send retries](0030-safe-bounded-mail-send-retries.md)

### Recording an individual asynchronous send

When a dispatcher submits an email through a grant, reservation or ordinary async call, its [individual send handle](0012-terminal-send-observation.md#an-individual-asynchronous-send-owns-its-outcome-accepted-14-december-2026) can carry the result back to the claimed job. The application can attach a storage continuation with the job's identity already in scope. This also covers a failed attempt that still has an acceptance receipt. Use `isSuccessfulAndFullyAccepted()` when both facts are required to mark a job submitted.

After observation ID assignment the job owner can use `getOutcome()` alone, even if a diagnostic step could not be collected. If ID generation failed, the continuation instead sees the startup error. The application can hold the claim for review. A missing timing or history says nothing about whether SMTP accepted the message.

The application decides who still owns a claim. For example, a database can require the current claim token and unfinished state on each update. A storage executor can reject a task on the sending thread. Keep the claim protected for reconciliation and keep blocking recovery work off that thread. No queue acknowledgement, automatic release or replay follows from the send result alone.

An application that returns work on `QUEUE_FULL` should compare that value with `outcome.getAdmissionRejectionReason()`. It identifies a refusal of the current submission before it could start. A nested call can fail because a different queue filled up, even after this email reached SMTP. A missing reason gives no evidence about acceptance.

Pass that same claim through preparation and result handling, whether a callback or a scheduler supplies the admission place. A job may have several archived attempts. Store the submitted attempt’s identity in the guarded settlement write so the application can retrieve the matching content even if the optional observer never runs. A repeated enqueue can wake an existing eligible job after a lost commit acknowledgement. It cannot authorize resetting an unfinished send.

Use the JDK's completion stages for the storage operation and its error handling. An application can monitor that continuation separately, drain it at shutdown and reconcile any unrecorded attempt. A failed write after SMTP acceptance provides no justification for sending again. Adding a second family of failure handlers would duplicate the stage API and leave the same durable decisions with the application.

### Spring adapts the same worker

Keep Spring messaging types in the Spring integration module. Its endpoint passes the configured payload to the plain Java worker. A successful reply carries the receipt. When Spring wraps a failure, the flow must still be able to reach the original worker failure and its receipt. A custom service activator can already call SJM this way. The packaged endpoint makes that mapping available as a supported integration. The Spring application chooses the channel, message store and transaction boundaries. [SJM’s Spring integration](0005-spring-integration-and-boot-compatibility.md) · [Spring Integration service activators](https://docs.spring.io/spring-integration/reference/service-activator.html)

## Alternatives considered

- **Document each queue integration as a recipe.** A Java worker can call `mailer.sync().sendMail(composer.apply(job))` and receive the existing receipt or exception directly. That can be all a team needs. A packaged adapter earns its place when it also carries a finalized message and its separate envelope correctly or makes recipient and retry evidence accessible through the framework’s native success and error paths.
- **Provide only a Spring `JavaMailSender` adapter.** This would help applications already written to that interface. Its `void` send method has no return value through which to pass the SJM receipt. A reply-producing endpoint gives the flow direct access to that receipt, and the shared worker can also run outside Spring.
- **Publish an SJM job format or add a template engine.** Existing Java and EML representations cover composed mail. For deferred composition the application already knows which business inputs and template revisions it can reproduce. A typed function lets it use that knowledge directly.
- **Have SJM manage the queue through final delivery.** The library cannot atomically commit the application’s order, an SMTP server’s acceptance and the job’s settlement. Keeping these responsibilities with their owners preserves the evidence the application needs when any one of them fails.

## Consequences

The same worker can serve a Java queue consumer and a Spring messaging flow. The application can change its queue or persistence technology while keeping its composition and send logic. It must still choose what survives a restart and how to reconcile a send whose outcome it could not record. A queue acknowledgement, SMTP acceptance and delivery to the mailbox remain separate events.

Preserve the application’s job identifier through the Spring reply so the application can associate the submission receipt with the work it queued. The plain Java worker returns the same receipt from the configured Mailer.

The [Integration Toolbox guide](https://www.simplejavamail.org/integration-toolbox.html) explains how to configure the worker and handle its result. The [signed-invoice comparison](../research/simple-java-mail-world-class-smtp-research.md#a-web-process-exits-before-smtp-starts) shows what the workflow can submit and what it receives back.
