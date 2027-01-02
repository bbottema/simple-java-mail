# Angus transport abort and submission boundaries

This adapter keeps a socket handle where cancellation can reach it even while Angus is holding its SMTP monitor and waiting for the network.

[Catalogue](README.md) · [Pool claims and leases](06-pool-claims-and-leases.md) · [Cross-machine contracts](08-cross-machine-contracts.md)

## Before a transport exists

[Admission reservations](03-executor-admission.md) cannot own an abort action. During a cluster-wide wait the stop signal wakes only the waiting claimant. A transport-specific abort becomes possible during physical setup or use. An idle transport being observed for capacity retains its ordinary cancellation lifetime.

## Why `Transport.close()` is not the stop signal

In Angus, `SMTPTransport.protocolConnect()`, `sendMessage()` and `close()` synchronize on the transport. If one thread is waiting for a server reply inside `sendMessage()`, a different thread calling ordinary `close()` first has to acquire that same monitor. It cannot be relied upon to break that wait.

SJM still lets Angus implement SMTP. `ManagedAngusTransport` adds a separate, atomic reference to the physical socket and a latched abort bit. `abortConnection()` closes that socket **without acquiring the SMTP monitor**. A blocked send or connect can then unwind on its own thread. If the provider already read the final positive reply, it can still report acceptance. The abort remains latched, so even a successful send must [retire that physical connection](06-pool-claims-and-leases.md#a-late-deadline-on-a-pinned-email).

This is provider-specific behavior. The original implementation review used the Angus 2.0.5 [SMTPTransport source][upstream-transport] and [SocketFetcher source][upstream-sockets]. See the [development guide](../DEVELOPMENT.md#angus-development-dependency-for-1000) for the current dependency. Recheck the provider hooks when upgrading Angus.

## Source trail and capability selection

| Responsibility | Source and methods |
|---|---|
| Discover optional connection lifecycle support | [MailTransportLifecycleResolver][resolver]: `configureOwnedSession()`, `findAbortAction()`, `registerAbort()`, `requireAbortSupport()` |
| Cross-module contract | [MailTransportLifecycleAdapter][spi]: `createAbortAction()` requires an idempotent, monitor-independent, latched action |
| Install only on a compatible SJM-owned Session | [AngusMailTransportLifecycleAdapter][lifecycle]: `supportsProvider()`, `configureOwnedSession()`; [factory safeguards][factories] |
| Capture the unconnected socket for the right transport | [AngusSocketFactory][factory]: `bind()`, `createSocket()`, `restore()` |
| Abort and record this attempt's protocol boundaries | [ManagedAngusTransport][managed]: `protocolConnect()`, `trackSocket()`, `abortConnection()`, `sendMessage()`, `sendCommand()`, `readServerResponse()` |
| Keep sending and response capture atomic | [AngusMailTransportAdapter][adapter]: `sendMessage()`, `sendWithRecipientReporting()` |
| Interpret captured facts | [AngusSubmissionResult][submission]: `classifySubmission()`, `describeRecipients()`, `retryDisposition()` |
| Coordinate ordinary-send cleanup | [AcquiredMailTransport][acquired]: `acquireDirect()`, `acquirePooled()`, `close()`; [RoutedConnectionScope][scope] owns transport and participant cleanup. Release/invalidation failures still await required disposal; see the [lease page](06-pool-claims-and-leases.md). |

`ServiceLoader` discovers the lifecycle adapter through the module's [service registration](../../modules/angus-mail-provider-module/src/main/resources/META-INF/services/org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter). The resolver rejects multiple matching lifecycle adapters; finding a capability must not connect or acquire a resource.

For a newly created SJM-owned Session using the stock Angus SMTP/SMTPS provider, configuration selects `ManagedAngusTransport` for protocol handling.
It installs `AngusSocketFactory` when no application factory is configured and disables fallback so an aborted socket cannot be replaced by an
untracked connection. Custom factories retain their selection and explicit settings, but omitted fallback defaults to false. A thin SSL decorator
closes a connected socket if wrapping fails before handoff; it keeps the original failure and suppresses close failures. Class factories stay lazy,
using public factory methods and module exports only. This does not add physical-abort support to an application factory.
The SSL guard preserves Angus's `MailSSLSocketFactory` trust hook and forwards it to the original factory selected for that socket.
This keeps custom trusted-host restrictions and subclass checks active after Angus's handshake, including class factories returning different instances.
Keep that recognized subtype: a generic SSL decorator can otherwise bypass Angus's post-handshake trusted-host gate. Do not copy trust settings,
perform an early handshake or replace the returned socket. The socket-to-factory association is removed at the trust check and uses weak keys
for failed handshakes. Run the original trust callback outside the bookkeeping monitor; a missing association must never authorize a socket.

## Checking the relay key

For a supplied Session, the [pinning](../adr/0048-tls-public-key-pinning.md) preflight uses detached
settings and the proposed provider. After claiming the Session, recheck its original settings, apply the
hooks and verify the actual provider before registration. A failed installation restores the original slots.
For an owned Session, initialize the managed transport first and install the verifier on that final path.
A successful close removes borrowed Session hooks only after physical work has retired.

The Angus adapter checks verifier support once using an in-memory TLS upgrade with no network traffic.
The native Angus TLS factory keeps its identity so Angus can reuse its own key and trust managers on
the engine path. Factory decorators preserve the trust callbacks of subclasses. Connection and recipient
probes follow the sender’s duplex capability. A change to the managed transport’s PIPELINING opt-in
must keep these three paths aligned.

Angus checks the negotiated leaf key during setup, before SMTP login. The same decision applies to a new socket,
an engine and a resumed session. A supplied verifier gets one veto. An unreadable key stops setup without producing
evidence of a mismatch. A client certificate may have been exchanged by then. No extra connection or worker is needed.

Both probes compare the completed private copy with the sending Session before connecting. A lost
protocol or cipher restriction could let a diagnostic succeed where the send fails, even without pins.
Capture the provider, protocol, effective host and numeric port before cloning. A class selector
can return a provider registered for a different protocol. Decline that pairing before adapter
selection so an SMTPS inspection cannot quietly switch to the SMTP host or port. A protocol host
can mask the shared `mail.host`. If the clone is the original object, stop before a write.
Compare inherited strings through the provider’s lookup and compare opaque objects by identity.

Check at adapter entry and again after the managed transport and diagnostic hooks are ready.
Each wrapper must replace the expected object. The last check lets legitimate wrappers through
while detecting a setter that changed another setting. A changed copy stops at SETUP before
credentials or socket work. Report the originally configured destination even when the rejected
copy contains a different endpoint. A failure from an opaque adapter after commands might have started
still leaves the recipient outcome uncertain.

The probe records interruptions around the certificate and key
callbacks, even when a later callback clears the flag. Required verification runs independently of optional metadata.
The existing [setup and handoff models](../../tools/mail-execution/README.md#connection-diagnostics) cover those callback
orders. The Java regressions also check that the verifier survives a copy and that a rejected key stops login.

## Dedicated connection checks

A check borrows the application's factory choice. It creates private SJM decorators for its own
Session, keeping the original instance or lazy class lookup and a separate trust association for
each socket. An ordinary send and another probe can use the same application factory concurrently.
Only the inspection thread can report its own interruption. Detach its connector and thread on exit,
including a failure during construction.

Keep a stop visible between selection, creation, physical socket checks, wrapping and cleanup.
If wrapping fails, the TLS decorator closes the underlying socket only when `autoClose` gives it
ownership. If wrapping succeeds just as the check stops, dispose through the wrapper. Preserve
the original exception and suppress any cleanup failure. Let required trust and hostname checks
return their real decisions. Stop optional metadata collection between reads.

The application factory's trusted-host callback is the last ownership handoff. If it returns
false, Angus rejects the connection and closes it. If it throws before returning a verdict,
the decorator disposes through the TLS wrapper outside the association lock. This includes
implicit TLS, where the transport may have no socket reference yet. Observe before cleanup,
preserve the original failure and suppress a distinct close error.

With implicit TLS and an applicable custom factory, [pinning rules out a retry that can hide a rejection](../adr/0048-tls-public-key-pinning.md#require-compatible-socket-factory-fallback).
An ordinary STARTTLS upgrade follows factory selection. A direct authenticated SOCKS transport owns setup once invoked.

For configurations that allow explicit socket-factory fallback, Angus can try a replacement socket on the same relay inside
the current call. A [probe](02-mailer-lifecycle.md) stops at SJM's next handoff. A pending reply
and required cleanup can still finish. This leaves the cancellation rules for sends unchanged.

A malformed reply to MAIL FROM, RCPT TO or RSET can cause Angus to close the
connection before the original read returns. Associate the cleanup reply with QUIT
even in this nested call. Keep the earlier replies and leave an unanswered recipient
unknown. Report a failed close on the connection report, or as an additional warning
if setup already failed. When the selected protocol disables waiting for QUIT, the
absence of that reply is expected.

## Physical connection state

These states are **derived from `rawSocket` and `aborted`**, not an enum. A healthy, connected transport can carry many consecutive send attempts; abort is latched for the lifetime of this transport instance.

```mermaid
stateDiagram-v2
    [*] --> Untracked
    Untracked --> Tracked: trackSocket stores the unconnected socket
    Untracked --> AbortLatched: abort sets flag before socket exists
    Tracked --> Tracked: connect, TLS wrapping or normal SMTP use
    Tracked --> Aborted: abort sets flag and closes tracked socket
    AbortLatched --> Aborted: later trackSocket sees flag and closes socket
    Aborted --> Aborted: repeated abort or later socket creation
    Tracked --> ClosedNormally: provider close without abort
    ClosedNormally --> Tracked: healthy reconnect tracks a new socket
    Aborted --> [*]: owner disposes transport
```

`Untracked` means no socket has been captured **yet**, not that the adapter advertised a capability for an incompatible transport. Abort retains the
raw handle so full cleanup can retry a failed close; completed connection cleanup clears the reference. The abort latch remains set, so a subsequently
published socket still closes immediately. An aborted instance is not reset for reuse. These labels describe the lifecycle, not merely a null reference.

| Event | Guard and state change | Acting thread |
|---|---|---|
| `protocolConnect()` begins | Bind this transport into the Session socket factory's `ThreadLocal`, retaining any previous binding | Connection claimant or synchronous caller; SMTP monitor held |
| Socket factory creates a socket | Create it unconnected, store it with `rawSocket.set()`, then test `aborted` | Same connection thread |
| Stop action runs | Set `aborted = true`; close the currently tracked socket if present; never take the SMTP monitor | Cancellation requester, deadline worker, or worker installing an already-stopped registration |
| Abort predates socket publication | `trackSocket()` observes the latched flag and closes the new socket before it can escape | Connection thread |
| Connect succeeds, fails or throws | Restore/remove the thread-local binding in `finally`; failed connection also closes tracked socket | Connection thread |
| Provider cleanup after abort | Normal synchronized `close()` clears Angus state; the expected socket-caused close failure is suppressed only on the explicitly aborted route | Send worker/caller or pool deallocator |

The atomic handshake covers both orders: either abort finds the published socket, or publication sees the previously set abort flag. TLS normally wraps the tracked underlying socket; closing that underlying handle also breaks the TLS operation. The implementation preserves Angus's SOCKS-versus-HTTP-proxy choice, and Angus retains responsibility for connection timeouts, binding, TLS and SMTP negotiation.

## Direct authenticated SOCKS

[ADR 0043](../adr/0043-direct-authenticated-socks-sockets.md) uses direct authenticated sockets through the Angus transport hook and removes the old bridge. Provider capability is checked before connection; an unsupported authenticated combination fails without network effects. Authentication, connection or TLS failure cannot skip the selected proxy.

The tracked factory occupies `socketFactory.transport` and captures the unconnected upstream socket before the SOCKS facade connects it. Angus still layers its write-timeout and TLS sockets and performs SMTP. Closing the captured handle releases supported blocked upstream I/O without waiting for a relay reader. Probes get a fresh factory/tracker and never borrow a send's registration.

Only the recognized default/internal physical creator retains the managed abort/deadline capability. Application raw, transport or TLS factories remain opaque for that promise, even though direct connectivity can use them. Supplied Sessions keep their selected provider and existing support limits. Proxy-specific decoration is allowed only because authenticated proxying was explicitly requested; cancellation state remains outside Session properties.

There is no relay reader whose blocked write delays local disposal. Closing the physical socket does not establish that the remote peer has already observed EOF. SMTP acceptance and duplicate-risk interpretation are unchanged.

## Submission state is a separate machine

Closing a connection says nothing by itself about whether the SMTP server accepted the message. The following are **derived interpretation phases**, not a new public enum and not an independent timer state machine.

```mermaid
stateDiagram-v2
    [*] --> BeforeCommit
    BeforeCommit --> BeforeCommit: RCPT replies, body writes, intermediate BDAT
    BeforeCommit --> CommitPossible: about to write dot or BDAT LAST
    CommitPossible --> FinalReplyObserved: read final SMTP response
    BeforeCommit --> FailedKnownUnsent: failure before commit command
    CommitPossible --> FailedUnknown: failure with no valid final response
    FinalReplyObserved --> Accepted: complete acceptance facts
    FinalReplyObserved --> RejectedOrPartial: rejection or partial-recipient facts
    Accepted --> [*]
    RejectedOrPartial --> [*]
    FailedKnownUnsent --> [*]
    FailedUnknown --> [*]
```

This diagram is intentionally a summary: `AngusSubmissionResult` combines final reply, exception chain, recipient groups and per-occurrence RCPT observations. A final response alone does not override an unrelated outer failure or prove that every intended recipient was accepted.

| Boundary | What the code records | Why it matters |
|---|---|---|
| Start `ManagedAngusTransport.sendMessage()` | Reset `commitPossible`, `readingFinalResponse`, `pendingRecipient`, `finalResponse` and `recipientResponses`; set `sending` | Pooled attempts cannot inherit these per-attempt facts. |
| `RCPT TO:` command | Append one pending recipient slot before sending, then fill its observed response | Repeated mailbox occurrences stay distinct; a started RCPT with no response is not an invented success. |
| Dot terminator or `BDAT ... LAST` | Set `commitPossible` **before** writing the command | A failed write can have partially or fully reached the peer; local failure is not proof of non-acceptance. Intermediate BDAT chunks do not cross this boundary. |
| Final response read | Record the valid SMTP response and clear `readingFinalResponse` | A missing final response after possible commit yields unknown acceptance and duplicate-risk advice. |
| Failure before commit | Map all not-invalid envelope occurrences as unsent | Successful RCPT replies are not DATA acceptance. |
| Successful send/accepted reporting exception | Return the accepted result without a post-send stop check rewriting it | A late stop can end the connection but cannot undo already observed acceptance. |

`TransportRunner` translates an actual send failure through `MailSendControl`, preserving the receipt where one exists. It does not turn a successfully returned receipt into cancellation simply because the stop flag changed afterwards. Expected socket-close failures are suppressed only at the owning provider's established physical-abort boundary. `AcquiredMailTransport` does not infer that cause from an accepted receipt and a stop flag: independent direct-provider and pooled cleanup failures remain observable, with their original causes and any captured acceptance facts. Existing cancellation/timeout translation retains those facts without changing the meaning of SMTP acceptance. Programmer/JVM errors and primary/suppressed ordering retain their existing contracts. See [ADR 0011's clarification](../adr/0011-transport-neutral-submission-outcomes.md#independent-cleanup-after-a-late-stop-accepted-1-november-2026), accepted under [#726](https://github.com/bbottema/simple-java-mail/issues/726).

## Per-email recipient rejection handling

[ADR 0028](../adr/0028-per-email-recipient-rejection-handling.md) adds one nullable choice to the attempt's `DeliveryEnvelope` and Angus message facade.
The facade retains original provider options first, then applies an explicit true or false; an unset choice leaves them unchanged. The flag never lives
on the pooled transport or gets written into a shared Session. Adapter dispatch checks its separate support opt-in before invoking the provider.

Angus cannot let a false message flag override a true Session-wide `mail.smtp.sendpartial` (or `mail.smtps.sendpartial`). The adapter checks the
**selected connection's** configuration under the existing SMTP monitor, before `MAIL FROM`, and returns a local compatibility failure for that clash.
Such a local failure supplies no stale SMTP response and does not invalidate an otherwise healthy lease. Once sending starts, Angus still owns the
recipient loop: stopping withholds DATA after a known rejection; continuation can produce partial acceptance, which remains a failed operation.

No new lock, scheduler, cancellation transition or resource owner is added. Release/invalidation and observer/completion ordering remain unchanged.
The [shared infographic](inside-a-mail-send.md) therefore remains accurate; this option changes behavior within its provider-submission layer.

## Lock, atomic and thread-local ownership

| Identity | Protected state or operation | Rules for callers |
|---|---|---|
| The actual `SMTPTransport` monitor | Angus protocol operations; SJM `commitPossible`, `readingFinalResponse`, `sending`, `pendingRecipientIndex`, `finalResponse`, `recipientResponses`, `activeRecipientCommands`, `activeMailFromParameters`; temporary `reportSuccess` change and result capture | `AngusMailTransportAdapter` holds this monitor across sending, classification and restoration. Hook methods/getters rely on that caller-held monitor even where not declared `synchronized`. Submission choices are cleared in `finally` before another borrower can use the transport. |
| `AtomicReference<Socket> rawSocket` | Publication/read of the currently tracked physical socket handle | Abort reads it without waiting for SMTP state. Socket closure can race safely with connect/write/read. It does not protect Angus's response fields. |
| `AtomicBoolean aborted` | Permanent abort latch | Set before reading/closing the socket. Socket publication checks it after storing the socket. |
| Per-`AngusSocketFactory` `ThreadLocal<SocketTracker>` | Which managed transport or dedicated probe owns socket creation on this thread | Set only around `protocolConnect()` and restored in `finally`; identifies ownership absent from `SocketFactory.createSocket()` arguments. It is not a per-email global map. |
| Internal write-timeout controller monitor | Active scheduler generation, physical-connection references and permanent shutdown flag | Bookkeeping only. Scheduling, socket closure, shutdown and termination waits happen outside this monitor. See below. |
| Legacy custom-TLS cleanup guard's synchronized weak-key map | Original factory selected for each socket until Angus's post-handshake trust check | Only registration/removal is synchronized. Factory creation, handshake and original trust callbacks run outside the map monitor. A completed check removes the entry; failed-handshake sockets are weakly held. Missing entries reject trust rather than bypassing the check. |
| Session properties | Pre-publication factory configuration | Caller-owned changes are limited to explicitly requested proxy-route decoration; never put cancellation state here. `hasTrackedSocketConfiguration()` verifies the route-specific factory identity and recognized physical ownership, excluding opaque application factories. |
| Upstream lease CAS and SJM registration fence | Authority to invoke abort while this generation owns the transport | See [pool claims and leases](06-pool-claims-and-leases.md). Atomic socket access alone would not stop a stale callback from hurting a new borrower. |

### Blocking points and lock order

- The send/connect worker holds the SMTP monitor while waiting for network I/O, TLS negotiation and some payload/provider work. That serialization is intentional: the connection is one SMTP conversation.
- Abort **must not** acquire that monitor. Its only network action is closing the captured socket; it does not run the observer, complete the send future or call synchronized `Transport.close()`.
- The send adapter restores `reportSuccess` and snapshots/classifies facts before releasing the SMTP monitor. It does not hold it across the lease-release fence or disposal join.
- Pool disposal may call synchronized provider `close()` and therefore wait for the original send to leave the monitor. SJM waits for invalidated disposal after the send has unwound out of that monitor, including when healthy release itself fails and invalidates the lease. The [lease page](06-pool-claims-and-leases.md) describes the cleanup-error ordering.
- A socket abort is not `Thread.interrupt()`. Non-cooperative payload code or DNS that is not currently blocked on the captured socket may still delay unwinding. The code does not claim a hard wall-clock completion bound for arbitrary application code.

### Race: stop while the SMTP worker holds its monitor

```mermaid
sequenceDiagram
    participant W as Send worker
    participant S as Stop thread
    participant T as Managed transport
    participant N as Raw socket
    W->>T: Enter synchronized SMTP send
    T->>N: Read final reply (blocked)
    Note over W,T: SMTP monitor remains held
    S->>T: abortConnection without SMTP monitor
    T->>N: Close captured socket
    N-->>W: Read fails
    W->>T: Classify this attempt, restore reportSuccess
    Note over W,T: Release SMTP monitor
    W->>W: Fence stop action, release or dispose transport
    W->>W: Notify observer or hand off, complete result
```

This sequence shows an **ordinary** send's abort/disposal path. A simple-batch/open-connection observer is deliberately called while its shared transport remains in scope; its scope owner closes later.

### Race: the stop arrives before any socket exists

```mermaid
sequenceDiagram
    participant S as Stop thread
    participant T as Managed transport
    participant W as Connection worker
    participant F as Socket factory
    S->>T: Set aborted true
    Note over T: rawSocket is still null
    W->>F: Bind this transport, create unconnected socket
    F->>T: trackSocket stores socket
    T->>T: Read aborted flag, close new socket
    F-->>W: Closed socket cannot establish connection
    W->>F: Restore prior thread-local binding in finally
```

## Write-timeout resource ownership

[AngusWriteTimeoutScheduler][write-timeout] is a stable internal `ScheduledExecutorService` installed per owned Session/protocol only when
write timeouts are enabled and no executor was supplied. Creating a Mailer or looking up a view starts no worker. A physical connection retains
a reference before setup; the first write lazily starts one daemon worker. All live connections of that Session share it. Angus remains responsible
for scheduling a socket-specific timeout and cancelling it after the write; remove-on-cancel avoids retaining those cancelled tasks.

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Active: first connection retains a generation
    Active --> Active: another connection retains, or one of several disposes
    Active --> Idle: last disposal detaches generation; shutdown outside monitor
    Idle --> Active: later connection creates fresh generation
```

The generation has a lease per physical connection, not per email or pool borrower. Failed setup first closes captured sockets, then releases its
lease. Normal close runs Angus cleanup before releasing; raw abort alone does not release. A healthy pooled lease return, retained batch connection
or open-connection scope therefore keeps its scheduler alive. Application schedulers are neither replaced nor shut down. Non-positive write timeouts
install no internal controller. A configured but idle Session retains the small controller, not a worker.

The last release detaches its generation under the controller monitor, then shuts that executor down outside the monitor. A racing connection either
retains the still-live generation or creates a new one after detachment. The old release holds its exact generation, so it cannot stop the new one.
Connection leases close idempotently. Socket operations and timeout callbacks do not run under the controller monitor; teardown does not await worker
termination while holding it. Existing SMTP-monitor serialization remains unchanged. Brief worker-generation overlap during teardown is possible;
this is not an exact thread-termination deadline for arbitrary custom socket code.

Clustered transport construction reads the **selected Session's** controller. Closing one participant stops only its disposed connections, not another
Session's live generation. A dedicated probe rebinds the internal factory/controller to private properties, then disposes its own resources before
returning the report. It leaves the source Session and application-supplied schedulers alone. Caller-owned Sessions, alternate providers and CustomMailer
retain their existing resource ownership.

Regression anchors:

- [Scheduler tests][write-timeout-tests]: lazy creation, last-reference shutdown, idempotent stale leases, 200 last-release/acquire races,
  cancelled-task removal, external ownership and probe-controller isolation.
- [Loopback ownership tests][ownership-tests]: shared workers across actual connections and pooled sends, abort/full-close ordering,
  failed setup/reconnect, dedicated probes, clustered destination ownership and independent disposal.
- [Factory tests][factory-tests] and [SSL decorator tests][ssl-tests]: explicit/omitted fallback, locked settings, public lazy class resolution,
  pre-handoff socket cleanup, original exception identity and suppressed close failures. Trusted-host allowlists and hostname-verifier
  rejections cover both TLS protocols; reverse-order checks retain each socket's original factory, and an unknown socket cannot pass the gate.

These corrections do not add a send worker or a layer to the [shared infographic](inside-a-mail-send.md). The scheduler belongs to the existing
physical-transport layer. Finite controlled tests establish these interleavings, not freedom from every scheduling or third-party failure.

## Boundaries to keep explicit

- `MailTransportAdapter` provides submission facts; `MailTransportLifecycleAdapter` provides connection-abort capability. Supporting one does not imply supporting the other.
- A different provider can implement the same SPI contract. The managed-Angus hooks and their detailed boundary observations are not automatically available when swapping providers.
- Caller-owned Sessions are not rewritten to install managed abort/resource machinery. Explicit connection builder customizations and factory
  locks still apply, as recorded in [ADR 0015](../adr/0015-execution-views-and-transport-pooling.md#caller-supplied-session-baseline). A total send
  timeout is allowed only if their selected transport genuinely exposes an abort action; a stock caller-created Angus Session does not automatically become managed.
- An SJM-owned stock Angus Session retains custom factory selection and explicit settings, with fail-closed defaults and failed TLS-handoff cleanup
  as described above. Opaque factories do not gain physical-abort support. Unsupported total-timeout configurations fail before connecting.
  Untimed cooperative sending remains possible.
- `CustomMailer` owns its transport: SJM cannot install physical abort in that callback, and a configured total timeout is rejected except in logging-only mode. It does not invalidate the callback's successful return solely because a request arrived late. `withOpenConnection` does not accept `CustomMailer` at all.
- Simple batches hold one shared connection and control; open-connection scope uses separate opening/per-email controls. Without failover the connection is dedicated and direct; configured failover can retain a pool lease. Their observers run per reached email before that connection is released or closed, unlike ordinary pooled-send completion.
- `ACCEPTED` is SMTP acceptance, not final delivery. After possible commit with a missing final response, retrying may duplicate the email; no automatic retry is introduced here.

## Regression evidence and limits

| Test method | What it establishes |
|---|---|
| [AngusSocketAbortTest][socket-tests] — `capturedSocketAbortsBlockedAngusWithoutItsMonitor()` | A loopback peer withholds greeting/EHLO/AUTH/MAIL/RCPT/DATA/final/QUIT replies or stalls implicit-TLS/STARTTLS handshake. With 30-second socket timeouts, a separate abort and the blocked call settle within two-second test waits. |
| Same class — `abortBeforeCreationClosesTheLateSocket()` | Requests abort before `connect()`; connect fails and the listening server accepts no connection. |
| Same class — `abortInterruptsSocksNegotiationBeforeSmtpCanConnect()` | Stops while a loopback SOCKS peer withholds its negotiation response, before SMTP begins. |
| [MailSendExecutionControlTest][execution-tests] — `deadlineAbortsBlockedIoLongBeforeTheSocketTimeout()` | Exercises seven real pooled SMTP phases using a 500-ms send deadline with 30-second session timeouts; observes `MailSendTimeoutException`. |
| Same class — `bdatCancellationDistinguishesIntermediateChunksFromPossibleCommit()` | An intermediate blocked chunk produces rejected/known-unsent submission; `BDAT LAST` with no reply produces `UNKNOWN` and `DUPLICATE_RISK`; the next send succeeds. |
| Same class — `acceptedUnpooledSendSurvivesDeadlineDuringQuitCleanup()` | Disables the batch module for this call, blocks QUIT after acceptance and confirms an accepted receipt survives the deadline during cleanup. |
| Same class — `nonCooperativeDataSourceDelaysCompletionButCannotSendAfterCancellation()` | Holds attachment reading in application code; cancellation leaves the result pending until that code returns, then the send fails without submitting a message. |
| Same class — `unknownCallerSessionRejectsATotalDeadlineWithoutOpeningASocket()` | Rejects an unmanaged caller Session, leaves its socket-factory setting unchanged and observes no accepted connection. |
| [AngusSubmissionResultTest][submission-tests] — `reportingPreferenceIsRestoredAfterSuccessAndBothKindsOfFailure()` | Verifies transport-local `reportSuccess` restoration after success, checked failure and unchecked failure for either original setting; Session properties are not mutated. |
| Same class — `finalReplyFromExceptionRemainsAvailableWhenIdenticalToPreviousTransportState()` | Retains a real final reply from the current exception even when the snapshot comparison supplies no new response. |

The loopback tests establish specific interleavings, not deadlock freedom. They do not establish cancellation latency for every OS/network/DNS failure, every application socket factory or every future Angus release. TLS/SOCKS coverage should not be described as proof for untested custom network integrations.

[resolver]: ../../modules/core-module/src/main/java/org/simplejavamail/internal/util/MailTransportLifecycleResolver.java
[spi]: ../../modules/core-module/src/main/java/org/simplejavamail/api/mailer/spi/MailTransportLifecycleAdapter.java
[lifecycle]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusMailTransportLifecycleAdapter.java
[factory]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusSocketFactory.java
[managed]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/ManagedAngusTransport.java
[adapter]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusMailTransportAdapter.java
[submission]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusSubmissionResult.java
[runner]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/TransportRunner.java
[acquired]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java
[scope]: ../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/RoutedConnectionScope.java
[socket-tests]: ../../modules/angus-mail-provider-module/src/test/java/org/simplejavamail/internal/mailprovider/angus/AngusSocketAbortTest.java
[execution-tests]: ../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendExecutionControlTest.java
[submission-tests]: ../../modules/angus-mail-provider-module/src/test/java/org/simplejavamail/internal/mailprovider/angus/AngusSubmissionResultTest.java
[upstream-transport]: https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/providers/smtp/src/main/java/org/eclipse/angus/mail/smtp/SMTPTransport.java
[upstream-sockets]: https://github.com/eclipse-ee4j/angus-mail/blob/2.0.5/core/src/main/java/org/eclipse/angus/mail/util/SocketFetcher.java
[factories]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusSocketFactories.java
[write-timeout]: ../../modules/angus-mail-provider-module/src/main/java/org/simplejavamail/internal/mailprovider/angus/AngusWriteTimeoutScheduler.java
[write-timeout-tests]: ../../modules/angus-mail-provider-module/src/test/java/org/simplejavamail/internal/mailprovider/angus/AngusWriteTimeoutSchedulerTest.java
[ownership-tests]: ../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpWriteTimeoutOwnershipCharacterizationTest.java
[factory-tests]: ../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpSocketFactoryFallbackCharacterizationTest.java
[ssl-tests]: ../../modules/angus-mail-provider-module/src/test/java/org/simplejavamail/internal/mailprovider/angus/AngusSslSocketFactoryTest.java
