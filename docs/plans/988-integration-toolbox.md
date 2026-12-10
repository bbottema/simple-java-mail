# #988 Integration Toolbox implementation plan

The [tracking issue](https://github.com/bbottema/simple-java-mail/issues/988) and [ADR 0044](../adr/0044-durable-mail-queue-handoff.md) define the planned outbound mail hand-off. The application owns the queue and its business decisions. The Toolbox supplies the mail-specific work using the application’s configured Mailer.

## Implement the hand-off

1. Provide the plain Java worker for application jobs with a caller-supplied composer, composed `Email`, editable EML and finalized EML with an explicit envelope. Give editable and exact EML separate named helpers. Return the submission receipt on success and preserve the original failure and any captured receipt.
2. Provide the optional producer gateway for composed `Email`. Pass through the application’s save function’s return value, acknowledgement stage, or exception, and support saves that return `void`.
3. Add a Spring messaging endpoint that delegates to the same worker. Expose the receipt and original failure through the flow’s reply and error paths.
4. Verify a persisted job reaches a worker after the producer exits. Check that the signed-invoice example preserves the supplied bytes and includes the hidden archive mailbox in the SMTP envelope. Exercise partial and uncertain acceptance and show what result reaches the application.

## Document the Integration Toolbox

1. Publish a dedicated **SJM Integration Toolbox** guide at `/integration-toolbox.html`. Show the outbound flow from the application’s queue to SMTP in plain Java and Spring. Cover the optional producer gateway, the worker’s four inputs, the two EML helpers, and how the application receives the receipt or failure. Explain who saves and claims the job, when the queue acknowledges it, and how those events relate to SMTP acceptance and final delivery.
2. Link the guide from the Spring and sending documentation. Use the existing transaction outbox Strategic Pattern to show how the pieces fit together in a runnable application.
3. In **So, let’s discuss Simple Java Mail 10**, change the **SJM Integration Toolbox** link in **How far should SJM go?** from [#988](https://github.com/bbottema/simple-java-mail/issues/988) to `/integration-toolbox.html` in the same website change that adds the guide.
4. Build the website and verify the guide and the rendered Journal link resolve. Check the guide’s cross-links and example code against the implementation.

## API ownership and verification

- The configured factory’s `integration()` method returns `MailIntegration`. Keep the integration, worker, producer and pre-submission preparation failure contracts in `core-module`; keep their assembly and execution in the main module. Verify continuing calls with the core-only consumer and the existing module-path fixture. ADRs 0031 and 0044 govern the module split.
- A worker runs on its caller’s thread. It obtains an `Email` through the caller’s composer, configured converter or exact builder, then invokes `Mailer.sync().sendMail(...)` once. The existing Mailer still owns validation, transport, receipts and closing. A `MailJobPreparationException` identifies failure while obtaining the `Email` before calling the Mailer. Send-path exceptions and receipts pass through intact (ADRs 0011 and 0044).
- An exact EML job supplies a required envelope callback that uses `ExactEmailBuilder` to set the recipients and any sender or delivery options. The existing builder requires at least one recipient and keeps the original bytes authoritative (ADR 0013). Test the bytes at a loopback relay, the hidden recipient, and rejection before submission if recipients are missing.
- Keep Spring Integration in `spring-module` as a provided dependency for the explicitly wired endpoint. Exercise Spring replies and errors with the real messaging infrastructure and run the existing context/classpath isolation checks without Spring Integration. No new configuration keys, Email fields, CLI commands or Spring Boot properties are involved.
- Compare the stock connector, direct Mailer call and Toolbox wiring with the signed invoice workflow. Exercise durable hand-off across separate producer and worker processes, partial acceptance, a lost final reply, and the transaction outbox’s recovery guard. Build and verify the linked guide after the runnable examples are in place.
- In Staple & Sons, RelayDesk and Polar Meridian, show where the worker fits when the application schedules and claims jobs. Their dispatchers use asynchronous admission and completion to control their workloads, so the case-study code still uses the asynchronous Mailer API. The transaction outbox introduces the worker at its existing synchronous send call. Its shared `MailWork` is used by the runnable outbox, broker and workflow patterns. Regenerate the shared examples download after updating it.
- The send concurrency catalogue begins at Mailer admission. The Toolbox runs before that call and adds no executor, connection ownership or lifecycle. Existing Mailer admission, send and observer diagrams still describe that path.

## Signed invoice comparison

| Sending path | What the application wires | What it can use after the send |
| --- | --- | --- |
| Spring Integration’s outbound mail adapter | A `MailSender` and a Spring mail message. The sender’s `void` contract gives the adapter no receipt to pass to an output channel. Preserved EML bytes and a separate SMTP envelope need an application-specific sender. | Spring’s ordinary completion or exception and any details the sender supplied. |
| Direct SJM call in a Java consumer or a Spring service activator | Read the job’s bytes and addresses, construct `startingFromExactEml(...)` with its envelope, then call `mailer.sync().sendMail(...)`. | SJM’s existing receipt or the original failure carrying submission evidence. Spring can publish the result of a service activator. |
| Integration Toolbox | Bind the bytes and explicit envelope to `exactEmlWorker(...)` once. A consumer passes each claimed job to that worker. Spring delegates through `SpringMailJobEndpoint`. | The same receipt or failure. Spring can carry success through its reply channel and the captured evidence through its error path. |

The queue, job storage and redelivery policy belong to the application in these examples. The direct Mailer call and the Toolbox use the same exact EML path. [Spring outbound mail adapter](https://docs.spring.io/spring-integration/reference/mail.html#configuring-outbound-channel-adapters) · [Spring service activators](https://docs.spring.io/spring-integration/reference/service-activator.html) · [Exact EML](../adr/0013-exact-eml-submission.md)

In the loopback comparison, a producer saved signed EML and both delivery addresses in a file-backed Spring Integration JDBC queue and exited. A separate worker read the saved job. The stock Spring handler preserved the bytes for this fixture and submitted only the address in the MIME headers. The direct SJM call and the Spring Toolbox endpoint each submitted the same signed bytes to both addresses and returned an acceptance receipt. The endpoint also retained the application’s job ID in the reply headers.
