# ADR 0019: Make persistent CLI execution an optional authenticated local daemon

- Status: Accepted, recorded retrospectively
- Decision recorded: 2026-09-16; not the original decision date
- Applies to: `codex/10.0.0`
- Amendment accepted 2026-12-29: [Verify daemon coordination separately from mail execution](#verify-daemon-coordination-separately-from-mail-execution).
- Implementation status: The portable daemon is implemented for unreleased 10.0.0. The [daemon coordination checks](../concurrency/16-cli-daemon.md) cover command admission, Mailer ownership and shutdown. Package-manager publication remains separate.

## Context

The original CLI pool problem was a process that remained alive after sending. Closing the Mailer fixed that one-shot lifecycle problem, but a fresh JVM per command still rebuilt CLI state and could not retain SMTP pools between invocations. A launch-script or service-wrapper change cannot supply persistent Mailer ownership, request isolation or a client/server protocol.

A persistent process also changes the risk and resource model. Concurrent invocations may use different credentials, trust settings, working directories and output streams. Retaining all configurations indefinitely would leak resources. Retrying after losing a daemon response could duplicate a message that SMTP already accepted.

## Decision

Preserve one-shot execution as the default. Make daemon use explicit through acquire/require/off modes and named per-user instances. Route discovery and lifecycle commands through a thin bootstrap before generated CLI metadata is loaded. The daemon is an ordinary foreground process that can also be started on demand or managed by a supervisor; it does not require machine-wide service installation.

The accepted 22 October 2026 [help-recognition clarification](0018-cli-from-builder-contracts.md#recognize-help-options-without-changing-ordinary-values-accepted-22-october-2026)
keeps literal values ending in `--help` on the selected execution route. Only an option-shaped candidate consults the generated
model before routing so an unknown option-shaped value cannot bypass `require` mode. Ordinary routed commands, standard
help/version selection, discovery and lifecycle operations retain their thin bootstrap; actual help never submits a send.

Use bounded, authenticated local IPC, preferring Unix-domain sockets and allowing an explicit `127.0.0.1` fallback only for approved capability/path failures. Both transports use the same HMAC-authenticated framing, session/request identities, freshness checks and limits. Discovery state contains protected process/endpoint metadata and a random secret, not queued messages or SMTP configuration. Insecure state or authentication failure must not trigger a weaker transport fallback.

### Consistent state and socket paths (accepted 5 November 2026)

Keep relative daemon state roots supported. Resolve the selected root once to a lexically normalized absolute path before deriving
instance, discovery and socket locations. An equivalent relative, absolute or dot-segment spelling selects the same location without
requiring the directory to exist or resolving filesystem links. The detached child receives that selected root and the same normalized
temporary-directory input used for a shortened Unix-socket path.

Path shortening must not make the client and child derive different endpoints for the same selected instance. Retain the existing path-length
threshold, private-state checks, authenticated readiness, process and endpoint verification, and approved Unix/TCP capability fallback.
An unexpected discovery endpoint remains a refusal rather than permission to connect elsewhere or choose a weaker route. This completes
the unreleased daemon feature under [#488](https://github.com/bbottema/simple-java-mail/issues/488) without adding a setting or public API.

Run both one-shot and daemon commands through the same request-scoped `CliSupport.execute(...)`. Each request gets fresh Picocli state, explicit working-directory context, a UUID and bounded output. Do not mutate process-wide `user.dir`, `System.out` or `System.err` to emulate an individual command's environment. Commands use synchronous Mailer operations; daemon-owned workers supply request concurrency.

Clarification accepted 1 November 2026 under [#488](https://github.com/bbottema/simple-java-mail/issues/488): filesystem image bases supplied
by a request, and relative image sources with no configured base, resolve against that request's working directory. Configuration-owned bases
retain the configuration directory. Preserve raw choices for lock comparison, containment rules and URL/classpath interpretation; a daemon
started elsewhere must not substitute a same-named file from its own directory. Internal request context is scoped and retired on failure too.

Lease Mailers from a bounded registry keyed by the captured immutable configuration and converted Mailer options. Secret and security-file values affect compatibility, but retained keys are daemon-keyed HMACs rather than plaintext configurations or reusable unkeyed credential hashes. Unknown mutable inputs receive unique profiles. Compatible commands may share a Mailer; changing SMTP, credential, proxy, trust or pool inputs prevents reuse. Remove retired entries before closing them exactly once. Retain SMTP connections only through the optional batch module.

The [effective-default fingerprint clarification](0039-explicit-configuration-resolution.md#cli-fingerprints-follow-default-selection-accepted-1-november-2026)
accepted under [#488](https://github.com/bbottema/simple-java-mail/issues/488) limits security-file reads to material consumed by the selected
default policy or mandatory requirements. Disabled ordinary defaults must not make an unused file block a command or invalidate a retained Mailer.
Ordered restoration, independent selected named-Mailer defaults and lock enforcement retain their existing meaning. The correction is implemented
for unreleased 10.0.0; the issue tracks delivery.

Bound connections, workers, queued requests, Mailer entries and retained result bytes/time. Register each request identity before executing it. While its ledger entry is retained, the same UUID and content retrieves or attaches to the original result; changed content under that UUID is rejected. Under output pressure, replace old result bodies with lightweight ambiguous-result tombstones rather than executing again. Retain tombstones across the authentication freshness window.

Clarification accepted 6 November 2026 under [#488](https://github.com/bbottema/simple-java-mail/issues/488): capacity eviction must cover
the entire lifetime of an accepted authenticated frame, including its allowed future timestamp. With a two-minute allowance on either side
of the current time, retain completed identities for at least four minutes before capacity eviction. Normal five-minute expiry remains
bounded; a full ledger refuses new identities while all existing entries are still protected. Retention uses elapsed time independently
from the protocol's wall-clock freshness checks. The timestamp allowance, request/content identity and result observation are unchanged.

Keep the ledger memory-only. Once an execution response is lost, do not automatically create a new send or fall back to one-shot execution. Report uncertainty so a new CLI invocation is an explicit user decision. A crash can erase both the result and request history; there is no durable-spool or exactly-once-delivery guarantee.

### Eligible idle Mailer eviction (accepted 8 November 2026)

When a new profile reaches the Mailer-cache limit, retire the oldest eligible idle Mailer. Pending construction and active leases are
not eviction candidates. Check eligibility at retirement under the entry's existing ownership gate; if an earlier candidate has become
leased, retired or otherwise unavailable, continue considering the remaining candidates before refusing new work for capacity.

Retirement still removes an entry from lookup before closing it exactly once, and shutdown retains ownership of pending construction
and cleanup. Existing-only acquisition for validation retains its ready-compatible-only behavior. Profile identities, cache bounds and
CLI options remain unchanged. This completes the existing unreleased daemon contract under
[#488](https://github.com/bbottema/simple-java-mail/issues/488).

### Validation reuses only ready Mailers (accepted 7 November 2026)

Validation may lease an already constructed, live Mailer with the request's compatible profile. Existing-only acquisition never constructs
an entry, reserves cache capacity, evicts another profile or waits for a pending Mailer. Use the same retirement and shutdown gates as other
leases; pending, failed or retiring entries select transient preparation instead. A closed registry retains its ordinary refusal behavior.

One-shot commands and daemon cache misses prepare the message directly from validated configuration without registering a sending Mailer.
Transient preparation does not enter the sending cache, so later sends still activate their configured pools and owned failover route.
Existing SMTP pools may continue working independently while a ready Mailer's validation runs. Keep profile HMACs, used-key fingerprints,
configuration/request directory ownership and bounded request admission unchanged.

This is the CLI-specific activation boundary under [#488](https://github.com/bbottema/simple-java-mail/issues/488), sharing full governed
preparation with [ADR 0014](0014-send-time-rehearsal.md#cli-preparation-without-sending-resources-accepted-7-november-2026). Do not disable
the batch module globally or replace pool settings with zero merely to run validation.

### Startup-log path safety (accepted 2 November 2026)

Before clearing a detached daemon's startup log, refuse existing symbolic links and nonregular paths, including dangling links. Rejection must
preserve the linked target's content and permissions rather than report a private-state failure after changing it. Open the log without following
symbolic links, establish its private-file permissions, then truncate the acquired regular file before launching the child. Ordinary new and
existing regular logs retain their startup behavior and privacy requirements.

This applies the existing per-user private-state boundary before destructive file access; it does not make the daemon a multi-user service or
promise protection against arbitrary path replacement by the same operating-system user. The correction completes unreleased 10.0.0 work under
[#488](https://github.com/bbottema/simple-java-mail/issues/488).

### Ordinary log and shared state-file path safety (accepted 5 November 2026)

The regular-file requirement also applies to the ordinary `daemon.log` and the shared private-state file boundary. Refuse
nonregular files before changing permissions; an existing directory must retain its permissions and contents. The ordinary log's
existence check must recognize a dangling link without following it, and refuse it without creating its target. Ordinary newly created
and existing regular state files retain owner-only permission setup. Only the detached startup log is cleared as part of starting a child.

This completes the same unreleased #488 private-state contract. It preserves the existing lock, atomic discovery and startup-log
lifetimes and adds no guarantee against arbitrary path replacement by the same operating-system user.

### Lock-file acquisition safety (accepted 6 November 2026)

Apply the same private-state boundary before acquiring `instance.lock`. Refuse existing symbolic links and nonregular paths before
opening them, and acquire the lock without following links. In particular, a dangling link must not create its target before startup
refuses it. Preserve ordinary private regular-file creation, exclusive instance ownership and the existing lock lifetime.

This completes the unreleased daemon feature under [#488](https://github.com/bbottema/simple-java-mail/issues/488). It covers an existing
invalid path without adding a guarantee against arbitrary concurrent path replacement by the same operating-system user.

### Selected named Mailer profiles (accepted 31 October 2026)

A command's reuse profile includes the selected named failover route, using the same factory-wide definition registry as Mailer construction.
Follow transitive references from the configured destination or the last explicit CLI destination. Unselected definitions must not introduce
security-file reads or failures into an unrelated command. Keep content fingerprints for selected destinations, their restrictions and the
ordinary primary configuration; a changed selected key must not reuse a Mailer holding the previous material.

The 1 November 2026 follow-up under [#488](https://github.com/bbottema/simple-java-mail/issues/488) applies that rule to the documented DKIM
`file:` spelling as well as legacy filenames. Interpret file, inline and `base64:` inputs consistently with the DKIM loader before deriving
content identity. Keep file ownership in the configuration directory, selected-route filtering and ordinary invalid-file behavior; immutable
configuration retains the path choice, while a newly constructed Mailer captures its selected material.

One-shot and daemon execution share this selection boundary. Profile construction remains passive about Mailer resources and leaves missing
definitions, cycles and conflicting locks to ordinary construction validation. It adds no public setting or CLI removal option and does not
change configuration-file or request-relative path ownership. [#488](https://github.com/bbottema/simple-java-mail/issues/488) tracks this
correction for unreleased 10.0.0, applying the named-route ownership in [ADR 0029](0029-smtp-submission-failover.md) and captured configuration
in [ADR 0039](0039-explicit-configuration-resolution.md).

### Management admission during command saturation (accepted 29 October 2026)

Keep short authentication and management handling separate from bounded execution-reply waiting. Slow SMTP commands must not occupy the
workers needed to authenticate and answer `status` or `stop`. Reserve execution-reply capacity before retaining a new command identity;
full reply capacity produces an authenticated busy refusal without admitting that command. Authentication/control capacity remains
independently bounded rather than sharing a permit budget consumed by commands. This guarantees separation from execution saturation,
not availability under arbitrary clients exhausting the authentication lane.

Capture the ledger registration and its result future at the authenticated handoff, then queue that observer before any new application
work is admitted. A delayed observer must not register again after an earlier result or tombstone expires. Publish a new command's owner
before duplicate observers can overtake it. Keep application admission distinct from reply ownership and preserve the existing application
worker limits, endpoint, wire protocol and public settings.

Order admission and the transition to quiescing under one short gate. Stop refuses only original registrations that have not reached
application admission; a duplicate observer never completes, cancels or replaces another command's accepted result. Accepted work continues
after its client disconnects. Refused or interrupted reply observers release only their own bounded slot and channel. Retain continuous
channel ownership across handoff and close active as well as abandoned channels when shutdown exhausts its network-drain budget.

Preserve the existing application-drain policy and share one network-drain budget between authentication/control and execution replies.
After application draining, fence any remaining incomplete accepted results as ambiguous, including tasks that ended without producing a
result. A new reply lane must not add another sequential shutdown interval or turn reply loss into a reason to resubmit. This correction
targets unreleased 10.0.0 under [#488](https://github.com/bbottema/simple-java-mail/issues/488).

### Bounded standalone process shutdown (accepted 30 October 2026)

Give accepted commands 30 seconds to drain within one 60-second overall shutdown budget, measured with a monotonic clock from the first
accepted stop. Repeated stop requests join that shutdown; a disconnected client cannot cancel it or extend its deadline. After the application
grace period, interrupt command workers, discard queued application work and preserve unresolved accepted results as ambiguous. Completed
results retain their outcome. Shutdown never automatically replays a command.

Acquire authenticated-stop authority at the validated request boundary, independently of the one-time admission-state transition. A valid
STOP on an already accepted connection still enforces the remaining budget if runtime failure has moved the daemon into cleanup. It does not
restart that budget. Invalid authentication, startup failure and lock refusal without a validated STOP do not grant process-termination authority.

Network draining and cached Mailer cleanup share the remaining overall budget. Initiate shutdown closure asynchronously with bounded workers
and retain close-once ownership, including construction that completes during shutdown. One blocking close must not strand the controller or
prevent other closure attempts. Ordinary idle retirement and synchronous command execution keep their existing contracts.

Only the standalone CLI process arms an independent watchdog before potentially blocking shutdown work. If work or cleanup remains at the
overall deadline, terminate that process with `Runtime.halt(0)`. The watchdog performs no potentially blocking logging or cleanup first and
remains armed through process exit. Programmatic bootstrap and in-process fixtures do not halt their hosting JVM. The first shutdown origin
owns termination: JVM-first shutdown retains normal signal exit behavior, while an authenticated stop keeps its watchdog authority if JVM
shutdown begins later. The JVM shutdown hook waits only for the remaining budget. The client continues to observe actual process exit before reporting successful
stop or starting a replacement for restart; it does not kill a PID taken from discovery state.

Normal discovery removal and instance-lock release follow actual work and cleanup completion. Do not claim clean completion or release the
lock while unresolved work can still execute. Forced termination can leave stale discovery state; process exit releases the operating-system
lock, and a later start follows the existing validated stale-state recovery. A successful stop does not prove an unfinished message was unsent.

This CLI-only correction is tracked by [#488](https://github.com/bbottema/simple-java-mail/issues/488) for unreleased 10.0.0. It adds no public
Mailer operation, configuration setting, CLI option or protocol change. [ADR 0016](0016-bounded-async-admission-and-shutdown.md) continues to
own graceful Mailer closure; worker interruption and final process termination do not introduce physical send cancellation into that API.

### Verify daemon coordination separately from mail execution

Suppose a client disconnects while the daemon is sending an invoice. A second client presents the
same request ID and content just as an operator asks the daemon to stop. The Mailer can send the
invoice correctly and still have no way to tell whether the daemon submitted the command twice.
The daemon owns that decision.

Use the [execution verification approach](0047-predictable-mail-execution.md#13-check-observable-java-behavior-against-the-accepted-specification)
in three bounded specifications. Check each owner and the points where shutdown depends on the other two.

| Specification | What the daemon must preserve |
| --- | --- |
| `DaemonAdmission` | Separate the right to receive a reply from the right to execute a command. While the identity is retained, only the original request can submit work. A duplicate cannot change the result. Losing a reply cannot authorize another send. Stop refuses original requests still awaiting admission and lets accepted work drain. |
| `DaemonMailerRegistry` | Coordinate construction and leasing per entry. Ordinary eviction must recheck eligibility. Removing an entry from lookup leaves the daemon responsible for pending construction and closing the resulting Mailer once, even if a replacement uses the same profile. |
| `DaemonShutdown` | Stop admission, preserve accepted work and known results under the existing drain policy, and account for outstanding replies and Mailer cleanup before clean shutdown. Repeated stops share the original budget. Distinguish normal completion, standalone termination and an embedded daemon still holding the instance lock. |

Keep the [Mailer side of the handoff](0047-predictable-mail-execution.md#where-the-cli-daemon-meets-the-mailer)
under ADR 0047. A command can finish after its client leaves. An interrupted wait for `Mailer.close()`
can end before cleanup finishes. Preserve those distinctions when joining the specifications.
Use Java replays for observable decisions and real process tests for channels, operating-system
locks, elapsed deadlines and process exit. The ledger remains bounded and in memory.

Review synchronization against each owner's obligations. For a private executor submission or
future completion under a daemon lock, establish what can run inline, what can re-enter and
whether returning depends on work that needs the same lock. For a potentially blocking retirement,
establish which other operations can still progress and how shutdown retains ownership.
Keep an existing arrangement when that reasoning and the tests support it. Private visibility alone
offers no guarantee. Do not extend an exception to application callbacks or Mailer decisions.

### Selector and message-value ownership (accepted 28 October 2026)

Daemon routing preserves the command model's ownership of message values, including values shaped like mode or instance selectors.
The accepted [ADR 0018 clarification](0018-cli-from-builder-contracts.md#daemon-selector-spellings-inside-values-accepted-28-october-2026)
permits model inspection for ambiguous selector-shaped input without builder execution, while retaining lightweight ordinary routing,
management, discovery and lifecycle operations. Existing request isolation, limits, help ordering and actual selector behavior remain.
The correction is implemented for unreleased 10.0.0; [#488](https://github.com/bbottema/simple-java-mail/issues/488) records development-branch delivery.

### Complete startup configuration (accepted 28 October 2026)

Starting an absent daemon preserves all supported SJM JVM settings supplied by the starting process, including named Mailer definitions,
their supported fields and locked counterparts. The normal loader owns property-name recognition; process launch must not maintain a
smaller independently selected catalog. Retain ordinary source precedence, validation and locks, and carry settings through the existing
child environment without putting secrets on its command line or configuration into discovery state.

The 1 November 2026 follow-up under [#488](https://github.com/bbottema/simple-java-mail/issues/488) includes value semantics. Ordinary blank JVM entries leave existing environment settings and locks in place.
A supported typed direct entry remains authoritative over inherited String defaults. Invalid values retain normal loader rejection instead of disappearing or becoming valid through arbitrary object rendering.
Transfer preserves schema interpretation and lower-source locks without executing application `toString()` methods for opaque values.

[Relay key lists](0048-tls-public-key-pinning.md) retain the loader's
exception for blanks. The child must resolve a blank declaration at its original priority and reject it if it wins.
Encode typed sets as semicolon-separated fingerprints. Reuse an authenticated connection only for the same
effective key policy, including all referenced destinations and locks.

Check unresolved named pin spellings before starting a new daemon. At that boundary the client
can still identify a setting and show the dotted form without revealing the pin list. A client
reusing an existing daemon continues to use that daemon's captured configuration.

The daemon captures defaults once at startup under [ADR 0003](0003-immutable-configuration-snapshots.md). Later clients' JVM properties do
not reconfigure a running instance, and acquire reuses that instance. Restart captures the complete desired configuration supplied by the
restarting invocation; it does not recover the old configuration from daemon state. Explicit request Mailer options continue through the
normal conflict policy and lock checks. [ADR 0029](0029-smtp-submission-failover.md) owns named definitions and their resolved route.

This corrects startup transfer under [#488](https://github.com/bbottema/simple-java-mail/issues/488) for unreleased 10.0.0. It does not add
live reload, per-request JVM configuration transfer or a new configuration protocol. The correction is implemented; the issue tracks
development-branch delivery.

### Expand argument files once (accepted 27 October 2026)

Expand `@argument` files once at the caller boundary before routing. Preserve the existing bounded expander's strict UTF-8 reading,
file/argument limits, nesting and cycle checks, quoting, simplified mode and caller-directory resolution, including nested files.
An escaped `@@literal` becomes the literal value `@literal`; a missing or unreadable file remains literal. Neither result becomes another
file lookup in the execution process, even when the daemon's directory contains a readable file with that name.

Use Picocli's `setExpandAtFiles(false)` for already-expanded requests. Distinguish raw-argument entry points from expanded execution internally:
direct raw calls still pass through the same bounded expansion boundary, while one-shot routing and authenticated daemon execution consume
their completed argument list without another expansion. Keep request working directories explicit; do not change process-wide state.

This correction preserves [ADR 0018](0018-cli-from-builder-contracts.md)'s option/value, help-order and repeated-call contracts. It adds no
application API, configuration switch or escaping syntax. The maintainer accepted it under
[#488](https://github.com/bbottema/simple-java-mail/issues/488) for unreleased 10.0.0. It is implemented; the issue tracks delivery.

### Inline argument-file comments (accepted 28 October 2026)

An unquoted comment completes any argument token already started, including a deliberately quoted empty value. The line terminator
must not join that token to the next line's first argument, regardless of LF, CR or CRLF spelling. Preserve quoted hash characters,
existing quoting and escapes, simplified mode, limits and one-time expansion through local and daemon execution. This clarification
is accepted under [#488](https://github.com/bbottema/simple-java-mail/issues/488) for unreleased 10.0.0.

## Recorded reasoning and evolution

| Evidence | What it establishes |
| --- | --- |
| [#488](https://github.com/bbottema/simple-java-mail/issues/488), [original maintainer response](https://github.com/bbottema/simple-java-mail/issues/488#issuecomment-1863920923) | The issue began with a batch-enabled CLI that would not exit. The response identifies the architectural limitation: separate processes cannot reuse their connection pools, suggesting a daemon as a separate enhancement. |
| [d240b3aa](https://github.com/bbottema/simple-java-mail/commit/d240b3aac20fb594b1885cc94916d405974aec6c) | Fixes ordinary CLI resource closure; that fix does not implement persistent execution. |
| [Accepted daemon plan](https://github.com/bbottema/simple-java-mail/issues/488), [c697bd2e](https://github.com/bbottema/simple-java-mail/commit/c697bd2ed07f02349cedf10709fcd23eb5e0c97f) | Implements the separate client/daemon design, explicitly dependent on immutable configuration rather than a parallel global configuration system. |
| [#488 completion comment](https://github.com/bbottema/simple-java-mail/issues/488#issuecomment-5391342420) | Confirms optional daemon use, named lifecycle operations, multiple isolated Mailer profiles, optional pooling and separate package-manager publication. |
| [Transport step](https://github.com/bbottema/simple-java-mail/blob/2653e804838e14e4b10291bdb9863b2d9a1ff67c/02_CLI_DAEMON_IMPROVEMENT_PLAN/phase-2-ipc-and-lifecycle/06-implement-unix-domain-sockets-with-fallback.md) | Explains capability-based socket selection, common authentication and refusing fallback around insecure state. Native pipe dependencies remain outside the chosen portable approach. |
| [Request-safety step](https://github.com/bbottema/simple-java-mail/blob/2653e804838e14e4b10291bdb9863b2d9a1ff67c/02_CLI_DAEMON_IMPROVEMENT_PLAN/phase-3-persistent-execution/12-add-concurrency-backpressure-and-request-safety.md) | Explicitly forbids retries that could duplicate SMTP-accepted mail and distinguishes reconnect observation from a new send. Durable retry needs a separately designed spool and identity contract. |

Java 17 was selected for the CLI because it supplies the local IPC/process APIs and an LTS baseline with the relevant Windows Unix-domain-socket support. The later library baseline is Java 11. Older #488 comments describing Java 8 library compatibility or broader service packaging describe an earlier stage; the [development guide](../DEVELOPMENT.md#java-version) defines the current baseline, while [#708](https://github.com/bbottema/simple-java-mail/issues/708) retains the deferred package-publication scope.

## Alternatives and consequences

Mailer tests alone cannot establish what happens to a duplicate request or a removed cache entry.
Putting every daemon interaction into the send model would couple process management to each SMTP
attempt. Dedicated models keep these decisions local at the cost of checking their handoffs explicitly.

Keeping only one-shot commands remains supported but cannot amortize startup or retain pools. Making every invocation use a daemon would change script lifecycle expectations, hence explicit opt-in. Reusing one Mailer for all commands would mix incompatible transport/security policies; one daemon per profile would avoid that mixing but multiply processes. The bounded in-process registry is the accepted compromise. These profile alternatives are architectural comparisons; the preserved sources do not establish that each received a separate formal rejection.

The protocol is intentionally separate from the internal generated CLI cache: local requests do not deserialize arbitrary Java/Kryo graphs. Authentication is necessary even on local transports because portable Java has no uniform peer-credential contract. It protects the per-user service boundary; it does not turn the daemon into a multi-user remote SMTP service.

The request ledger's guarantee is bounded by retention and daemon lifetime. The implementation prunes old terminal identities; do not interpret plan shorthand about one execution per session as an unlimited UUID archive. An old authenticated frame becomes stale, while a fresh invocation has a new UUID. The current client does not implement a transparent resend/reconnect loop after an execution response is lost.

Shutdown stops admission and drains within its daemon policy before retiring retained Mailers. Incomplete results can remain ambiguous, and bounded shutdown must not be described as proof of clean SMTP completion. The portable implementation does not establish that every OS/JDK release gate has been exercised; the historical transport evidence distinguishes local verification from hosted macOS validation; use the current CI results for release acceptance.

## Implementation anchors

- [DaemonBootstrap](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonBootstrap.java), [DaemonClient](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonClient.java), [DaemonProtocol](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonProtocol.java), [DaemonServer](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonServer.java)
- [CliMailerProfile](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/CliMailerProfile.java), [DaemonMailerRegistry](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/DaemonMailerRegistry.java), [RequestLedger](../../modules/cli-module/src/main/java/org/simplejavamail/internal/clisupport/daemon/RequestLedger.java)
- [ADR 0018: Builder-derived CLI](0018-cli-from-builder-contracts.md), [ADR 0015: Shared Mailer resources](0015-execution-views-and-transport-pooling.md)
