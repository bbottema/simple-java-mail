# ADR 0012: Observe terminal email attempts without exposing transport lifecycle

- Status: Accepted; retrospective record of implemented behavior
- Decision recorded: 2026-09-16; not the original introduction date
- Applies to: Unreleased 10.0.0, including executor-backed observer dispatch and cancellation
- Implementation baseline: `codex/10.0.0` at `a4eda9e6`
- Related decision: [ADR 0011: Submission outcomes](0011-transport-neutral-submission-outcomes.md)

## Context

Applications need one place to measure send latency and record submission outcomes across blocking, asynchronous, batch and open-connection calls. Wrapping every call and future repeats that work. Exposing provider `TransportListener`s appears attractive, but a clustered Mailer can send through another Session and Transport. Aggregating provider listeners would expose pooling and connection ownership as public observability guarantees.

The whole library attempt is also broader than SMTP submission. Governance, validation, executor admission or cancellation may fail before a transport is acquired. A receipt alone cannot explain those failures.

## Handler factory time belongs to the attempt (accepted 2 November 2026)

Factory placement before preparation/admission stays unchanged. Carry the existing entry instant and monotonic origin across factory execution, including failure, so diagnostics, live progress and logical spans describe the same attempt. ADRs 0026/0034 own reporting details; #800 tracks this unreleased follow-up.

## Decision

[ADR 0032](0032-live-mail-send-progress.md) names this terminal API `MailSendResultObserver` and adds an independent, lossy live-progress observer.
Both share an observation UUID for one logical email send, including failover and retries. Old serialized outcomes have no UUID.
Progress dispatch neither delays terminal publication nor participates in its ordering; a result can precede stale queued progress.

Register one `MailSendResultObserver` on a Mailer and report one terminal `MailSendOutcome` per reached individual email attempt. Reuse the optional `MailSubmissionReceipt` for SMTP facts and preserve the exact caller-facing failure for unsuccessful attempts. Do not invent a competing submission-result hierarchy.

