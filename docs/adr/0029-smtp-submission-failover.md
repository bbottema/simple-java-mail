# ADR 0029: Coordinated SMTP submission failover

- Status: **Accepted**.
- Decision date: 2026-10-07.
- Target: 10.0.0; connection-only initial scope accepted.
- Implementation: **Implemented and accepted for unreleased 10.0.0** under [#755](https://github.com/bbottema/simple-java-mail/issues/755). Current ownership, published pool dependencies and regression coverage live in the [architecture guide](../failover/architecture.md). Completing the issue does not release Simple Java Mail 10.0.0.
- Follow-up: [#922](https://github.com/bbottema/simple-java-mail/issues/922) implements the 2026-11-02 authentication clarification for the direct SOCKS path in unreleased 10.0.0.
- Amendment: [ADR 0047](0047-predictable-mail-execution.md) (2026-12-16) strengthens selection between visits and protection of retained participants.
- Amendment accepted 2026-12-21: [Failure evidence and retained ownership](#failure-evidence-and-retained-ownership) governs overlapping failures, pooled lease health, batch replacement and recheck ownership.
- Amendment accepted 2026-12-23: [Recovery between batch emails](#recovery-between-batch-emails) keeps a working route while the preferred pool is busy. Implemented under [#989](https://github.com/bbottema/simple-java-mail/issues/989).
- Amendment accepted 2026-12-31. [Concurrent connection evidence](#when-another-send-learns-something-new) applies to initial visits and later searches.
- Tracking: [#755](https://github.com/bbottema/simple-java-mail/issues/755).

## Context and decision drivers

Applications with a primary SMTP relay and an authorized failover should not have to write exception-driven recovery around every send.
Existing cluster selection and connection pooling do not provide that feature: acquisition stays with the selected registration.
The historical [#382](https://github.com/bbottema/simple-java-mail/issues/382) request was closed because automatic replay could duplicate
messages and there was insufficient failure evidence to decide safely.

The unreleased 10.0.0 branch now has structured submission receipts, recipient facts, cancellation, locks, sending limits and actual-send
diagnostics. Those foundations justify revisiting the problem, but a failed operation still does not prove a message was unsent.

The desired experience is ordinary synchronous/asynchronous Mailer sending with explicit eligible failover Mailers, independent of whether
pooling is enabled. Keep message construction, execution, transport ownership and server acceptance as separate concerns.

The maintainer's earlier server-specific-header use case is important to the failover design: a relay may need a particular header,
sender or signing configuration on every message. Its Mailer can also have application policy unrelated to an SMTP requirement,
such as copying maintainers whenever the failover Mailer is used. Treating components as transport configuration alone would discard those uses.

## Decision summary

On 2026-10-07 the maintainer selected **connection failover first**: try an explicitly configured failover destination when the primary cannot provide
a usable connection. Once provider submission invocation begins, failover cannot replay that email through another destination.
The separately configured same-destination retry contract is defined by [ADR 0030](0030-safe-bounded-mail-send-retries.md).
This applies to ordinary synchronous/asynchronous sends, with or without pooling. The architectural decisions below are accepted;
concrete signatures, property names and verification obligations are fixed in the implementation plan.

Failover handles failure modes, not capacity expansion. Preserve normal pool waiting and existing claim timeouts; a busy pool, executor
or sending-rate limiter does not trigger another destination. Pool sizing, clustering and load balancing own capacity management.
The immutable `FailoverPolicy` configures eligible failures and connection retry/reconsideration, not a capacity-spillover option.

The policy also owns any primary-connection retry, backoff and reconsideration rules. The maintainer prefers behavior emerging from
policy evaluation and minimal private attempt history, not a separate server-health/state-orchestration subsystem. This direction does
does not introduce another public health coordinator or exception-classification callback.

The default tries the primary connection once before considering an eligible failover Mailer; additional primary setup retries/backoff can be
explicitly configured. Backoff is per destination, not a delay imposed on the entire fallback chain. A working failover's sending flow is
unchanged by the primary's retry timing. Eligible later sends return to the primary after a usable connection is obtained there.

Primary reconsideration uses a configurable fixed interval by default, with optional increasing backoff capped at a configured maximum.
The accepted implementation defaults are one setup attempt, no retry delay and a 30-second fixed recheck interval. Increasing backoff is optional,
requires a multiplier greater than one and an explicit maximum, and never delays the working failover destination.

Mailers created by one factory share connection-failure history and coordinate primary rechecks for the same configured destination.
Separate factories remain independent, even when created from identical configuration snapshots. Sharing observations does not override
an invoking Mailer's failover permissions or give one Mailer ownership of another's operation, resources, cancellation or deadline.

With failover enabled, a simple batch can return to the primary between emails instead of finishing its entire remainder on the failover Mailer.
Finish the current email on B; after policy-permitted recovery establishes a usable A connection, move only the untouched remainder to A.
Keep the same iterator, operation, completion handle, cancellation control and overall deadline. This is a route change, not cancellation
or replay. An explicitly retained `withOpenConnection` scope remains pinned, and actual cancellation still stops the whole operation.

Automatic operational logging is the baseline notification mechanism, including when no observer is configured. A successful failover
submission works around an unresolved relay problem; it does not erase that problem or repair the primary. Log genuine setup failures
at ERROR, meaningful failover/recovery transitions at INFO and repeated unsuccessful rechecks at DEBUG.
Suppress duplicate incident messages across participating Mailers. Optional ordered connection-attempt history belongs in the existing
observer diagnostics, not a new failure handler or send-result wrapper. `MailSendDiagnostics.getConnectionHistory()` contains immutable
`MailSendConnectionStep` values; retain the first 63 plus the latest and report the omitted count. This limits reporting, not routing.

The website must explain how applications can handle later retry decisions through the existing observer and receipt APIs.
General mail-send retry policies were separate research under [#756](https://github.com/bbottema/simple-java-mail/issues/756) when
this failover decision was accepted. [ADR 0030](0030-safe-bounded-mail-send-retries.md) subsequently defines that implemented direction for
10.0.0. It does not expand #755's delivered connection-only scope: initial failover selects a destination,
then any eligible submission retries stay with that selected Mailer rather than reopening route traversal.

The maintainer selected a failover Mailer on the primary Mailer's builder, not a third resilient Mailer. The accepted shape is
`withFailoverMailer(Mailer failoverMailer, FailoverPolicy policy)`, returning the normal fluent builder. The failover Mailer and policy are configured
together; replacing or clearing that relationship replaces or clears both. Do not add a standalone `withFailoverPolicy(...)` setter
or a staged intermediate builder interface. Existing sync/async send entry points remain unchanged.

The Mailers are alternative destinations, not a template hierarchy. Resolve the original Email through the selected Mailer's own
ordinary defaults/overrides only. A's ordinary headers, BCC, signing settings and other template values do not carry into B. Configure shared behavior
on both Mailers, optionally reusing the same Email templates, or supply it on the Email itself. The selected Mailer's complete templates
participate; do not whitelist only relay-related fields. A failover-only maintainers BCC is a valid ordinary default.

This refinement on 2026-10-07 supersedes the earlier proposed third-Mailer composition and merged-template precedence. It adds no
defaults/overrides layer and preserves their established standalone replacement, additive, suppression and exact-message semantics.
The maintainer also accepted nested failover behavior and the shared-operation ownership boundary. If B has C configured as its failover Mailer,
delegating from A to B honors B's fallback to C under B's policy. Do not flatten B into an endpoint or ignore its own failover configuration.
The paired single-failover setter is retained; an array is not required to express this chain. A owns the logical operation, while each
Mailer's policy governs its own alternatives and the actual selected Mailer supplies its destination configuration.

The precedent is scoped ownership in existing clusters: the first registration establishes shared cluster pool settings, not every
participating Mailer's complete configuration. The analogous failover boundary is one owner for shared execution, not another public
send or executor admission at every nested Mailer. Failover Mailers from different factories, scoped lock ownership and named configuration are
accepted. Inspection remains specific to the Mailer called; the implementation plan records the concrete policy fields and canonical property names.

The primary owns its normal execution, coordination and connection resources. An application-supplied failover Mailer remains borrowed: closing
the primary does not close that failover Mailer, its executor or pool registration. Applications close supplied failover Mailers separately after their
users have drained. In the accepted refinement for property configuration, SJM-created private failover Mailers are owned by the primary and
closed after its admitted work and observer handoffs drain. Both forms participate in lifecycle accounting; reject new use during shutdown
and drain admitted use before disposal.

The maintainer accepted failover Mailers from independently configured factories on 2026-10-07. Reuse the actual Mailer and its captured snapshot,
resources and runtime ownership; do not reload or merge factories merely because one Mailer refers to another. Equal rate-group names
or configuration values in separate factories do not combine their histories. The maintainer subsequently accepted scoped locks with
centrally configurable, lockable failover relationships: mandatory message requirements survive fallback, while connection settings
remain with each approved destination. This restriction does not reinstate inheritance of ordinary Email templates.

The maintainer also accepted named Mailer configuration blocks resolved by the existing loader on 2026-10-07. Java, Spring and the CLI
can construct private failover Mailers from captured definitions without application-specific object registration. Names identify independent
configuration definitions, not Spring beans or process-global live Mailers. Supplied instances still use the paired Java setter and
retain borrowed ownership. Canonical names are `simplejavamail.failover.*` and `simplejavamail.mailers.<name>.<existing-tail>`,
with `simplejavamail.locked.` equivalents. Named settings do not inherit ordinary root settings.

## Accepted locked configuration and approved failover Mailers

The maintainer accepted this decision on 2026-10-07 after comparing the alternatives below. It settles lock ownership, not the remaining
route-reference syntax, which was subsequently settled in the implementation plan. Implementation remains under review.

The lock contract is recorded in [ADR 0025's accepted addendum](0025-factory-scoped-locked-configuration.md#accepted-addendum-delegation-to-approved-failover-mailers-2026-10-07).
This ADR owns the failover-specific alternatives, ownership matrix, route representation and execution consequences.

Application developers may receive centrally supplied properties that they cannot reasonably change. They should be able to use an
approved failover without writing their own recovery orchestration or discovering during an outage that a mandatory archive copy vanished.
Put the additional validation in SJM and the route configuration with its owner, rather than requiring every application to reconstruct it.

### Decision matrix

| Alternative | Behavior during A-to-B fallback | Benefit | Decision and cost |
| --- | --- | --- | --- |
| Carry every A lock unchanged | B must satisfy A's locked host, credentials and message settings. | One strict rule. | Rejected: a locked hostname effectively prevents a different relay, leaving developers unable to use failover without changing centrally supplied configuration. |
| Apply only B's locks | A's restrictions disappear when B is selected. | Independent Mailers and simpler implementation. | Rejected: an outage could silently remove an archive BCC or onward-TLS requirement; every shared restriction must be duplicated and kept aligned. |
| Preserve message locks and keep connection locks with their destination | Message requirements survive while B supplies its own connection configuration. | Useful failover and meaningful ownership. | Insufficient alone: attaching an arbitrary failover could bypass a centrally selected relay. |
| The same scoped ownership with centrally configurable, lockable failover relationships | An explicitly approved alternative can submit while applicable mandatory message requirements remain binding. | Convenient sending with predictable restrictions. | Accepted: SJM performs more validation, and the configuration owner supplies compatible destinations and permitted relationships. |

These alternatives do not become public modes. Use one ownership rule, without a lock-propagation enum, an ignore-locks switch,
a third Email template or a general-purpose compliance evaluator.

### Ownership and conflict handling

| Setting | Accepted ownership |
| --- | --- |
| Host, port, credentials and proxy | The actual selected destination retains its own values and locks. Selecting B does not mutate A or require B to have A's hostname. |
| Connection TLS and certificate verification | Each approved destination retains its own configuration and locks. A company requiring TLS on every route must configure and lock it on every route. |
| Mandatory message requirements, including archive BCC and onward REQUIRETLS | The initiating Mailer's applicable message locks remain binding through fallback, together with the locks of participating failover Mailers. |
| Ordinary Email defaults and overrides | Only the selected Mailer's templates apply to the original Email, followed by the applicable lock checks. |
| Execution, cancellation and overall deadline | The initiating Mailer remains the owner, including its applicable operational locks. |
| Permitted failover relationship | A captured named configuration reference can be supplied centrally and locked against conflicting changes, including unapproved nested alternatives. Final property spelling and converter details belong in the implementation plan. |

For A-to-B-to-C, preserve the mandatory message requirements of A and B when C submits, as well as C's own locks. Direct B-to-C calls
do not acquire A's locks. These are restrictions within the existing governance mechanism, not inherited ordinary templates or a merged
factory snapshot. Resolve each selected path from the original Email; do not carry a previous email's route-specific requirements into
later batch emails after returning to A.

Keep [ADR 0025](0025-factory-scoped-locked-configuration.md)'s value semantics: equal parsed values are compatible, conflicting fixed
values are rejected, and required recipients remain in the actual envelope using the existing additive rules. Do not silently prefer A's
lock over B's, suppress a restriction, or use a configuration conflict as a reason to try another relay. Clearing or suppressing ordinary
Email templates cannot remove these requirements. Exact/protected bytes remain authoritative; reject incompatible combinations rather
than rewrite content. Ordinary, unlocked failover configuration remains available without a separate approval service or workflow.

Keep the failover relationship configurable and lockable through the existing configuration mechanisms. Resolve named references from
the immutable captured configuration; a locked relationship must protect the resolved permitted alternative and its nested relationships,
not just compare its display name. Reject conflicting replacement or clearing through Java customization and unapproved nested alternatives.
Do not invent a hostname-only trust check, implicit Spring bean lookup or merged factory identity. Centrally supplied locks are still local
configuration restrictions, not a security sandbox; source precedence remains unchanged and application code can deliberately construct
an independently configured factory.

Connection security is explicitly configured per approved destination. Do not reinterpret a locked transport strategy as a minimum
security level, assume another strategy is equivalent, or disable verification when moving to a failover. The independent authentication
and certificate-failure opt-ins authorize trying that failover Mailer; they do not weaken its checks. Central configuration that requires TLS
everywhere must provide it on every eligible destination, including nested failover Mailers.

Detect known incompatibilities when composing/building the configured Mailers; retain send-time checks for facts available only then.
Errors must identify the conflicting properties, explain that they are managed through `simplejavamail.locked.`, and tell the application
developer when the configuration owner must supply a compatible failover. Do not present removing company locks as the normal remedy.
SJM cannot guarantee usable failover when the supplied configuration forbids every available alternative.

### Use case: centrally supplied primary, failover and mandatory archive copy

The platform team supplies A and B with different fixed hosts and credentials, their required TLS settings, and a locked relationship
permitting A to use B. A also requires an archive BCC through its locked message configuration. B may have its own ordinary maintainer BCC.
When A is unavailable, B can submit with the mandatory archive recipient still present and its own ordinary maintainer copy included.
Neither selecting B nor suppressing ordinary templates removes the archive requirement. The maintainer copy retains its normal
suppression and exact-Email boundaries, and neither copy is a guarantee of delivery.

If B has a conflicting mandatory message value, report the incompatibility before submission instead of quietly choosing one lock.
The configuration owner must supply a compatible route; application developers keep using the ordinary send API. Include this scenario,
the ownership matrix and the distinction between ordinary templates and mandatory message requirements in the implementation's public
documentation. No new property syntax is established by this example.

## Accepted credentials and certificate-verification choices

The maintainer selected two independent policy opt-ins on 2026-10-07: permit failover use after an authentication failure, and permit failover
use after a certificate-verification failure. Both are disabled by default. Enabling one does not enable the other. The implementation uses
`withFailoverOnAuthenticationFailure` and `withFailoverOnCertificateVerificationFailure`, with corresponding
`simplejavamail.failover.onauthenticationfailure` and `simplejavamail.failover.oncertificateverificationfailure` properties.

A [confirmed relay key mismatch](0048-tls-public-key-pinning.md#apply-each-destinations-pins-and-the-existing-certificate-failure-policy)
uses the certificate-verification permission. Each destination enforces its own pins. An unsupported pinning
requirement or configuration conflict stops routing.

The [pinning construction rule](0048-tls-public-key-pinning.md#require-compatible-socket-factory-fallback)
rejects provider/factory combinations that can discard a TLS rejection during an internal retry.
An internal retry's later connection outage must not replace the permission required by the original
verification failure. The construction refusal itself cannot authorize failover.

The maintainer accepted the same authentication permission for known SOCKS proxy credential rejection on 2026-11-02. The direct SOCKS
connection preserves that rejection as typed authentication evidence through provider and pool wrappers. The existing setting remains
disabled by default; permitting certificate-verification failover does not permit a proxy login rejection. Preserve this distinction in
cached failures and apply each invoking policy independently. Invalid protocol replies are not evidence of rejected credentials.

No permission means no fallback for that failure category, and permission to use a failover must never mean disabling its checks.

The reason is operational predictability, not a claim that every authorized failover is insecure: switching relays can change latency,
throughput and downstream behavior while hiding a configuration problem. Report the primary failure so the application can fix it.
Explicit failure-driven failover can still change performance; the contract makes those route changes intentional and diagnosable.
An opt-in similarly authorizes different routing without guaranteeing identical performance. Retain the primary failure and selected
failover in bounded attempt history even if sending succeeds. A catch-all configuration-failure switch must not also permit bypassing
locks, malformed-message checks or incompatible local configuration.

Distinguish a known credential or verification rejection from an actual network outage during setup. Do not infer availability merely
from an authentication/TLS exception category or its message; missing classification is not permission to continue to another relay.
Cached failures retain every relevant category until usable recovery. Apply the invoking policy's matching permissions together.
Shared failure history must not make a strict policy silently skip authentication/certificate failures as though they were ordinary outages.

### SMTP and SOCKS authentication share one permission (accepted 2026-11-02)

The maintainer confirmed that `withFailoverOnAuthenticationFailure(...)` covers known credential rejection by either the SMTP server or
the SOCKS proxy during connection setup. Its default remains `false`: either rejection stops failover. Setting it to `true` permits
another explicitly configured, eligible route. There is no separate proxy-authentication flag. This gives callers one consistent choice
when a route requires both proxy and SMTP logins, without making a rejected password look like an ordinary outage.

The selected destination still uses its own credentials and TLS requirements, and applicable connection and message locks remain in
force. The independent certificate-verification permission and the prohibition on failover after submission invocation are unchanged.
Unknown failures do not acquire permission merely because authentication-failure failover is enabled.

The former bridge could lose the proxy's rejection cause across its local socket connection. The [direct SOCKS connection](0043-direct-authenticated-socks-sockets.md)
retains structured authentication evidence for the failover classifier on that connection. Cached observations retain the failure category
and use the invoking policy's matching permission.

### Use case: the primary relay's certificate expires

An application normally sends through its company's primary relay. Operations has also configured an authorized failover relay with a
valid certificate and its own credentials. The primary's certificate expires during a renewal incident.

The application has opted into failover use for certificate-verification failures, but has left authentication-failure fallback disabled.
The primary fails verification before submission. The send can then use the failover Mailer only after it independently passes verification and
all applicable security, routing and locked-setting checks. The email is submitted once through that usable connection.

The application can keep sending during the incident without accepting the expired certificate, disabling hostname checks or weakening
TLS. Authentication rejection still stops the operation because that separate option was not enabled. If no eligible failover Mailer can pass
the required checks, the operation fails normally; this is not a promise that the application cannot fail or that mail will be delivered.

Retain the primary certificate failure and actual selected failover destination in bounded attempt history even on success. Automatic operational
logging makes the incident visible without requiring an observer; the optional observer/audit path provides programmatic detail.
A successful failover submission does not repair the certificate or establish final mailbox delivery.

Include this scenario in the website failover guide, with both opt-ins explained independently, illustrative output and the default-stop
behavior. API examples use the policy methods recorded in the implementation plan.

## Final boundary decisions (2026-10-07)

These decisions complete the architecture. The [implementation architecture](../failover/architecture.md) describes policy names,
attempt-history signatures, retry intervals/counts, registration identity, traversal and lifecycle mechanics. They implement the agreed
ownership and safety boundaries rather than introduce new routing behavior.

### Failure modes, not capacity expansion

[ADR 0045](0045-capacity-signals-for-pull-based-dispatch.md) defines passive capacity checks. They use the caller's recovery permissions without starting a recheck. [ADR 0047](0047-predictable-mail-execution.md#10-freeze-membership-and-reconsider-room-at-each-selection) freezes the identities in a cluster on its first selection. The order in which those members had room can change.

Whenever the traversal needs another candidate, ask the pool to choose among the remaining eligible identities using current room and recovery permissions. Suppose A fails during setup. In the meantime B fills up and C becomes free. Let the configured strategy select C before preparing mail for B. If every eligible member is busy, ordinary sends and initial acquisitions wait within the remaining budgets. With zero wait, report capacity failure immediately. A batch that already has a usable connection follows the [recovery rule between emails](#recovery-between-batch-emails). Once destination-specific preparation starts, keep that visit pinned even if room changes. Pinning identifies the destination. It gives the send [no priority over other borrowers](0047-predictable-mail-execution.md#progress-when-borrowing-a-connection).

A selector already waiting in that cluster must also reconsider a member when its recheck becomes due. Only the operation that obtains the recovery visit can perform that recheck. When a recorded failure requires the caller to stop, capacity observation and routing must honor that restriction across the current group, regardless of iteration order.

A retained batch pins membership when it first enters a cluster. Between completed emails the strategy can choose a different original member using current availability and permissions. Replacing a registration, even with the same Session, cannot add it to the batch. An open-connection callback stays pinned.

The recheck remains due at its original time, even if inspecting a fallback takes time or the fallback closes during inspection.
For example, when a primary becomes eligible after two seconds, a selector with a three-second budget can still try it if the
fallback check finishes after two seconds. A listener must keep following the primary's recovery when a fallback disappears.
The [pool selection boundary](../concurrency/06-pool-claims-and-leases.md#before-a-claim) also keeps a slow Session lookup
in one cluster from blocking the shared load balancer for another cluster.

Preserve ordinary pool waiting, claim timeouts, executor admission and sending-rate behavior. An occupied pool or an expired wait for
its capacity is no evidence that its SMTP server failed. Neither permits starting a new failover stage or redirecting a pinned visit.
Pooling, cluster management and load balancing own distribution within the current group.

A real connection-creation or health failure encountered through a pool can still qualify for failover. Distinguish that evidence
from all connections simply being in use; a generic claim-timeout wrapper cannot make the distinction for us. Existing cancellation
and total-deadline expiry stop the logical operation. Do not start another route to evade them.

Capacity pressure does not create an outage observation, extend failure backoff or prolong failover eligibility after recovery.
Previously recorded genuine failure can still explain an eligible alternative under the agreed recovery policy; a busy pool alone
cannot establish that condition. A usable primary is preferred again under its normal pool and rate behavior.

### Practical failure classification

The accepted conservative fallback is for genuinely opaque causes, not permission to leave ordinary SMTP outages unsupported.
Reliable automatic failover for common failures is a release acceptance criterion. The managed Angus integration and supported pool
paths must preserve enough connection-stage and cause information to satisfy it, adding narrow internal/upstream evidence where
existing wrappers lose the distinction. Do not copy SMTP sequencing or infer the cause by matching exception messages.

| Failure observed before provider submission invocation | Required handling |
| --- | --- |
| DNS resolution failure, refused/unreachable connection or connection-establishment timeout | Permit the next eligible failover destination under the configured policy. |
| Timeout, EOF/reset or connection loss while waiting for the greeting or completing connection setup | Classify the actual setup failure and permit failover when it is an availability problem, without overriding known authentication/security facts. |
| A reliably identified temporary service-unavailable response during connection setup | Permit failover; preserve the response stage rather than treating every 4xx as equivalent. |
| Failed pooled-connection health/replacement work caused by those outages | Preserve the underlying connection evidence and apply the same policy as direct acquisition. This is not ordinary pool saturation. |
| Authentication rejection or certificate/identity-verification failure | Keep the two independently configured permissions, both disabled by default. A generic TLS handshake failure is not automatically a certificate failure. |
| Invalid local configuration, lock conflict, message-preparation failure or an unmet required capability | Stop; do not weaken the requirement or disguise the defect as an outage. |
| Genuinely unclassifiable provider/custom-hook setup failure | Stop with a useful explanation and retain the underlying failure. Do not make this the routine result for the supported stack's ordinary outages. |
| Cancellation, expired total deadline, shutdown or interruption | Stop the operation; do not move to another destination. |

Classification remains an implementation responsibility, not another public enum, exception predicate or setting users must configure.
Preserve the existing independent authentication/certificate permissions. There is no catch-all opt-in for unknown failures.

The implementation plan must include a source/evidence map and deterministic direct, pooled and clustered tests for the common failure
rows, including failed replacement of an established connection. A broken classifier that turns these into unknown failures blocks
completion of the feature. Show authentication/certificate opt-ins working and remaining independent, as well as honest stopping for
opaque third-party failures. Do not claim that arbitrary provider implementations expose facts they do not provide.

This is an accepted coverage obligation, not a claim that those tests or connection classifications already exist.

#### AUTH wrapper outage evidence (accepted 1 November 2026)

For the managed Angus transport, an authentication wrapper does not establish credential rejection when it wraps the exact response-read
failure already observed during connection setup. Retain narrowly typed provider-owned evidence for a setup-time 421, EOF/reset or read
timeout, together with the original Angus exception chain. That observation permits ordinary availability failover without enabling the
authentication-rejection option. Apply it at the physical connection boundary for both direct and pooled acquisition.

Only the identified synthetic authentication wrapper receives that interpretation. Independent authentication-rejection evidence,
certificate/identity failures, unresolved cleanup and operation stops retain their existing precedence and permissions. Do not match
exception text or give arbitrary nested socket exceptions precedence over authentication failures. [#755](https://github.com/bbottema/simple-java-mail/issues/755)
tracks this correction for unreleased 10.0.0.

A caller-supplied Session using the ordinary Angus transport is not automatically replaced with the managed transport. Its unmarked
authentication wrappers retain the conservative authentication-failure interpretation and existing explicit opt-in. Preserve that Session,
its provider and its factories; this correction adds no provider SPI and does not claim to recover facts an arbitrary provider has not supplied.

### Inspection and offline preparation stay specific to the called Mailer

These are the original single-target operations. The [December amendment](#inspecting-configured-delivery-routes)
adds explicit route inspection and a check for a common envelope.

| Call on Mailer A | Meaning with failover configured |
| --- | --- |
| Configuration accessors, including Session/server/operational/governance getters | A's configured values and resources; never whichever destination happened to be used most recently. |
| `validate(email)` or `rehearse(email)` | Prepare using A's rules and Session without selecting an online route or preparing every alternative. |
| `testConnection()` or a targeted probe | Inspect A's configured endpoint. A successful connection elsewhere cannot turn A's diagnostic into a success. |
| Actual-send diagnostics | Report the selected submission destination and the agreed bounded attempt history for that logical send. |

Do not repeatedly read attachments or render/sign an email for every destination merely because failover is configured. An unavailable
or incompatible unused alternative must not make a primary-only rehearsal fail. Existing no-SMTP rehearsal and targeted-probe contracts
remain intact; inspection does not predict which destination a future send will select.

Calling B's rehearsal directly describes B as an independent Mailer. A's mandatory message locks additionally apply
when A delegates to B. Reject known route conflicts during construction and message-dependent conflicts before submission.

### Inspecting configured delivery routes

Accepted 27 December 2026. Local inspection is implemented under [#1001](https://github.com/bbottema/simple-java-mail/issues/1001)
and explicit network diagnostics under [#1002](https://github.com/bbottema/simple-java-mail/issues/1002).

A primary Mailer can send an invoice to the customer and a mandatory archive. The failover Mailer can also add a copy
for Operations. A dispatcher needs to see both possibilities before it decides how to spend a shared allowance.
An administrator diagnosing the failover relay needs its own answer even while the primary works.

Capture the configured cluster registrations and explicit failover stages reachable from the initiating Mailer.
Include busy members and destinations awaiting recovery. Use the registration and its path through the configured
relationships as the identity. Two accounts on the same host can prepare different envelopes. Inspecting the routes
leaves the load balancer, pool occupancy and recovery history alone. A route that cannot be inspected, including a
retired registration, contributes an explicit finding. Never substitute a later owner of the same Session.

For Email input, start each route from the original Email. Apply the [ownership matrix](#ownership-matrix),
including mandatory message locks along that path. This accounts for a copy that direct rehearsal on B could miss.
Keep each result independent. The [common envelope](0014-send-time-rehearsal.md#preview-delivery-before-preparing-content)
requires complete agreement on all delivery instructions, including sender choice and ordered recipient preferences.
The [explicit diagnostic inputs](0020-dedicated-smtp-connection-diagnostics.md#the-input-determines-the-question)
let an administrator test the same addresses on each relay.

Membership, settings and server replies can change between checks. Only the actual send selects its destination.
Reserving a connection while the application decides would occupy capacity and limit failover. Enforcing a previous
snapshot would also turn a legitimate route-specific copy into a send failure. Applications that require consistent
delivery must configure every eligible route accordingly. A snapshot neither pins a destination nor imposes a
matching requirement on a later send.

## Decision

### Coordinate one logical send

Opt in by attaching an explicitly configured failover and its policy to the primary's builder. The built primary is the resilient Mailer;
do not require a third wrapper, a `withPrimaryMailer(...)` setter or post-build mutation. Ordinary sync and async sends remain unchanged.
Keep primary/failover destination selection separate from the policy's failure-handling rules. A standalone relay is a one-candidate group.
Preserve configured load balancing within a group. Each Mailer can have its own failover/policy pair, including B's configured fallback to C.
Do not require a parallel public SMTP-profile builder merely to repeat configuration already expressible on Mailer.

Keep one Mailer-owned routing coordinator, one operation, one cancellation/deadline budget and one finite traversal budget. Supporting
pool libraries supply candidate selection and exclusive leases, not independent SMTP retry policies. Failover use is not implemented by
catching A's public send failure and starting B's public send. Reuse the controlled pre-submission path and do not create another physical
pool around existing pools. The initiating primary owns the operation; the selected Mailer supplies its configuration and resources.
Using B's configuration and failover policy does not mean repeating its complete public send pipeline or resetting the overall budget.

Visit a captured registration at most once per pass. Repeated setup attempts within a visit use the configured count and delay.
A replacement under the same key or Session has a new identity and cannot enter that pass. Keep load balancing in the pool.
Reconsidering room preserves the [remaining pool time](0015-execution-views-and-transport-pooling.md#how-pool-time-counts) and consumes no additional connection attempt.

### Accepted nested failover behavior and shared-operation ownership

With A configured to use B, and B configured to use C, A's policy governs fallback from A to B; B's policy governs fallback from B to C.
Do not overwrite B's policy with A's, skip B's configured failover Mailer, or treat B as a transport-only profile. Reevaluate the relevant policy
against classified connection facts at each boundary. Direct calls on B retain B as their initiating Mailer.
For [recovery between batch emails](#recovery-between-batch-emails), the proposed route determines which earlier policies still apply.

If A and B share a cluster, its pinned candidates get one visit in this pass. B still decides whether the failures observed there permit moving on to C. Keep the distinct causes from attempted connections and cached skips. An outage at the last member must not hide an earlier refusal that B will not bypass. The [capacity view](0045-capacity-signals-for-pull-based-dispatch.md) makes the same decision without connecting, changing the load balancer or starting a recheck.

All stages still belong to one logical send. The initiating Mailer owns execution, admission, terminal observation, cancellation,
completion and the remaining overall deadline. Nested setup attempts share the operation's finite traversal budget. They cannot reset
the deadline, revive stopped work, multiply independent retry loops or continue failover traversal after provider submission invocation has begun.
Reject cyclic failover configurations clearly; explicit bounded connection retries are distinct from following a cycle.

#### When another send learns something new

**Accepted 31 December 2026.** During initial routing, judge each visit using the facts
available when that visit makes its decision. If another stage uses the same cluster, apply
that stage's own permissions to the failures and cached skips this pass observed. Do not
rescan previously visited members for incidents that arrived after their decisions.

Suppose A and B share a cluster. A allows continuing after a login refusal, but B would stop
before trying C. This send finds A unreachable. While it tries B, a different send records
a login refusal at A. If B is unreachable too, the first send may try C. A new search can
see the refusal and stop. If the first send had already observed the refusal, B would have
to honor it even if a concurrent connection had since succeeded.

Revisiting every earlier member would make an in-flight decision depend on another send
and would still leave a point after which new evidence cannot affect it. A retained batch
has a [fresh decision between emails](#recovery-between-batch-emails). Keep that check and
its existing rules for the proposed route.

#### Ownership matrix

In the first two columns the application sends on A; in the last it sends directly on B. The named destination actually submits the email.
These are the accepted and implemented design semantics under #755. Synchronous calls use their caller's thread rather than an async executor.

| Concern | A sends through B | A sends through C via B | B sends directly through C |
| --- | --- | --- | --- |
| Async executor and admission queue | A | A | B |
| Terminal observer and completion | A | A | B |
| Cancellation and overall deadline | A | A | B |
| Fallback permission and timing | A's policy for A-to-B | A's policy for A-to-B; B's for B-to-C | B's policy for B-to-C |
| Email defaults/overrides and envelope preparation | B | C | C |
| Credentials, TLS, proxy and provider settings | B | C | C |
| Message/recipient sending rules and destination resources | B | C | C |
| Shared pool settings, when clustered | First registration in B's selected cluster | First registration in C's selected cluster | First registration in C's selected cluster |
| Execution/deadline locks | A | A | B |
| Connection-setting locks, including TLS | B | C | C |
| Mandatory message locks | A and B | A, B and C | B and C |
| Locked failover relationships | A-to-B restriction | A-to-B and B-to-C restrictions | B-to-C restriction |

Exact Email retains its ordinary-template bypass. All nested routing uses the initiating operation's remaining budget; neither a
child policy nor a route change resets it. Applicable message locks are cumulative restrictions, not ordinary template inheritance;
conflicting fixed values reject the configuration. Named references protect the captured permitted relationships; final property spelling
remains an implementation-plan detail. Failover lifetime follows the supplied/private distinction below, without changing operation ownership.

The public failover walkthrough must contain one canonical ownership matrix of this form. Sending/configuration guidance, the field
guide and Javadocs should link to it or explain their relevant rows rather than introduce conflicting versions of the ownership rule.

This follows the ownership principle recorded in [ADR 0015](0015-execution-views-and-transport-pooling.md). Current
[cluster registration](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchTransportEngine.java)
retains the first settings, and [BatchSupport](../../modules/batch-module/src/main/java/org/simplejavamail/internal/batchsupport/BatchSupport.java)
warns when later settings differ. That is evidence for scoped shared-resource ownership, not evidence that nested SMTP failover exists today.
The rule must be explicit in public Javadocs, examples and concurrency documentation, rather than described as selectively ignoring a Mailer.

### Independent selected-Mailer templates

Resolve each candidate against the original supplied Email using only that candidate's own governance. If B is selected, do not feed it
an Email already resolved with A's defaults/overrides and do not merge A's templates with B's. Primary and failover are alternatives,
not parent and child. For an ordinary single value, keep the established order:

```text
selected Mailer override -> supplied Email -> selected Mailer default
```

There is no cross-Mailer precedence or inherited shared base. Configure common behavior independently on both Mailers, possibly using
the same Email template. Reusing a template does not create a new inheritance mechanism. Absence and explicit false retain their meanings.

| Value shape | Existing selected-Mailer contract |
| --- | --- |
| Single or compound value | Use the precedence above; retain the field's existing whole-value boundary rather than recursively merging signing/DSN configuration members. |
| Headers | Combine distinct keys from the selected Mailer and supplied Email. For a conflicting key, the higher-priority contribution replaces the complete value list. |
| Recipient, attachment and embedded-image collections | Retain additive behavior in the established override, supplied, default order, using only the selected Mailer's templates. Preserve intentional repeated occurrences. |
| Recipient-specific settings | Preserve the scope rules in ADR 0001; fallback does not replace an explicit recipient certificate or notification preference with an Email fallback. |

No field filter limits this to SMTP-required configuration. The selected Mailer can contribute BCC recipients, bodies, headers,
attachments, sender details, signing configuration and other fields already participating in Email governance. Only the selected path
contributes ordinary templates: neither an unselected failover nor an unsuccessful candidate leaks its ordinary defaults/overrides into
the actual submission. Applicable mandatory message locks are retained separately under the accepted restriction boundary.

The submitted Email's default/override suppression, including per-property exclusions, applies to the selected Mailer. Suppression flags on
templates do not introduce a separate nested policy. Repeated template setters and clear operations retain their standalone meanings:
an explicit defaults template replaces that Mailer's property-derived defaults, and clearing it restores that Mailer's snapshot defaults.

Resolve the selected Mailer's property-derived or explicitly supplied template once. Choosing B does not also apply A's snapshot defaults,
even if both came from one factory. Do not deduplicate recipients by address or attachments by value, and do not add a cross-Mailer
template-provenance system merely to undo duplicated governance. Ordinary template replacement behavior remains unchanged.

Resolve each candidate from the original Email and the selected path's templates. Failed connection setup discards that candidate's
effective configuration; B is never prepared from A's effective Email. Perform content conversion and signing for the selected usable
connection, without attachment reads or MIME serialization merely to evaluate failed connection candidates. Validate the effective
configuration and determine the intended envelope before its sending-allowance reservation; the selected Mailer's extra BCC must
participate in ordinary envelope resolution. Any resulting BCC recipient must be included in recipient cost, locks, receipt facts and
normal rejection handling; do not count the header/model list instead of the actual resolved envelope.

Apply the accepted scoped locks after selected-template resolution: retain the originating and participating failover Mailers' mandatory
message requirements, with connection settings governed by each approved destination. A conflict is not a connection failure to
route around. Exact Emails keep their ordinary-template bypass and authoritative bytes; a failover header or ordinary BCC
default must not silently rewrite them. Prebuilt signed/protected bytes likewise retain their existing preservation boundaries.

#### Concrete use case: copy maintainers only when the failover Mailer is used

Primary A and failover B each configure the same archive BCC and application header. A also configures its own account header; B
configures its account header and a default BCC to maintainers. The archive copy is shared because it was configured on both Mailers,
not because B inherits A's templates. If this ordinary archive default is configured only on A, it is absent during fallback to B.
This example uses composed Email without default suppression or an explicit recipient-envelope override. Those existing controls retain
their meaning; a failover BCC is an ordinary template contribution, not an unsuppressible lock. Mandatory recipient inclusion remains ADR 0025's domain.

| Actual selected path | Effective headers | Additional envelope recipients |
| --- | --- | --- |
| A selected | A's configured application header and account header | A's archive BCC |
| A falls back to B | B's configured application header and account header | B's archive BCC and maintainers BCC |
| Return to A between batch emails | Shared application header and A's account header | Archive BCC; no leftover maintainers BCC from B |

For a one-recipient business email, the B submission consumes one message attempt and three recipient attempts when those two BCC
contributions each contain one address. It is one submission of the email, not a separate incident-notification message. A's unused
reservation is released after its failed setup; B is charged under B's applicable rules when its provider is invoked.

The maintainer copy carries the actual message content. It is not a durable alert or a promise of delivery, and an added BCC can change
authorization, encryption-key requirements, quota use and partial-rejection behavior. Retain normal failure semantics if a configured
recipient is rejected; do not silently remove the copy to make the send appear successful. Automatic incident logging remains available
independently of this optional message-policy use case.

#### Relationship to existing cluster behavior

The selected member must own ordinary templates even when failover is disabled. Source history places the regression in commit
`349cd24efc5db72194632cd3c365d9a6aba439d6`, first included in 8.0.0: preparation moved before selection, so the invoking Mailer's templates
could leak into another member's submission. The same path remains in 9.3.5. This is a source-history finding, not a claim that historical binaries
were rerun. [#757](https://github.com/bbottema/simple-java-mail/issues/757) restores the documented server-specific-template behavior behind
[#383](https://github.com/bbottema/simple-java-mail/issues/383), independently of enabling #755. No maintenance backport is included.

Select first, then prepare the original Email with that destination's governance. Never pass one candidate's ordinary-template result into another.
Applicable message locks still accumulate. Document the changed released behavior in migration notes; do not describe the regression as an
intentional ownership rule or preserve it merely for compatibility.

### Session ownership boundary accepted on 2026-10-12

The 2 November 2026 rehearsal follow-up under #709 retains an independent receiver-owned preparation context under ADR 0014. Sending Session ownership can retire after its existing drain/cleanup boundary without waiting for offline preparation. Reusing the sending Session cannot change an old Mailer's subsequent validation or previews. This does not select a failover destination for rehearsal or change supplied-Session ownership.

Reject building a second live Mailer with an already owned Jakarta Mail Session or its Properties object, even across factories. Sharing previously allowed another constructor to replace the conversion/governance owner used by ordinary pooled sends. Reserve an exact ownership token atomically before any Session configuration or pool registration. Rejected construction must leave the first owner untouched.

Retire only that token and converter after required construction rollback succeeds or graceful shutdown has fully drained its work and resources. Starting shutdown does not release ownership; unresolved cleanup keeps it reserved. Independent Sessions with independent Properties remain supported, as does reuse after successful completed shutdown. Document the restriction against released Session-sharing usage in migration notes. This deliberately chooses the smaller ownership boundary rather than introducing separate conversion, pool-registration and lifecycle contexts solely to preserve simultaneous Session sharing. See the [concurrency contract](../concurrency/06-pool-claims-and-leases.md#session-ownership-before-registration).

### Accepted failover lifetime: supplied instances are borrowed, private instances are owned

The maintainer accepted this refinement on 2026-10-07. It supersedes the earlier blanket statement that every failover is borrowed;
the original rule remains unchanged for application-supplied instances.

| How the failover Mailer was obtained | Ownership and shutdown |
| --- | --- |
| Application supplies an existing Mailer through `withFailoverMailer(failoverMailer, policy)` | Borrow it. Closing the primary leaves the failover Mailer, its executor and pool registration usable. The application closes the failover Mailer separately after all its users drain. |
| SJM constructs a private failover Mailer from a named configuration | The primary owns it. Closing the primary drains its admitted work and observer handoffs, then closes its private failover Mailers and their owned resources. |

The primary retains ownership of its normal execution, coordination and connection resources. Apply the same distinction at nested links:
close privately constructed descendants, but do not cross into application-owned borrowed Mailers merely because they are reachable.
No new factory `close()` contract or public resource-manager object is introduced; the factory still owns no Mailer resources.

Fallback use participates in each retained Mailer's lifecycle. B beginning shutdown rejects new uses and drains admitted ones before disposing resources. A's queue and terminal observer govern an operation initiated on A. B supplies its own connection resources, sending rules, templates, failover policy and applicable checks. Its queue and observer govern direct calls on B.

If C is reached through B, an executor handoff can keep all three Mailers active. A blocking close of **any** retained participant from that call would wait for itself. Protect the full set until that dependency ends, including during retry, inline execution and rejection. Unrelated Mailers remain independent. [Retained participation](0047-predictable-mail-execution.md#8-support-borrowed-executors-under-explicit-conditions)

Named definitions are not automatically shared singleton Mailers. Each primary owns only the private instances constructed for it;
sharing a live failover remains explicit through the Java API. Keep factory/destination histories and explicitly shared sending allowances
under their existing owners: constructing another private instance must not reset relevant history or multiply configured allowance.
Do not confuse reuse of an immutable definition or runtime history with shared ownership of connections/executors.

Spring's default Mailer destruction and normal CLI cleanup must close privately constructed descendants through that owner. User-provided
Spring beans remain borrowed, with their existing lifecycle declarations. Roll back privately created resources if construction fails,
without closing any application-supplied instance. Configuration loading/reference validation alone must not open SMTP connections.

The #969 clarification accepted on 7 November 2026 treats the complete privately constructed route as one construction attempt.
Reserve all of its allowance rules before constructing children or allocating resources, and establish new rules only after the primary,
its private descendants and final initialization succeed. Rollback must not leave a failed route's child policies established merely because
a child constructor returned first. Existing registrations and compatible concurrent successes keep their rules and history; borrowed
Mailers are untouched. Unresolved resource retirement retains dependent reservations. See
[ADR 0039](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026).

Failover configuration can depend on the final provider. Include those checks in the whole-route
preparation described in [ADR 0039](0039-explicit-configuration-resolution.md#complete-session-application-and-route-reservations-accepted-7-november-2026).
For A → B → C, no new pool starts if B's setup is invalid. With three valid configurations, C can
warm up while B or A starts. If startup fails, drain this attempt's resources. Existing members
of a shared cluster and Mailers supplied by the application keep running.

### Accepted cross-factory failover use

Allow a failover Mailer built by a different SimpleJavaMail factory. This lets an application reuse existing Spring-managed Mailers or separately
loaded primary/failover snapshots rather than rebuild both just to enable failover. Borrow the configured failover Mailer; do not reload its sources,
replace its snapshot or clone its resources.

Preserve captured connection settings, selected-Mailer templates and sending-limit histories. Equal group names in separate factories
do not merge rate histories. Apply the separately accepted scoped locks and approved failover relationships across this boundary without
merging ordinary templates or configuration snapshots. Cross-factory use does not remove a participating Mailer's message requirements.

Retain destination observations with the runtime owning that configured destination, rather than copy them into another factory merely
because another primary borrows it. Explicit reuse of the same Mailer/registration can share its existing destination context;
independently configured Mailers remain independent even with equal snapshots or hostnames. Evaluate each relevant fallback policy's
permissions against those facts. Captured named definitions retain a stable identity in their owning factory runtime; independently built
Java destinations retain their own identity. Borrowing a Mailer preserves its owning factory's context rather than copying or merging it.

### Accepted named Mailer configuration

Resolve named Mailer configuration blocks through the existing loader and immutable snapshot. Each definition describes an independently
configured destination using existing property tails, types, validation, diagnostics and sensitivity rules. Ordinary missing settings
must not inherit the primary's credentials or Email templates; resolve that definition's normal builder defaults instead. Mandatory
message restrictions still follow the accepted logical-send boundary.

The following alternatives were reviewed and the named-definition model accepted on 2026-10-07:

| Configuration model | Benefit | Decision and cost |
| --- | --- | --- |
| Names identify application-created Mailers or Spring beans | Reuses existing objects and their ownership. | Not the property model: requires application wiring and cannot by itself provide a self-contained CLI configuration. Explicit Java instance composition remains supported. |
| Names identify complete Mailer configuration definitions | Self-contained Java/Spring/CLI configuration, readable chains, reusable definitions and useful diagnostic names. | Accepted: SJM constructs private failover Mailers and the primary owns their cleanup. |
| Embed a complete configuration under every failover | Simple for one failover. | Not selected: deeper chains become unwieldy and shared definitions are duplicated. |

These are the canonical property names used by the implementation.
Policy defaults are one connection attempt, no retry delay, and fixed 30-second reconsideration intervals. Credentials are omitted.

```properties
# Primary
simplejavamail.locked.smtp.host=relay-a.company.com
simplejavamail.locked.transportstrategy=SMTP_TLS
simplejavamail.locked.defaults.bcc.address=archive@company.com

# Approved failover relationship
simplejavamail.locked.failover.mailer=standby

# Independently configured failover
simplejavamail.locked.mailers.standby.smtp.host=relay-b.company.com
simplejavamail.locked.mailers.standby.transportstrategy=SMTP_TLS
simplejavamail.mailers.standby.defaults.bcc.address=maintainers@company.com
```

Each definition's failover policy sits alongside its own failover reference, matching the paired Java API. Nested references describe
the accepted chain and preserve each Mailer's policy; they do not flatten it into one list. No additional public SMTP-profile builder
or application-maintained object registry is required. Applications with existing Mailers retain `withFailoverMailer(existingFailover, policy)`.

Names are local to the captured configuration, not Spring bean names, hostnames or process-global lookup keys. Resolve all referenced
definitions once; do not reload configuration or look up beans during sending. Reject missing references, cycles and knowable lock
conflicts during construction before they can first appear during an outage. A locked reference protects the resolved permitted
relationship, including its nested alternatives; an arbitrary replacement cannot qualify merely by claiming the same name. Individual
destination values that must stay fixed retain their own locks, as the example shows.

Spring keeps its shared Environment-to-loader path and constructs the normal default Mailer. The CLI uses its normal sending path and
the same snapshot; it does not need a container of prebuilt Mailers. Extend wildcard discovery, metadata, provenance and CLI profile
identity for the captured definitions without a second parser or hidden source overlay. Configuration objects remain supplied-data
holders; builders resolve defaults and initialize owned runtime resources. There is no automatic reload or new background executor.

The [28 October daemon-startup clarification](0019-local-cli-daemon.md#complete-startup-configuration-accepted-28-october-2026) under #488
preserves complete supported named definitions and locks when transferring JVM settings to a newly started CLI daemon. A running daemon
retains its captured defaults; restart captures the complete configuration of the restarting invocation.

Factory-scoped history remains separate from configuration and privately owned transport resources. The implementation must map named
definitions to stable configured-destination contexts within their owning runtime, preserving sending-limit sharing and observation
isolation. Equal names/configurations in independent factories do not establish shared identity. Test repeated primary construction and
closure so it neither multiplies configured sending allowance nor disposes another primary's privately owned connections.

### Accepted paired failover/policy configuration

Pair the application-supplied failover Mailer and immutable supplied-data policy in `withFailoverMailer(failoverMailer, policy)`. Return the normal builder so unrelated
configuration remains fluent. Do not add a standalone policy setter or a staged interface after choosing the failover Mailer. Replacing that Mailer
also replaces the policy; clearing the relationship removes both. No failover means unchanged existing sending behavior.

The entry-point shape and `FailoverPolicy.builder()` are fixed by the implementation plan. Policy setters have matching reset operations;
the immutable value validates supplied data. Named configuration supplies the property-backed equivalent with private ownership described above.
For example:

```java
FailoverPolicy policy = FailoverPolicy.builder()
    .withPrimaryRecheckInterval(Duration.ofSeconds(30))
    .build();

Mailer primary = mail.mailerBuilder()
    .withSMTPServer("primary.example.org", 587)
    .withFailoverMailer(failoverMailer, policy)
    .buildMailer();

primary.async().sendMail(email);
```

The same setter configures a nested failover. In this example, B keeps its own failover to C:

```java
Mailer failoverB = mail.mailerBuilder()
    .withSMTPServer("failover-b.example.org", 587)
    .withFailoverMailer(failoverC, policyB)
    .buildMailer();

Mailer primaryA = mail.mailerBuilder()
    .withSMTPServer("primary-a.example.org", 587)
    .withFailoverMailer(failoverB, policyA)
    .buildMailer();
```

Sending on A uses A's logical operation and terminal observer. A-to-B eligibility follows `policyA`; B-to-C eligibility follows
`policyB`, within that same cancellation/deadline budget. Only the ultimately selected Mailer's templates govern the original Email.

The policy supplies failure permissions and retry/backoff timing, not transports, mutable history, a callback, a generic exception
predicate or another public health coordinator. Route definition and policy behavior remain separate responsibilities even though the
builder accepts them together. A policy has no independent effect when no failover is configured.

FailoverPolicy has no capacity-spillover rule. Preserve the existing pool-claim wait and timeout rather than adding a failover-specific
capacity timer, changing shared pool settings or routing around deliberate rate/admission waits. Only a qualifying connection failure
can make another destination eligible. Connection-attempt and overall-operation budgets remain bounded; none can extend the remaining
deadline or revive cancelled work. The same connection-failure policy applies with pooling disabled.

Resolve defaults in builders and expose the immutable resolved policy through OperationalConfig. The policy owns no transports, executors,
counters or Session mutation. Property, Spring, CLI, diagnostics and locked-setting representations must resolve the same choices rather
than introducing another independent configuration layer. Their exact keys and converter shape remain to be agreed.

### Policy-driven reconsideration, without a health subsystem

An actual sending operation evaluates candidate eligibility using the configured policy and observations from earlier connection attempts.
Keep only the private facts needed for that evaluation: classified setup failures, relevant attempt counts and monotonic timing information.
Do not maintain a parallel public healthy/unhealthy/probing model, introduce a health-indicator API or add an independent background probe
loop, circuit-breaker framework or executor.

The agreed traffic shape is:

1. A fails before submission in a way that permits fallback; try eligible B immediately, without waiting for A's retry interval.
2. B sends according to its own configured limits and burst/spreading behavior. A's backoff does not throttle a working B.
3. Later sends continue through B while A is not yet eligible for another connection attempt. If an eligible attempt to A still fails,
   preserve B's normal sending behavior and update only A's applicable retry timing.
4. When a policy-permitted attempt obtains a usable A connection, later individual sends prefer A again, under A's configured limits.
   A simple batch finishes its current email on B, then can move the untouched remainder to A at the next email boundary.
   An email already being submitted and an explicitly retained open-connection scope stay on B; primary recovery never moves that email to A.

If B's connection setup also fails, B has its own retry eligibility and any further eligible destination can be considered. Backoff controls reconsideration
of a failed destination; attempt limits and the remaining deadline separately bound the operation. No scheduled health probe discovers
recovery: an actual operation obtains the usable connection. This records observed setup behavior, not server health, SMTP acceptance or
successful final delivery.

Preserve existing sending-limit history across route changes. Do not reset either destination's allowance to create a fresh burst or
transfer A's counters to B. Explicitly shared rate-limit groups remain shared as configured. Usable setup on A clears the relevant connection-failure backoff.
New sends prefer A again and observe its usual pool and rate limits. A batch already sending through B can switch once it obtains
a usable connection to A.

Minimal bookkeeping still needs thread-safe updates and bounded coordination so concurrent sends do not all make the same delayed
primary attempt at once. Reserve eligibility under a short critical section; never hold its lock while waiting, connecting, preparing MIME,
submitting, cleaning up or invoking application code. The accepted internal refinement uses private Java 11 state objects:
`ConnectionAttemptsAllowed`, `ConnectionFailureRecorded` and `ConnectionRecheckInProgress`. These manage the actual transitions, not just their documentation; they are not public
health indicators or a rules engine. A recheck has one explicit visit owner, and every connection observation belongs either to its
supplied visit or to independent/background work. An active recheck must never acquire ownership of unrelated observations implicitly.

Failure leaves the current observation generation open for an overlapping success. Success clears the incident and advances the
generation; a due recheck also advances it. Closing or cancelling a visit retires only that visit's observations. Backoff advances once
per failed recheck visit, not once per immediate retry. Duplicate, abandoned, closed-owner and older-generation results cannot publish.
The accepted regression baseline exposed why generation and visit lifetime must remain separate.

Reevaluate the invoking policy's permissions when using cached failure facts, including the independent authentication/certificate options.
Local pool saturation and sending-rate waits must not become a cached claim that the relay is unhealthy. Do not invalidate existing usable
connections merely because a different connection attempt failed.

Here, primary retry/backoff means **connection setup before provider submission invocation**. It does not mean resending an Email. Any
repeated setup attempts share the operation's cancellation, deadline and finite attempt budget; do not nest unbounded retry loops or restart
the overall timeout. The agreed baseline prefers a failover destination after one failed primary setup attempt. Primary reconsideration defaults to a
configurable fixed interval; optional increasing backoff has a configured cap. Concrete periods, repeat controls and destination-identity
representation are fixed by the implemented policy. General submission retry/backoff remains separate under #756 and
[ADR 0030](0030-safe-bounded-mail-send-retries.md), implemented for unreleased 10.0.0.

### Factory-local connection history

The factory's runtime owns the minimal classified connection observations and recheck coordination shared by participating Mailers.
Keep this mutable bookkeeping separate from its immutable configuration snapshot, resolved policies and individual operation reports.
One Mailer still coordinates each logical send and owns its operation's execution, cancellation, deadline and resources.

Share only for the same configured destination, not merely because two configurations name the same hostname. The route API must provide
an unambiguous configuration identity; differing credentials, TLS or proxy configuration must not be silently merged by an endpoint guess.
Separate factories have separate histories even when their snapshots contain equal values. No process-global registry or public shared
coordinator is introduced. Closing one participant must not reset the observations used by another participant in that factory.

Coordinated primary rechecks prevent every participating Mailer from independently repeating the same due connection attempt. Evaluate
the invoking policy against retained facts, including its independent authentication/certificate permissions. A permissive Mailer must
not make a stricter one silently bypass a recorded failure. Sharing failure history does not transfer sending-limit counters, reset
deadlines, revive cancelled operations or make a successful connection prove SMTP acceptance or final delivery.

### Failure evidence and retained ownership

Accepted 2026-12-21 under the [execution and ownership rules](0047-predictable-mail-execution.md#why-these-boundaries). The lifetime of the decision determines which evidence must survive.

1. **One pooled lease.** A failure requiring invalidation makes that decision final for this lease. A later successful send or local compatibility rejection inside the same callback cannot restore it. A local rejection alone leaves a healthy lease reusable. Classify each failure with its own preparation identity, discard that identity after the check and keep the result separate from the exception escaping the callback. Use the current email's cancellation control. The outer scope still owns release.
2. **One destination incident.** Keep bounded evidence for each observed failure kind plus unresolved cleanup. An outage arriving after a credential rejection cannot make that rejection disappear. Bypassing the destination requires permission for **every** retained kind, including both independent opt-ins when both apply. Unknown setup failures and incomplete disposal block bypass even with both permissions. Check the same facts during inspection, selection, failed acquisition and later visits to the same cluster. Keep one representative cause per kind and the actual latest failure for diagnostics. Never cache another caller's permission. An older observation can lose its right to publish while its caller is connecting. That caller must still check the current evidence before switching destinations.
3. **One batch handoff.** When C is serving a batch and A recovers, acquire A and publish it to the outer cleanup scope before retiring C. Protect both sets of participants during the transfer. Finish C's release before consuming another email. A stop observed before the next read, deadline expiry or failed retirement leaves that email untouched. The outer scope settles A even when C's close throws. Retire cancellation authority before reuse. An unrelated borrower must never receive a late abort from the old scope. An open callback stays pinned.
4. **One recheck owner.** An eligible caller may still try the original destination when due, including one whose policy forbids bypass. Starting a recheck advances the observation generation but retains the incident. Only a current usable connection clears all categories, backoff and incident-level reporting. A failed visit advances backoff once, measured from its latest accepted failure. Each physical observation publishes at most once. Keep generation, visit lifetime and completed observations distinct. The shared recovery state owns recheck identity. A visit needs a reason only when it was skipped.

Recognize the first occurrence of each new failure category or unresolved cleanup as a material change. Log it once, suppress repeats and scope a continuation notice to the incident that justified it. A delayed notice cannot consume a later incident's notice. Keep provider exception inspection and logging outside recovery and pool locks.

The alternative of remembering only the last exception makes both lease reuse and failover depend on failure order. Counting every failed socket as another failed recheck multiplies the configured delay. Keeping an unbounded list adds no policy information. The bounded evidence above leaves unrelated callers independent.

### Accepted failover scope: find a usable connection, never replay through another destination

For classified availability failure before submission invocation, clean up the failed candidate and try the next eligible destination.
Once provider submission invocation begins, stop failover traversal. Any separately configured safe submission retry remains on the selected
destination under ADR 0030; it does not reopen routing or change acceptance and receipt semantics.
This conservative portable boundary includes provider-internal preflight in submission, even if that preflight sends no SMTP commands.

Enforce this boundary structurally: route traversal returns an owned, ready-to-send scope. Governance, locks and allowance preparation
are outside the connection-failure catch; MIME conversion, protection, provider invocation and final cleanup occur after routing returns.
Do not rely on a mutable submission-started flag inside a catch spanning the whole send. Retained batch/open-connection scopes keep
their separate per-email boundaries, and acquisition cleanup must finish before another candidate is considered.

For pooled foreground work, carry the running claim's opaque identity through the existing allocation context and pinned selections.
The batch bridge associates that identity with the explicitly supplied observer only until claim settlement. Background and unrelated
connections remain independent; no ThreadLocal, Session policy field or global registry is added. A physical connection success is
provisional until the returned lease is accepted after cancellation checks. Healthy reuse also supplies usable-connection evidence;
abandoned handoff supplies neither recovery nor outage evidence. Existing upstream observer overloads keep their default behavior.

Known wrong credentials, certificate/TLS verification, local message/configuration errors, missing required capabilities and locked-value
conflicts are not blanket availability failures. Known authentication/certificate-verification failures stop by default; each has its own
explicit failover permission. No option weakens requirements or strips a rejected option. Pool saturation remains backpressure and never
triggers failover; sending-rate waits do not become availability failures.

Broader recovery belongs to #756; [ADR 0030](0030-safe-bounded-mail-send-retries.md) records its implemented
evidence/replay contract. Known retryability alone does not
authorize a new relay. Confirmed, partial or uncertain acceptance always prevents whole-message replay. Recipient splitting and repeated
same-destination submission are not implicitly included.

### Preserve configuration and resource owners

Select first, verify applicable originating/selected locks, resolve the actual envelope, reserve the selected destination's allowance,
then acquire. On a recoverable acquisition failure, finish disposal and release unused allowance before the next candidate.
Provider invocation charges the selected destination as [ADR 0027](0027-factory-scoped-sending-limits.md) requires.

Credentials, OAuth refresh, TLS, proxy resources, provider settings, content support and maximum-size checks remain destination-owned.
Resolve the original Email only through the selected Mailer's templates, then apply the accepted mandatory message restrictions from the
participating route. Never carry unsuccessful candidate template changes into another candidate. Locked values are not a minimum-security policy language;
do not silently replace an applicable fixed value on the assumption that another route is stronger. Different-proxy routes require
explicit lifecycle verification before being promised.

No borrowed transport or started proxy is held during ordinary allowance waiting. Fence/retire each candidate's cancellation authority
before another candidate or borrower can use the resource. Do not publish completion until required failed-acquisition disposal is
acknowledged. Per-candidate limits can shorten, never reset, the remaining total deadline.

Do not permanently record a recoverable candidate error as the final operation failure before the routing decision. Preserve the
existing first-terminal-failure/stop arbitration, without allowing earlier recovery history to hide a later cancellation or timeout.

### Preserve scope and observation meaning

A retained route keeps every participating Mailer alive during application source calls. Run `next()` and each subsequent `hasNext()` within those owners so a blocking close from the iterator fails promptly. Preserve the initial empty check before opening a route and [check for cancellation before each source call](0017-deadlines-and-physical-cancellation.md#lazy-simple-batch-source-boundaries-accepted-1-november-2026).

Keep that ownership while reconsidering a primary and releasing the previous route. A closing intermediate must be able to drain its admitted batch without admitting fresh work. The replacement becomes the batch’s responsibility before it releases the old connection, so a failed release still leaves one owner for cleanup.

For a foreground acquisition, publish failure after the direct transport or pool has settled disposal. Capture cleanup evidence before entering recovery bookkeeping. [Capacity inspection](0045-capacity-signals-for-pull-based-dispatch.md) and selection can apply each caller’s permissions to those facts without inspecting provider exceptions under shared locks.

Ordinary single sends support direct and pooled routes. A simple batch or open-connection scope may use fallback to obtain its initial
connection. Without failover configured, both retain their existing dedicated, non-pooled connection behavior. With failover configured
and the batch module available, they retain a lease from the selected pool; without that module, they own a direct connection. A retained
lease occupies capacity throughout the scope and is released or invalidated at cleanup, not necessarily physically closed. Application
work, inline observers and sending-limit waits do not release it between emails.

#### Recovery between batch emails

Suppose two batches each hold the only connection the other wants for its return to the primary. If both wait for that
connection before sending the next email, neither can finish and give its connection back.

A simple batch with failover enabled first finishes the current email on B, including any safe retries and required observer
handoff. A final failure stops the batch. When policy permits a return to A, let the configured strategy choose among eligible
members of A's group with room. Check for room both at selection and when borrowing. If the group is full or someone takes the
last place in the selected pool before the claim, keep using the eligible, working B connection. Reconsider A at the next
eligible email boundary. The batch may finish on B.

While retaining B, never wait for another borrower to return a connection. An available place can still require a health check
or a new connection. Apply the existing setup limits, deadline and cancellation rules. A due recheck permits trying A. Continuing on B still requires permission to bypass all current failure evidence, including evidence recorded while selecting or borrowing. Contention alone leaves recovery history
and backoff unchanged. Release any recheck ownership and report no outage, recovery or failed email for a missed place.
Apply the existing failure policy to genuine setup errors. A permitted failed recheck can leave B eligible. A mandatory stop,
loss of eligibility, cancellation, deadline expiry or failed cleanup cannot be treated as a busy pool.

**Which route can carry the next email?** Accepted 23 December 2026. Once the proposed connection is usable, check
every earlier stage that the batch would still pass, immediately before adopting that route. Apply each stage’s own
policy to the evidence from this traversal and current incidents on the original registrations. Perform this check
even when the batch keeps its existing connection. An incident recorded after its owner’s check belongs to the next
routing decision. The checks require no simultaneous snapshot or lock across destinations.

Suppose the first invoice went through C after A and B failed. If the batch stays on C, check A and B. If B recovers,
check A. Returning to A passes neither stage. If A rejected credentials while B was connecting and A forbids bypass,
release the new B connection and end the batch without reading the next invoice. The batch still owns C until its
outer scope closes. A later refusal at B cannot prevent a return to A.

The [handoff rule](0047-predictable-mail-execution.md#handoffs-between-owners) keeps these checks between emails.
Initial routing, an email’s retries and pinned open callbacks retain their existing boundaries.

Switch only after A is usable. Take ownership of A, settle retirement of B and only then read the next email. Preserve earlier
receipts and outcomes. The selected destination's sending limits still apply.

For example, after emails 1–414 finish on B, a due recovery check obtains a usable A connection; emails 415 onward use A. Keep one
lazy iterator, operation, completion handle, cancellation control and overall deadline. Do not reopen, pre-consume, clone or restart the
iterable. Untouched emails still have no outcomes until reached, and each reached email retains its existing once-only observation.

Use normal connection retirement and the existing cancellation-aware acquisition/cleanup primitives, not public
`MailSend.requestCancellation()`, to stop using B. Retire B's abort registration before reusing its resources, and ensure actual cancellation
or deadline expiry can stop any newly acquired A resources. Cancelled work must never be revived by a route change. Use A's actual Session,
credentials, proxy, locks and sending-limit history for subsequent emails, without transferring B's reservations or counters.

#### Pinned callbacks and per-email results

`withOpenConnection` remains pinned after initial acquisition because it explicitly promises a retained connection for caller-managed
work. Do not rerun the application callback or substitute another connection inside that scope. Standalone arbitrary batch callbacks
have the same non-reexecution boundary. ADR 0015 and public Javadocs describe these opt-in routing and lease-ownership differences.

Third-party providers can participate only at boundaries the orchestration can establish honestly. Physical abort/deadline support is
a separate requirement. Do not automatically reinvoke CustomMailer or standalone arbitrary batch callbacks. Probing and connection
tests remain targeted diagnostics, not opportunities to disguise a broken primary with a successful failover.

Publish one terminal outcome and completion for the logical email send, after ordinary cleanup. Return the exact actual-submission
receipt. Earlier connection failures are useful routing history, not invented SMTP receipts. Acceptance followed by cleanup failure
retains its acceptance facts and never starts another submission.

Put bounded immutable, ordered connection-attempt history in the existing `MailSendDiagnostics` supplied through the terminal observer.
Keep the submission receipt about actual SMTP submission, without introducing another result wrapper. If A's setup fails and B's send
succeeds, publish one successful outcome with an empty `getFailure()` and history retaining A's connection failure. If all eligible
connections fail, retain normal exceptional completion and one unsuccessful observer outcome. Do not invoke a separate per-server
application failure handler or manufacture a failed-email outcome for an intermediate connection error.

`MailSendDiagnostics.getConnectionHistory()` contains immutable `MailSendConnectionStep` values; `getOmittedConnectionSteps()` reports
entries beyond the retained first 63 and latest entry. This bounds diagnostic retention, not traversal. Distinguish actual attempts for this
operation from cached facts that explain a skipped destination; never present an earlier operation's failure as a new connection attempt.

### Operational visibility without application handlers

Log relay incidents through the existing logging mechanism even when no `MailSendResultObserver` is configured. Applications may route their
ordinary logs into alerts without having to write SMTP recovery code. Library logging is not guaranteed delivery of an operations alert;
the application's logging backend still controls collection, levels and retention.

- ERROR: a genuine relay connection, authentication or certificate-verification failure, even when an eligible failover Mailer subsequently works.
- INFO: meaningful activation of a failover and return to the primary after obtaining a usable primary connection.
- DEBUG: repeated unsuccessful rechecks of an already reported problem.

For example, the intended operational log is:

```text
ERROR Primary relay A failed certificate verification; trying a configured failover Mailer.
INFO  Using failover relay B. The primary certificate problem remains unresolved.
INFO  Connected to primary relay A again; subsequent emails will use A.
```

These lines illustrate the intended information, rather than quoting a test run's exact output. Emit a new incident notice for a materially changed problem, but
do not log an identical ERROR or failover-activation INFO for every email in a long outage. Coordinate duplicate suppression using the
factory-local observations already required for failover; do not add a public health model or another background reporting loop. Keep
logging outside bookkeeping locks. A usable primary connection, not a successful failover send, ends the corresponding connection incident.

Use bounded escaped route labels and concise classified reasons; omit credentials, full connection URLs, message content and raw
SMTP transcripts. Logging must not change receipt/completion classification or invoke a new application failure callback. Include the
level distinction, suppressed repeats and the unresolved-primary wording in the website walkthrough alongside optional observer history.

### Show application-owned retry handling in the website

The failover walkthrough must distinguish finding a connection from retrying a completed submission attempt. Include a concrete
`withSendHandlersFactory(sendId -> MailSendHandlers.builder().withResultObserver(...).build())` recipe, job/envelope handling and illustrative output, using the existing receipt's `getRetryDisposition()`
and `getRetryableRecipients()` rather than treating every unsuccessful outcome as unsent mail.

The observer should hand eligible work to an application-owned queue or scheduler. Do not sleep or recursively resend inside the callback;
callbacks can run concurrently, and a retained batch/open-connection scope may still own its transport. Explain how the application retains
its original Email and correlates the outcome to a job without assuming Message-ID is present or unique. Observation is not durable delivery
of a job event, and reusing a Message-ID does not provide server-side deduplication.

Show whole-envelope and safe-unaccepted-recipient decisions without replaying accepted or permanently rejected recipient occurrences.
Absent receipts, unknown acceptance, cancellation, logging-only mode and acceptance followed by cleanup failure must not trigger blind
resends. Application code owns persistence, recipient-subset retries and any address/message corrections. The separately configured policy in
ADR 0030 handles bounded, safely refused whole-email retries on the selected destination without reopening failover.

## Alternatives considered

| Alternative | Benefit | Reason not recommended as the initial design |
| --- | --- | --- |
| Caller try/catch around two Mailers | No library expansion; maximum application freedom. | Repeats safety/lifecycle decisions and easily replays accepted mail. Different Mailers can change governance. |
| Generic-pool failover only | Useful acquisition convenience. | Hides the actual destination from locks and allowance reservation; generic pools cannot assess SMTP acceptance. |
| Independent retry at each layer | Locally simple loops. | Multiplies attempts, deadlines, waits and cleanup complexity; obscures the logical result. |
| Compose Mailers by calling their public send operations successively | Reuses complete send entry points. | Repeats scheduling and observation, and a failed public send does not prove submission has not begun. Honor nested routing inside one controlled operation instead. |
| Third resilient Mailer with inherited or merged templates | Provides a common outer configuration layer. | Adds a template hierarchy that is not intended between alternative endpoints. Configure the failover on A and shared behavior on each Mailer that needs it. |
| Flatten failover Mailers into a list and ignore their own fallback configuration | Simplifies traversal. | Makes a configured Mailer behave differently when borrowed. B's fallback to C must remain honored under B's policy. |
| Standalone policy setter or a staged failover-options interface | Separates policy editing or constrains builder order. | Allows an ineffective policy without a failover or adds another builder surface. Pair failover and policy in the ordinary fluent setter. |
| Use only connection settings, or whitelist relay-related Email fields | Smaller apparent policy surface. | Discards useful selected-Mailer policy such as a failover BCC, attachment or signing template. Its full existing templates apply to the original Email. |
| Apply each Mailer's governance to the previous effective Email | Reuses the current resolver sequentially. | Promotes defaults into explicit values, duplicates collections and leaks A's configuration into B. Resolve only selected-Mailer governance against the original Email. |
| Cancel and restart a batch when the primary returns | Reuses the public stop request. | Stops the whole operation, may leave the current submission uncertain and cannot safely resume an arbitrary iterable. Switch only untouched work between emails instead. |
| Wait for a preferred connection while holding a working one | Returns to the primary as soon as a place opens. | Two batches can each hold the only connection the other needs. Keeping the current route on contention lets both continue. |
| Route elsewhere when the primary pool is busy | Can increase throughput under load. | Not part of failover: preserve ordinary waiting; pooling, clustering and load balancing own capacity management. |
| Treat every setup exception as an outage | Broad apparent coverage with little classification work. | Can bypass explicit authentication/security choices or conceal bad configuration. Support ordinary outages with reliable evidence and reserve stopping for genuinely unknown causes. |
| Always fall back after wrong credentials or certificate verification | A separately configured failover Mailer may remain usable. | Can hide primary configuration failure and change performance/routing. Selected design defaults to stop, with two independent explicit opt-ins and retained failure history. |
| Retry on every transport exception | Handles more outages automatically. | Exceptions include partial/uncertain acceptance, cleanup, permanent rejection and local configuration failure. |
| Replay every definitely rejected submission | Wider resilience than connection fallback. | Needs repeatable finalized content, trustworthy provider evidence and deliberate message/ENVID identity handling. Deferred to #756. |
| Automatically resend an unaccepted subset | Can make partial progress. | Changes the envelope/recipient-occurrence and result contracts; ambiguous and accepted occurrences must never be replayed. Deferred. |
| Durable queue, broker or distributed registry | Coordinates applications and persists work. | Different infrastructure and failure contracts; not this embedded-library feature. |

## Consequences and tradeoffs

Connection-only fallback gives applications practical outage recovery without replaying submissions or reading/serializing message content for failed candidates.
It works without pooling and can reuse the existing pooled lifecycle when available. Explicit failover Mailers preserve application control over
where content may be submitted.

The cost is more route ownership, candidate classification and cleanup orchestration. A finite attempt count is not a hard time bound;
DNS, custom factories, external providers and callbacks can remain non-cooperative. Per-candidate time allocation and cooldown also
affect how quickly a failover destination is reached and how soon the primary is reconsidered.

A policy-enabled simple batch can reuse connections across successive destination segments rather than promise one physical connection
for its whole lifetime. A recovery connection attempt can pause that batch at an email boundary and consumes its remaining deadline;
this does not impose the primary's backoff on other work using B. No zero-cost or instantaneous recovery guarantee follows.

Failover deliberately stops on a lost connection after provider invocation, including cases managed Angus may know are unsent.
It is not a general SMTP retry mechanism. The separate implemented contract in ADR 0030 permits bounded same-destination retries only
when the submission receipt proves that replaying the whole email is safe.

Different relays can have different sender authorization, routing, privacy, quotas, provider capabilities and downstream behavior.
Explicit configuration cannot guarantee equivalent delivery. SMTP acceptance remains different from final delivery.

Independent selected-Mailer templates deliberately allow the effective message and envelope to vary by destination. This is more useful
than transport-only fallback but requires isolation tests and explicit configuration of shared behavior on each Mailer. A failover BCC or
attachment is a real message contribution, not free operational metadata. Do not promise identical content, recipient count or signing
output across alternatives. Nested fallback adds traversal and recovery bookkeeping without adding another public operation or template layer.

Scoped locks and approved failover relationships put compatibility validation in SJM and route configuration with its owner. They preserve
mandatory message requirements without making a locked primary hostname prohibit every alternative. This adds configuration-reference
and conflict-checking work. An incompatible approved route can still stop a send; configuration owners must supply usable alternatives,
and applications cannot solve every outage without changes to their centrally supplied configuration. The decision matrix above records
why this cost is preferable to silently dropping restrictions or asking every application developer to recreate them.

Named definitions make failover usable from centrally supplied properties in Java, Spring and the CLI without an object registry in
application code. SJM must validate references and close privately constructed failover Mailers, including rollback after construction failure.
The supplied/private ownership distinction follows who created the instance; a name alone does not create a shared live Mailer or pool.
Configuration reuse must not accidentally reset factory history or multiply allowance. These obligations add implementation work without
another lifecycle object or send API for users.

## Boundaries and related decisions

This proposal narrows [ADR 0011](0011-transport-neutral-submission-outcomes.md)'s application-owned retry boundary only for an explicitly
authorized fallback before submission, as selected for the initial scope. It does not redefine receipt statuses, retry guidance or uncertainty.
Any broader amendment belongs to #756 and needs its own explicit accepted wording.

- [0001](0001-email-configuration-scopes-and-inheritance.md) and [0002](0002-email-defaults-and-overrides.md): preserve existing scopes and
  selected-Mailer governance, including value-shape, suppression, replacement and recipient-specific rules; add no template hierarchy.
- [0003](0003-immutable-configuration-snapshots.md): its accepted named-configuration extension preserves immutable definitions, runtime-owned history and the factory's resource-free lifetime.
- [0007](0007-provider-neutral-mime-boundary.md) and [0013](0013-exact-eml-submission.md): providers own submission; exact/protected bytes remain authoritative.
- [0012](0012-terminal-send-observation.md) and [0026](0026-actual-send-diagnostics.md): one terminal observation with honest timing and receipt retention.
- [0015](0015-execution-views-and-transport-pooling.md), [0016](0016-bounded-async-admission-and-shutdown.md) and
  [0017](0017-deadlines-and-physical-cancellation.md): shared execution, lifecycle, deadline and lease fencing.
- [0021](0021-mandatory-starttls-configuration-consistency.md), [0023](0023-per-message-requiretls.md) and
  [0025](0025-factory-scoped-locked-configuration.md): fallback does not relax connection, onward-delivery or locked requirements.
- [0027](0027-factory-scoped-sending-limits.md): reserve/charge against the selected registration; sharing does not follow hostname guesses.
- [0028](0028-per-email-recipient-rejection-handling.md): partial continuation still fails overall; it does not authorize failover replay.
- [0030](0030-safe-bounded-mail-send-retries.md): implemented under #756; bounded temporary-failure retries retain the selected
  Mailer and prepared content without broadening this decision's connection-routing boundary.
- [API expansion workflow](../API_EXPANSION_WORKFLOW.md): Java/property/Spring/CLI parity, supplied-data configuration and provider boundaries.

Keep #382 and #722 closed. Distributed coordination (#753), PIPELINING/CHUNKING (#699), durable spooling and accepted server queues
remain outside this ADR. No implementation, release-readiness or runtime-verification claim follows from acceptance of this ADR.

## Implementation obligations

Extend the [TLC-to-Java harness](../../tools/mail-execution/README.md) before changing these ownership rules. Include both failure orders, competing policies, due and cancelled rechecks, a new incident after recovery and a retained batch switching under stop, drain and disposal failure. Observe a real subsequent borrower and the untouched iterator. A final free count cannot expose premature reuse.

First save a reviewed implementation plan that includes the documentation coverage below. This pass records architecture and future
obligations only; it does not implement public methods, edit current website guidance or claim runtime verification.

Verify candidate ordering/exclusion, selected registration retirement/replacement, no-pool sending, exhaustion, classified setup failures,
and unchanged default behavior when no policy is configured. Include healthy-capacity waits and wrong-authentication/certificate cases
according to the maintainer choices rather than a generic exception catch.

Verify both opt-ins independently: neither enabled, authentication only, certificate verification only and both enabled. Include an expired
primary certificate with a valid failover Mailer, an invalid failover certificate, authentication rejection with only certificate fallback enabled,
and strict policies observing shared failure history. Assert no submission on a failed-verification connection, no bypass of applicable
security/locks, one actual submission after usable setup and retained primary-failure facts on successful failover use.

Use synchronization-driven tests for concurrent fallback, cancellation, overall deadlines, cleanup acknowledgement, stale leases,
pool-size-one reentrancy, selected-server limits and cooldown recovery. Cover caller-owned Sessions, supported third-party providers,
proxy lifecycle, locks and exact/protected bytes. Preserve attachment read counts and Message-ID/ENVID contracts.

Use deterministic clocks/barriers to verify policy-derived retry eligibility, bounded primary setup retries, backoff/reset semantics,
concurrent reconsideration and history isolation. Prove no new background probing or health-state API is required and that retained
failure categories cannot bypass a different invoking policy's permissions. Characterize the existing pool's maintenance behavior.
Cover fixed-interval reconsideration and optional increasing capped backoff without interpreting example durations as defaults.

Verify multiple Mailers from one factory share observations and coordinate due rechecks for the same destination, while separately
configured destinations and factories with equal snapshots remain independent. Cover participant closure, registration replacement,
different policy permissions and cancelled recheck ownership so shared facts cannot become stale authority over another operation.

Verify the agreed A-to-B-to-A traffic shape with independent destination timing: A backoff does not delay usable B, a failed A recheck
does not alter B's spreading/burst rules, successful A setup changes later routing without migrating an email being submitted on B, and route switching
does not reset or transfer sending-limit counters. Cover explicitly shared allowances and prove ordinary pool/rate waits do not trigger failover.

Exercise two batches that each hold the other's preferred connection. Both must finish without waiting for the other to release
its lease. Also take the last place after selection but before the claim. Check that the batch continues on its working route,
leaves failure history unchanged, releases recheck ownership and can switch at a later boundary. Distinguish a cold pool with
room from a busy one. Verify that a forbidden continuation or failed retirement stops before the next iterator read.

Verify return-to-primary inside a large one-shot lazy batch: complete the current email on B, switch the untouched remainder to A,
retain the same operation/iterator/deadline and produce each per-email outcome once. Cover failed recovery checks, first-email failure,
observer dispatch, actual cancellation and deadline expiry racing resource handoff. Assert no public cancellation request is used for
automatic failback, no repeated content reads solely for routing, correct selected-server ownership and unchanged pinned open-connection scopes.

Capture logs with and without an observer to verify genuine incidents at ERROR, meaningful route transitions at INFO and expected
repeated rechecks at DEBUG. Cover concurrent duplicate suppression, materially changed failures, successful failover
submission while the primary remains broken and usable-primary recovery. Verify bounded escaping and omission of credentials/content.
Assert one terminal observer outcome, empty outcome failure after a successful failover send, unchanged normal exhaustion failure and
history distinguishing current connection attempts from cached earlier observations. Do not turn logging into per-server failure callbacks.

Assert one logical outcome/completion, exact final receipt identity, useful exhaustion history and no replay after partial acceptance,
lost final reply or acceptance followed by failed cleanup. Preserve lazy batches and explicit open-connection pinning. Verify property
precedence/provenance/redaction, Spring metadata, generated CLI, classpath/JPMS and documentation without claiming future verification
has already happened. Verify the observer-based retry recipe against the existing API, including safe recipient selection, job correlation,
application-owned scheduling and its acceptance/uncertainty exclusions.

Verify independent selected-Mailer templates: existing single/compound precedence, conflicting/distinct header keys, additive BCC/attachments,
explicit false, suppression at both categories and per-property exclusions, replacement/clearing and snapshot defaults. Cover a failover-only
maintainer BCC, an A-only ordinary archive default absent on B, explicitly shared templates, A-to-B-to-A isolation and concurrent reuse of the same Email.
Assert real envelope cost and receipt recipient facts, deliberate duplicate occurrences and no application of unselected templates. Cover signing/encryption, exact/protected bytes,
local template failures, and no repeated content reads solely for connection fallback. The accepted execution change moves asynchronous
destination selection and shallow governance/validation onto executor execution. Immediate argument checks remain direct; preparation failures
complete the returned handle exceptionally. `readyAt` now means ready for admission and `startedAt` precedes preparation. Scheduling measures
admission/worker waiting; preparation accumulates across candidates. This is not full rehearsal, MIME conversion or attachment reading.

Verify A-to-B-to-C nesting under distinct policies without ignoring B's configured fallback or starting another async job/observer outcome.
Cover cyclic configurations, finite traversal, cancellation/deadline propagation, shared failover use and recovery toward earlier destinations
between batch emails. Reconcile validators, maximum-size checks, the accepted scoped lock rules, retained views and graceful shutdown in the
implementation plan. Do not silently discard an applicable restriction or make a shared failover Mailer unusable when another primary closes.
Verify one initiating executor/observer and direct B calls using B's own executor/observer. Implement the accepted supplied/private lifetime decision.

Verify named definition resolution, missing references, cycles, independent defaults and captured source isolation through Java, Spring
and CLI construction. Check metadata, per-leaf provenance/redaction and daemon profile isolation for route, policy and lock differences.
Prove no bean lookup or configuration reload occurs during sending. Cover private-failover cleanup on normal close and partial construction
failure, nested and mixed supplied/private relationships, and preservation of borrowed application Mailers. Repeated construction from
the same owning runtime must not multiply allowance or reset destination history; separate factories remain independent and private
transport resources are not silently shared. Configuration loading alone opens no SMTP connection.

Verify mandatory archive recipients and onward REQUIRETLS survive fallback, including nested A-to-B-to-C, direct B-to-C calls, separate
factories, template suppression/clearing, exact/protected messages and return to A between emails. Cover compatible and conflicting fixed
values, real envelope costing and unchanged deliberate recipient occurrences. Distinguish ordinary A-only BCC defaults from mandatory
message locks; do not leak restrictions from a previous batch email's selected route. Verify destination-specific hosts, credentials and
TLS locks without implicit security-strategy equivalence. Test centrally locked failover relationships against replacement, clearing and
unapproved nested alternatives using captured named definitions. Known composition conflicts must fail early,
runtime-only incompatibilities before submission, with actionable property-specific messages and no fallback around a lock violation.

### Documentation coverage required in the implementation plan

Keep one authoritative explanation of defaults/overrides and one failover walkthrough, with task-oriented entry points linking to them.
Documentation is an implementation deliverable, not something satisfied by copying this ADR into a feature page. Current website prose
remains version-neutral; release notes describe additions and migration notes cover only actual released compatibility/behavior changes.

| Documentation home | Required treatment |
| --- | --- |
| Public Mailer and builder Javadocs | Complete paired-setter, nested fallback, selected-only templates, suppression, ownership and scope contracts. Distinguish borrowed supplied instances from privately constructed owned failover Mailers. Implementation Javadocs refer to the interface source of truth. Explain ordinary versus exact Email and one initiating operation/observer. |
| README and canonical failover walkthrough | Small primary/failover setup, pooling-independent sending, independent permissions, bounded primary rechecks, logs/history and no post-invocation replay through failover. Distinguish separately configured safe same-destination retries. Include the canonical ownership matrix comparing A-through-B, A-through-nested-C and direct-B calls, including scoped locks and approved relationships. Examples use agreed APIs. |
| [Configuration defaults/overrides](../../simplejavamail.org/src/pages/configuration.hbs) | Extend the canonical section without a new template hierarchy. Show unchanged selected-Mailer precedence, headers/additive values, failover BCC, suppression and clearing/replacement. Ordinary A-only settings do not carry to B; mandatory message locks do. Explain snapshot defaults, approved failover relationships and conflicts requiring the configuration owner's help. Reconcile the clustered-template claim with verified runtime behavior. |
| [Cross-cutting use cases](../../simplejavamail.org/src/pages/use-cases.hbs) | Add a discoverable resilient-sending route linking configuration, execution, security, pooling and diagnostics. Distinguish authorized failover routes from load balancing or another customer's healthy relay. Review affected batch/throughput wording. |
| [Email workload field guide](../../simplejavamail.org/src/guides/email-workloads.md) | Add concrete independent scenarios for primary outage, a failover-specific header/BCC, centrally approved failover Mailers preserving a mandatory archive copy, certificate expiry with a verified failover Mailer, and return-to-primary within a large lazy batch. Reconcile existing approved-relay, customer-isolation, backlog, quotas and shutdown scenarios; don't turn automatic connection fallback into automatic message retries. |
| Field-guide directory and downloadable examples | Keep [scenario metadata](../../simplejavamail.org/src/guides/email-workloads.11tydata.json), [Java examples](../../simplejavamail.org/src/assets/guides/email-workloads/FieldGuideExamples.java) and [usage notes](../../simplejavamail.org/src/assets/guides/email-workloads/README.md) aligned with the visible guide. Compile examples and check generated navigation, targets and cross-links. |
| Sending/execution and pool orchestration guidance | Explain cluster load balancing versus nested fallback, each Mailer's own policy, one initiating executor/observer and operation budget, selected-Mailer settings/rates, failure-driven failover versus unchanged pool/queue/rate waiting, batch failback, pinned scopes and supplied/private close/shutdown ownership. |
| Analyzing send results and Diagnostics | Show successful failover use with earlier setup failures, truthful actual-attempt versus cached history, effective recipient facts including BCC, logging without an observer and the observer-based application retry recipe. Keep acceptance, partial failure, uncertainty and delivery distinct. Explain targeted probes versus actual-send diagnostics. |
| Security, exact-message and integration references | Explain independent auth/certificate permissions without downgrades; route-specific signing/encryption and added-recipient consequences; unchanged exact-byte boundaries; caller-owned Sessions/provider limitations and applicable locks. |
| Properties, Spring and CLI guidance | Show named independent Mailer definitions, captured and lockable failover relationships, paired policy configuration and matching Java usage. Explain that names are not implicit bean lookups and private failover Mailers close with the primary. Reuse schema types, source diagnostics, redaction, locking and generated CLI converters/metadata. Do not invent a second runtime loader or lock-propagation mode. |
| Architecture, API workflow and concurrency documentation | Cross-link ADRs 0001/0002/0015: independent selected templates, nested fallback and scoped operation/resource ownership. Update transition/lock diagrams and review the shared infographic; document whether its resource-layer overview changes. |

Each practical scenario needs a concrete input, selected route, effective headers/envelope where useful, result/log output and a boundary
that prevents a misleading inference. Cover the actual-message nature and delivery limits of a maintainer BCC, not just its setter.
Follow the [field-guide authoring contract](../../simplejavamail.org/src/guides/README.md), including independently readable scenarios,
matched directory headings and synchronized downloadable examples. Perform a site-wide incoming-reference scan and the normal website
checks, clean build and internal-link verification after implementation; documentation-only checks here do not stand in for those runs.

**Case studies and Engineering Journal work are excluded.** The maintainer handles those in a separate session. Do not edit them or
make the feature's documentation dependent on changing their narratives, and preserve all concurrent website work.