Accepted common failure contract, 20 October 2026: library-owned operational failures share core `MailException`, with typed kind and optional
submission facts on that root. Normalize at the producing boundary, rather than wrapping again while building the outcome. Caller, unwrapped
async completion and terminal observer receive the same exception instance. Application handler/ID factories, iterators and other extension
callbacks retain their documented propagation or isolation, including original exception identity; a broad catch does not convert application
bugs into library-owned operational failures. [ADR 0011](0011-transport-neutral-submission-outcomes.md#common-failure-and-explicit-acceptance-contracts-accepted-20-october-2026)
owns receipt facts and the explicit any/full acceptance predicates.

An outcome contains initial and effective Message-IDs, request/ready/start/completion timestamps, configured logging-only mode and whole-attempt success/failure. Preparation and scheduling failures have no receipt; unstarted work has no start timestamp. `isSuccessful()` describes completion of the configured operation, not final delivery or even observed SMTP acceptance.

Snapshot the initial Message-ID before invoking an application ID generator or handler factory. Another send using the same Email can write back a generated ID while these callbacks run. The effective ID belongs to the current destination. Clear it when leaving A, before selecting B can block or fail. If selection times out on B's full pool or B fails validation, progress and the outcome report an absent effective ID. A retry of the same prepared message keeps its ID.

The accepted 20 October [outgoing result absence policy](0009-nullability-and-cli-optionality.md#outgoing-operation-result-absence-policy-accepted-20-october-2026)
returns nullable ready/start timestamps directly. Required request/completion timestamps remain non-null; whole receipt, diagnostics and failure sections
remain Optional. This return-shape correction does not change when an attempt reaches readiness, execution or completion, and preserves serialized fields.

Keep the public result event small and terminal. Do not expose the Email, rendered content, Transport, lease, pool, proxy or executor. Do not turn this result callback into a phase-event stream; ADR 0032 defines a separate best-effort progress view without promising every transition. Timestamps permit latency analysis. Message-IDs are correlation hints, not unique attempt identifiers: repeated or concurrent sends can use the same Email/Message-ID, and exact EML may omit one. The observation UUID identifies the logical invocation, while applications own stronger business correlation.

## Recorded rationale and evidence

- [#216's clustering discussion](https://github.com/bbottema/simple-java-mail/issues/216#issuecomment-546699035), 2019, identifies the original difficulty: the invoking Mailer does not necessarily determine which Session and Transport send the message. This is the historical reason provider-listener exposure is an architectural concern.
- [#712](https://github.com/bbottema/simple-java-mail/issues/712) explicitly bounds the feature to terminal per-email outcomes, reuses #710's result model, excludes content and resource lifecycle, and rejects core Micrometer/OpenTelemetry dependencies. It records cleanup-before-notification and observer-failure isolation as requirements.
- [Commit `3ba8a37c`](https://github.com/bbottema/simple-java-mail/commit/3ba8a37cabee6cf507a5c6450c2e66ddf10e3acf), 2026-08-27, introduces the observer. The [implementation comment](https://github.com/bbottema/simple-java-mail/issues/712#issuecomment-5434325577) confirms reached-email scope, receipt reuse and exact caller-facing failure.
- [Commit `9b4d1118`](https://github.com/bbottema/simple-java-mail/commit/9b4d1118b589926baff592d2d1c3d77d2ba6e050), 2026-09-11, integrates deadlines and observer dispatch while explicitly retaining cleanup-before-outcome ordering. [#726's implementation comment](https://github.com/bbottema/simple-java-mail/issues/726#issuecomment-5636193851) records the application-executor overload and cancellation-as-request boundary.

The initial #712 proposal describes inline callbacks. The later executor option is an implemented extension, not evidence that the original issue guaranteed asynchronous delivery. The precise mechanics below are verified in [MailSendAttempt](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAttempt.java), [MailSendObserverNotifier](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendObserverNotifier.java), [MailSendOutcome](../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/MailSendOutcome.java) and [MailSendControl](../../modules/core-module/src/main/java/org/simplejavamail/internal/util/concurrent/MailSendControl.java).

## Ordering and failure isolation

Ordinary pooled sends notify after their lease has been released or invalidated. This allows an observer to start another send even with pool size one. Simple batches and open-connection scopes deliberately retain a shared transport, so each reached email is observed while that scope remains open; a per-email event does not mean the entire scope has closed. Untouched entries in a rejected or failed lazy batch produce no outcomes.

By default, callbacks run inline before the synchronous return or asynchronous completion. Under [#755](https://github.com/bbottema/simple-java-mail/issues/755), async destination selection, template application and validation run inside executor execution. `readyAt` means ready for admission; `startedAt` precedes destination preparation. Executor rejection produces a ready but unstarted outcome. Direct/caller-runs executors retain their own physical-thread behavior. Different sends may notify concurrently, with no global ordering guarantee.

The executor-taking overload attempts handoff before send completion without awaiting callback completion. The application owns that executor. Rejection is logged as undelivered, with no retry or inline fallback. Direct, caller-runs, blocking and silent-discard executor policies retain their actual behavior. Replacing the observer replaces its executor registration too; the single-argument overload restores inline dispatch.

`MailSendAttempt` guards terminal construction with an atomic once-only boundary and captures completion before notification. This ensures a single terminal publication attempt; it does not turn an arbitrary application executor into a reliable event queue. Callback `RuntimeException`s are logged and ignored. They cannot change the send result, trigger retries or alter cleanup. The contract does not claim isolation from every possible JVM `Error`.

Observation does not arbitrate SMTP truth. Cancellation and timeout exceptions can carry the same receipt as the underlying submission failure. First-failure classification is frozen before cleanup, so a later stop cannot replace an already observed send failure. An observed acceptance is not recalled by cancellation. Observer handoff/inline work is paused out of the send deadline, including between simple-batch emails; explicit cancellation remains effective. The stop-signal thread does not run observers or complete futures.

### An individual asynchronous send owns its outcome (accepted 14 December 2026)

A dispatcher that has claimed a reply needs to record the outcome against that job. The observer's executor can reject the notification, and a Message-ID can be absent or shared. The individual send handle already identifies the operation. Give it a detached view of the same terminal facts through `MailSubmission.getOutcome()`. This applies to ordinary asynchronous sends, direct reservations and [callback grants](0045-capacity-signals-for-pull-based-dispatch.md).

Both views follow one completion after cleanup and the existing observer ordering. `getCompletion()` retains the receipt on success and the original exception on failure. `getOutcome()` completes normally with a `MailSendOutcome` for every attempted send, including rejection, cancellation, partial acceptance or failed cleanup. A result observer receives the same snapshot. An offloaded notification can arrive later or be rejected. Cancelling or timing out a detached view affects only that view. The existing `requestCancellation()` operation owns cancellation.

Under [ADR 0047](0047-predictable-mail-execution.md#2-give-each-decision-one-owner), the logical operation commits one terminal decision before publishing its effects. A synchronous continuation may close a participating Mailer or request cancellation. Neither reentry nor a late retry handoff can publish a second decision. Ending a listener registration says nothing about the outcome of an email already handed to the Mailer.

If observation-ID generation fails, no attempt starts. Both views expose that original exception. Once the send has its ID, an operational failure, including failure in the handler factory, belongs in the outcome. Preserve the actual result, this send's receipt if any, and the original failure before enriching the outcome. A failed timing, history or message-ID lookup cannot change those facts or require the application to recover them from a second future.

An unexpected failure collecting optional details warrants one warning per kind per initiating Mailer, with the observation ID and no raw provider text. Normally unavailable information needs no warning. Recording a job is a separate application operation. A rejected storage task or failed write cannot change a completed send.

The send attempt owns receipt evidence independently of optional measurements. Capture a produced receipt before cleanup. A provider that entered this invocation can also supply its receipt through an exception. During adapter discovery, preserve the original exception for the caller even if it carries another email's receipt. In that case the outcome's receipt is absent on the first lookup. During retry it keeps the last genuine refusal until another invocation starts. See [receipt authority](0011-transport-neutral-submission-outcomes.md#receipt-authority-across-retries-accepted-29-october-2026).

An exception propagated by `CustomMailer` may describe a nested send. The outer outcome keeps its own effective Message-ID and has no receipt. If a stop wins while the callback or adapter lookup fails, the new stop exception and the outcome agree on this email’s receipt. The original cause remains available for diagnosis.

An individual async handle keeps terminal facts even when the application registers no observers. [Timing and history](0026-actual-send-diagnostics.md) still require their existing reporting choices. A batch retains its completion-only handle and reports each reached email to configured observers. This avoids collecting an unbounded history for a lazy source.

An outbox needs to know whether **this send** was refused before execution. Record `getAdmissionRejectionReason()` at initial refusal, including a closed Mailer, an expired place or a rejecting executor. Leave it absent for cancellation, failed setup of an application handler, unsuccessful retry scheduling and older snapshots. A callback can propagate the rejection of a different email. Neither an exception type nor an absent start time establishes the cause. [Admission](0016-bounded-async-admission-and-shutdown.md) · [Queue handoff](0044-durable-mail-queue-handoff.md)

Detached futures are dependents of one completion. Their inline continuations can execute on the thread that must still publish to other views. A dispatcher should read the receipt directly from the outcome or use `thenCombine` when it needs two stages. Waiting inside an inline callback for a sibling future acquired earlier can block its completion.

A slow observer can delay the next cancelled result. Retain the [admission place until reporting starts](0016-bounded-async-admission-and-shutdown.md#when-a-stopped-send-gives-back-its-place) so the pending results stay within the configured budget. A dispatcher that writes to a database can use an application executor for its outcome continuation and drain those writes separately.

## Alternatives and consequences

These tradeoffs are retrospective analysis unless explicitly described in #712.

- **Expose provider listeners:** couples application reporting to pooled/clustering internals and still misses preparation/admission failures. Terminal attempts preserve the useful feedback while leaving resource ownership private.
- **Publish every lifecycle phase:** makes ordering, missing phases, reused transports and concurrency part of the public API. A completed outcome provides stable facts without that expansion.
- **Make core depend on a metrics/tracing system:** narrows integration choices. Applications or optional adapters can translate the same callback to their chosen system.
- **Always create an internal event executor:** adds queues, resource lifecycle and delivery obligations to every Mailer. Inline dispatch is predictable; optional application dispatch makes the extra resource explicit.
- **Retry rejected reporting work or fall back inline:** could duplicate reporting or unexpectedly block the send thread. The selected failure behavior preserves the send contract and leaves durable reporting with the application.

Inline reporting can delay call/future completion. Offloaded reporting can arrive after completion or be discarded by application policy. Applications therefore need thread-safe observers and must arrange their own durable audit delivery if required.

## Implementation boundaries

[ADR 0030](0030-safe-bounded-mail-send-retries.md) records the retry extension. A retry-enabled
logical send publishes one final outcome, not a callback for every submission attempt. Intermediate refusals and delays belong
in bounded history and logging; recording that direction does not change the current terminal-observation contract.

[ADR 0031](0031-public-api-and-internal-construction.md) keeps the outcome's read contract in core and its assembly in the main implementation.
Applications receive outcomes rather than construct them; the accepted report-format break does not change observer ordering or result identity.

The observer registration is Java behavior attached directly to the builder and Mailer; it does not belong in OperationalConfig, configuration files, Spring property binding, CLI generation or redacted configuration diagnostics. Validation, rehearsal, probes/connection tests, shutdown and standalone `BatchTransportExecutor` operations are not email attempts.

### Handler lifetime and application correlation (accepted 19 October 2026)

Do not add optional handler, context or configuration parameters to transport-activating methods to accommodate cross-cutting features.
Such parameters multiply overloads across synchronous, asynchronous, batch and retained-connection entry points, making each added feature
expand the sending API. Keep configuration at its owning builder/factory boundary and preserve the existing operation signatures.

Application business context belongs to the application. Capture it when the per-send factory creates handlers, then retain it in callback
closures instead of reading a later callback thread's ambient context. This use case does not justify invocation-local handler overloads,
another registration layer or a new send-request API. Consider richer factory input only when a concrete missing piece of library-owned
information prevents the existing factory from serving the use case; application correlation alone is not such a gap.

Group result/progress registrations and their optional executors in immutable core-owned `MailSendHandlers`. The Mailer builder accepts shared
handlers with `withSendHandlers` and a `Function<UUID, MailSendHandlers>` with `withSendHandlersFactory`. A configurable `Supplier<UUID>`
defaults to `UUID::randomUUID`. Generate once and create handlers once for every logical send, before individual-send admission/preparation.
The initiating Mailer retains that identity and handler set across retry and failover. Reusing an Email does not reuse its send identity.

Factories run on the invoking thread for singles and on the executing thread for each reached lazy-batch email. A setup exception or null return
aborts the affected send without submission or retry; synchronous calls throw and asynchronous calls expose a failed completion. A factory failure
has an ID and can reach shared handlers/telemetry; a generator failure has no attempt identity. Untouched batch entries create no handlers.
Custom generators/factories must tolerate concurrent callers, and custom IDs must be unique. They do not become MIME Message-IDs or ENVIDs.

Shared registrations are delivered before per-send registrations, with separate exception isolation and each registration's existing inline or
executor semantics. Clearing the factory does not clear shared handlers. Clearing an observer inside a handlers builder leaves the other observer
and its executor intact. Runtime callbacks and supplied executors remain borrowed; no per-send worker or unbounded registration history is created.

[ADR 0034](0034-optional-opentelemetry-integration.md) adds a separate optional telemetry registration at the existing authoritative
attempt boundary. It must finish spans/accounting before result-observer delivery rather than depend on this callback reaching an
application executor. Runtime registration remains Java behavior; its independent endpoint-permission Boolean follows normal
property/lock configuration. It does not change result-observer ordering.

Ordinary cleanup failures can produce whole-attempt failure even after useful SMTP work. [ADR 0026](0026-actual-send-diagnostics.md) extends this boundary under #750:
retain an already captured receipt even when a later generic release/close failure prevents its return. This does not manufacture a receipt for work that never
produced one. Do not infer rejection from `isSuccessful() == false` or a missing receipt. A successful logging-only/custom-mailer outcome need not establish SMTP acceptance.

ADR 0026 also adds explicit, monotonic measurements to the same terminal event without new lifecycle callbacks. Inline/application-executor dispatch, per-email
scope and cleanup-before-notification ordering remain unchanged; observer time lies outside the reported attempt duration.

Existing regression landmarks are [MailSendObserverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendObserverTest.java)
and [MailSendObserverDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendObserverDispatchTest.java).
The #750 extension adds deterministic [recorder tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendDiagnosticsRecorderTest.java)
and [transport/cleanup regressions](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendDiagnosticsTransportTest.java).
The [development guide](../DEVELOPMENT.md) documents verification commands; [#750](https://github.com/bbottema/simple-java-mail/issues/750)
records the accepted scope and completion. ADR 0026 retains the architectural decision after the implementation plan is retired.


## Local preparation failure agreement (accepted 23 October 2026)

The initiating caller's common failure and terminal observer agree on local pre-provider preparation failures: PREPARATION with no submission receipt, whether mail-send retries are enabled or disabled. An acquired connection does not establish entry into provider submission. Retain the genuine provider and post-submission cleanup facts defined by ADR 0011, rather than inventing or discarding a receipt based solely on SMTP command timing. [#865](https://github.com/bbottema/simple-java-mail/issues/865) tracks this alignment.
