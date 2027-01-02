# 10 — Connection failover and recovery

[Catalogue](README.md) · [Architecture](../failover/architecture.md) · [Send operation](01-send-operation.md) · [Lifecycle](02-mailer-lifecycle.md) · [Sending limits](09-sending-limits.md)

This mechanism lets an operation use another approved SMTP destination after a connection failure without creating another send operation or replaying a submission.

## Ownership and entry points

For an individual email, [the send operation](01-send-operation.md#states-and-transitions) runs `MailerImpl.executeEmailSend` on the configured executor or the synchronous caller. It delegates one search to `MailConnectionRoute`. That search captures the eligible group’s original registrations, applies each stage's policy and follows its explicit next Mailer. Each candidate prepares the original Email using its owner's templates and all applicable message locks. Entering a different Mailer borrows its lifecycle scope without scheduling a second send.

The search is local to this traversal. Other sends can use the same [pool](06-pool-claims-and-leases.md#where-this-fits) and the same destination's recovery history. `FactoryMailerRuntime.Definition` owns the history. `ConnectionRecovery` decides which observations can update it and who may claim a due recheck. [ADR 0029](../adr/0029-smtp-submission-failover.md#failure-evidence-and-retained-ownership) defines what survives until recovery.

`DestinationConnectionObserver` logs the first failure at ERROR. A newly observed kind of failure or the first cleanup problem also warrants ERROR. Repeats use DEBUG. An incident has one opportunity to report continuation at INFO, claimed only as another destination is about to be tried. A delayed notice from a recovered incident cannot claim that opportunity for a new one.

The search returns a `RoutedConnectionScope` that keeps the selected transport and participating Mailers alive. `ReadyMailSend` adds one governed Email and reservation. `RoutedMailConnection` reserves separately for each email in a retained scope. `AcquiredMailTransport` owns the physical connection or pooled lease and its health decision.

Failed and cached-skipped connection-history entries retain only explicit logical endpoint facts. Provider-visible direct port values take
precedence over shadowed inherited String defaults. On both builder and Session paths an absent port or a value outside 1–65535 stays absent.
Each acquired transport supplies its own logical endpoint once. Finishing MIME preparation needs no second lookup. A retained retry keeps
its transport. A fresh acquisition replaces the previous endpoint, even if the new one is unknown. A failed history entry drops that optional
history. It cannot change the route, the Session or the recovery decision. `ConnectionHistoryPortTest` and `RetryProviderBoundaryContractTest`
check cached skips, changing endpoints and the unobserved path.

## Explicit private states and transitions

`ConnectionRecovery` implements these states as private Java 11 objects. `ConnectionFailureRecorded` owns incident evidence and timing;
`ConnectionRecheckInProgress` adds its explicit visit owner. This is executable transition management, not a new public health model.
`ConnectionAttemptsAllowed` permits setup attempts; it does not claim that the destination is healthy or already connected.

```mermaid
flowchart TB
    A["ConnectionAttemptsAllowed<br/>No incident"] -->|Setup fails| F["ConnectionFailureRecorded<br/>Keep every failure kind"]
    F -->|Usable connection| A
    F -->|Claim due recheck| R["ConnectionRecheckInProgress<br/>Same incident, one owner"]
    R -->|No recovery| F
    R -->|Usable connection| A
```

An ineligible policy does not gain permission from a permissive caller. While the failed destination is awaiting recheck, it fails with cached evidence rather than silently moving to another destination. Once due, that stricter caller may try the original destination again; retrying its authentication is not permission to bypass it.

## Choosing the next member after a failed visit

A confirmed [relay key mismatch](../adr/0048-tls-public-key-pinning.md) follows the same permission as a
certificate or hostname failure. Only the selected destination checks its pins. The next destination can have a
different set or none at all. Missing provider support, unavailable key material and configuration conflicts
cannot establish a mismatch. Recovery retains the existing failure category and no fingerprint.
A cached refusal is evaluated against each caller’s own permissions. The [route model](../../tools/mail-execution/PinRoute.tla)
separates setup, disposal and continuation. A socket retry that could bury a key rejection under a later
connection outage must be rejected during construction. A genuine outage can still lead to another relay.

The [Java replay](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PinRouteTest.java)
holds A's local close and records B's first transport lookup independently. It covers both certificate
permissions for a genuine outage, a refused key and an unclassified setup failure. The last
one always stops. Permission to leave after a certificate failure cannot classify an unknown
failure. The model checks what came in before disposal as well as what reaches the next routing
decision. Incomplete disposal stops continuation.
[Private route startup](06-pool-claims-and-leases.md#session-ownership-before-registration) has its own
rollback boundary before any send can begin.

Suppose A, B and C have room when A starts connecting. Another send takes B's last place. A replies with a temporary
`421`. Once cleanup finishes, C can serve this send immediately. Waiting for B just because it came second in the first
list would waste the available connection. If both B and C are now busy, wait for either original registration to gain room.
A new member D can help a fresh operation. It cannot enter this one.

`MailConnectionRoute.ClusterVisits` owns the original membership and the unvisited identities for one group.
It removes the chosen identity before preparation. Same-destination setup retries belong to that visit. A qualifying failure
returns control to the pool for a fresh choice, with the remaining selection budget and the same cancellation signal.
Each choice records the failure kinds that allowed the current caller to skip a member. That member can still recover before
the next choice. When all remaining members are excluded, the route records definitive skips in the diagnostics.
A busy group cannot advance the route.

The [routing model](../../tools/mail-execution/Routing.tla) checks `ChoosesAvailablePeer`, `FiniteMembership`, `OnlyOutagesAdvance`
and `PinnedSubmission`. [PoolRoutingCapacityTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolRoutingCapacityTest.java)
holds B in SMTP submission while A fails. `afterSetupFailsCurrentRoomChoosesTheNextOriginalMember` checks C's headers and
sending allowance with zero and positive waits. `aLaterSelectionWaitsOnlyForOriginalMembersAndHonorsCancellation` keeps B
and C busy while D joins, then checks cancellation or C's return.

### Inspecting routes

[DeliveryRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/DeliveryRoute.java)
takes the registered members from each reachable cluster once without selecting a pool, checking room or changing
recovery state. The original owner and its observer must match the captured registration. A brief scope protects
each endpoint read. A closed owner cannot be replaced by another Mailer that later acquires its Session.
An unreadable member leaves its own finding. The caller keeps the other destinations.

`BatchSupport.poolMembers` and `registerMember` share a monitor. A snapshot can therefore wait for publication
even though it needs no pool lease. Release the membership monitor before reading individual Sessions or
entering a destination’s diagnostic lock. The [wait inventory](../../tools/mail-execution/wait-contracts.json)
records this dependency for local previews and all-route probes.

A local preview projects the original Email through each destination’s settings and the mandatory locks on its path.
It remains available while the caller holds a pooled connection. For an all-route probe, the
[check for borrowed connections and physical pool work](06-pool-claims-and-leases.md#checking-while-borrowing) runs before membership capture.
A refusal therefore ends the whole request without reporting a problem with any relay.
The [settings callback rule](../adr/0016-bounded-async-admission-and-shutdown.md#checks-during-route-capture)
applies even when A is only previewing a draft. If a getter tries to probe all routes on B,
one of B's paths could lead back to A. Refuse before B can contact its first relay.
An admitted [all-route probe](02-mailer-lifecycle.md#closing-while-a-connection-check-is-running) uses one fresh
connection at a time. On a route from A through B to C, skip C if B closes before C admits the check. Once
C admits it, let C finish even if B closes. A later send makes its own routing decision.

Contrast that with A and B in one cluster and C configured as A's failover. B can finish
its own check and close without taking C out of service. In both arrangements the report
owes one finding per captured destination. In the first, the caller sees a reason for
skipping C and an unsuccessful inspection. In the second, the caller can see three
successful checks. [The same Java scenario](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeRouteClosure.java)
holds B's final reply in both arrangements.

Now close B before it starts. In both arrangements, keep B's row with a reason for
skipping it. The overall report is unsuccessful and the caller remains uninterrupted.
C still gets its turn when B was only a cluster member. The test pauses a preceding
stage so the result is independent of the order in which the cluster lists its members.

An interruption observed during route capture or local preparation can prevent even the
first connection. Checking the current flag only when moving to the next route would miss
an earlier interruption cleared by a later callback.

If C refuses a recipient, the next eligible relay can still be checked. If the inspection thread is
interrupted during the exchange or while releasing C, keep the replies, complete cleanup and skip
the remaining relays. The [interruption record](../adr/0020-dedicated-smtp-connection-diagnostics.md#remembering-an-interruption-across-routes)
survives a socket close that clears the flag, including close called from inside a pending read.
An interruption first seen while releasing A affects
only the overall result. [ProbeInterruptionContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeInterruptionContractTest.java)
checks what the next relay actually receives as well as what the reports say.

[RoutingConformanceTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RoutingConformanceTest.java) lets B fill before preparation or during A's greeting. It also replaces B on the same Session before and after the first binding. `RefusalPreserved` checks that a stricter stage still sees an earlier refusal. A new registration can take a fresh send but cannot join the original traversal. [RetiredRouteMembershipTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetiredRouteMembershipTest.java) supplies a retained snapshot after every original member retired. Retirement by itself cannot justify contacting another relay.

A single failed connection can carry several restrictions. If one provider exception
reports both a rejected login and a certificate verification failure, continuing requires
both permissions. Capture the causes before taking the recovery monitor. Keep the two
restrictions independent even when another failure replaces one of them.

An interruption visible on the acquiring thread can disappear during exception
inspection or provider disposal. Remember it at handoff and restore it after cleanup.
An interrupted connection attempt cannot authorize moving to the next relay or
recording an outage. When a recheck is cancelled, another caller can become its owner
while the old connection is still being disposed of. The old owner still owes disposal.
A pool can still be full during that interval.

## When two stages share a cluster

Suppose A and B share a cluster and B has a route to C. A permits continuing after an authentication rejection. B does not. One member refuses credentials and another reports a temporary outage. The final outage alone cannot justify moving to C.

```mermaid
flowchart LR
    A[Stage A] --> First[Visit pinned members once]
    First --> Facts[Keep one cause per kind]
    Facts --> B{Does B permit all causes?}
    B -->|Yes| C[Consider C]
    B -->|No| Stop[Stop before C]
```

`MailConnectionRoute` keeps a `ConnectionSetupFailure.FailureHistory` per cluster for one pass. A failed visit contributes its own failures and the current destination's restrictions. A permitted skip contributes every kind in the incident snapshot. `PoolCapacity` applies the same test to a read of recovery state. Each stage checks its own policy without taking another turn on the balancer. A fresh pass can reconsider due members. Retained connections keep their existing lifetime and the next email does not inherit the previous pass's failures. Clear the effective Message-ID before moving on, since the next pool can refuse selection before preparing an Email.

The [initial search](../adr/0029-smtp-submission-failover.md#when-another-send-learns-something-new)
has one decision per visit. If a separate connection succeeds after this send encountered a refusal,
that refusal still counts at B. Conversely, a new refusal published after this send finished visiting
A can affect the next search without changing this one. Between batch emails, a proposed switch
still has to pass the [recovery checks](../adr/0029-smtp-submission-failover.md#recovery-between-batch-emails).
`ConnectionFailoverTest` fixes the order of the two observations in both directions.

An unvisited peer can retire while another member is connecting. Its replacement cannot join, and retirement cannot erase
an authentication failure the first choice already observed. The next stage still checks its own permissions against that evidence.
[ConnectionFailoverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ConnectionFailoverTest.java)
exercises this in `aDepartingPeerCannotEraseTheAuthenticationFailureSeenByAnEarlierStage`.

## Monitors and fences

| State/resource | Protection | Work explicitly outside the monitor |
| --- | --- | --- |
| Session/Properties ownership and converter retirement | The actual Session Properties monitor; exact Mailer-owned token | Configuration callbacks, pool registration/shutdown, waiting, proxy and network work |
| Failure kinds, settled cleanup, timestamp, backoff, generation, recheck owner and notice | `ConnectionRecovery` monitor | Provider exception inspection, connection acquisition, waiting, proxy work, cleanup, logging and callbacks |
| Captured registrations and route history | Operation's executing path | No global route monitor; pinned selection preserves registration identity |
| Delegated participant use | Existing `MailSendOperations` lifecycle monitor | Route work executes after admission; no delegation to the participant's executor/observer |
| Stop actions | Existing `MailSendControl` registration fences | Recheck ownership is released by an idempotent stop registration |
| Background allocation permission | Generic pool's opt-in allocator gate consults destination prerequisites and recovery state | Refusal defers replenishment before reserving capacity; it is not an allocation error |

The recovery state advances the generation when it assigns a due recheck. The visit carries the authority to recheck. Each physical observation captures the current generation when it starts and records its visit owner, if any. Independent/background work has no visit owner;
it never borrows the active recheck's lifetime. It can publish once, while that generation remains current and its owner remains open.
Failure leaves the generation open so an overlapping connection can still demonstrate recovery. Success and a deliberate due recheck
advance the generation. Closing/cancelling a visit retires only its own observations, without discarding independent work in that generation.

Recovery and the sending scope's lifetime are separate. The visit closes after acquisition settles; the returned scope retains the connection and participating Mailers through submission and cleanup. A send still running cannot hold recheck ownership or block a new incident's due recheck. Closing an older visit cannot retire a replacement. A successful setup resets connection preference, not sending allowance. Healthy connected leases can also supply usable-connection evidence.

### Publication rules

| Event under the recovery monitor | State change | Effect on other observations |
| --- | --- | --- |
| Current observation fails | Merge its kind and any failed cleanup. Update the time. Advance backoff at most once per recheck visit. | Keep its generation open for a concurrent success |
| Current observation succeeds | Clear failure/backoff and advance generation | Ignore older results, including late failures |
| One caller starts a due recheck | Keep the incident, advance generation and assign its visit | Older attempts lose publication rights. Their callers still need permission to move on. |
| Owning visit closes or is cancelled | Fence unfinished observations from that visit | Do not affect a newer generation or replacement visit |
| Completed, closed-owner or old-generation observation reports | No change | Never resurrect an incident or clear a newer failure |
| Claim handoff is abandoned | Retire that observation without publishing | Neither outage nor recovery; unrelated observations remain valid |

This is a small internal state machine, not a general rules engine. Generation controls which connection window may publish; visit lifetime controls cancellation. They must not be collapsed into a revision incremented by every result: doing so lets one failed connection discard its concurrent peer's valid success.

Backoff advances once per failed recheck visit, not once per physical connection attempt. Immediate retries in the initial visit therefore leave the first recheck interval unchanged; retries within a recheck cannot skip later backoff steps. Accepted failures still update the timestamp, so the interval starts at the latest failed attempt. Recovery resets this count. Ordinary Mailers outside a configured failover route keep background replenishment enabled after failures when their destination supports independent background setup.

### Background connections must own their prerequisites

Authenticated SOCKS destinations retain foreground-only setup after removal of the local bridge. Pool maintenance therefore defers without starting proxy authentication or recording a false connection incident. Foreground acquisition uses the directly authenticated socket, and healthy leases remain reusable; anonymous SOCKS and direct SMTP keep normal replenishment subject to recovery eligibility. Logging-only and CustomMailer modes likewise do not start background SMTP work.

Deferred background allocation is not a physical SMTP outage observation. Deferral happens before allocator capacity reservation and before `connectionStarting()`, rather than letting an artificial failure change route preference. A genuine foreground setup failure through the authenticated socket still supplies normal evidence and can use failover.

```mermaid
sequenceDiagram
    participant S1 as Send one
    participant R as Recovery bookkeeping
    participant A as Primary acquisition
    participant S2 as Send two
    participant B as Failover destination
    S1->>R: claim due recheck under monitor
    R-->>S1: ConnectionRecoveryVisit
    S1->>R: Capture current generation for this connection observation
    S1->>A: connect outside monitor
    S2->>R: inspect same failed destination
    R-->>S2: recheck already owned, permitted skip
    S2->>B: acquire and send under B's rules
    A-->>S1: usable connection or setup failure
    S1->>R: publish once if generation current and visit open
    S1->>R: close visit after acquisition settles or on cancellation
```

Normal pool-capacity waiting and rate-limit waiting never mark an outage or select a failover destination. Failed acquisition must finish disposal, release unused allowance and retire stop registrations before another candidate starts. A suppressed cleanup failure stops routing rather than claiming successful disposal.

Eligibility can change even when no lease is returned. For example, A is in backoff and B is busy. When A's recheck becomes due, both capacity listeners and callers already waiting for selection must reconsider A. An eligibility signal requests another inspection under the original time budget. Only the winning visit can perform the recheck. A stricter policy that forbids bypassing the recorded failure must give the same answer during capacity observation and routing.

Cancellation/timeout after failed acquisition cleanup also stops routing, but the resulting stop exception retains the caught setup failure and its suppressed cleanup errors. `checkStoppedAfterConnectionFailure` does not call terminal failure translation for a candidate that may be remedied. Otherwise a first failed connection could freeze the operation's failure classification and interfere with later cancellation at a working destination.

### Claim identity and the submission boundary

`AllocationContext.getClaimIdentity()` is fresh for each started claim and survives narrowed budgets. The batch engine registers its
scoped observer before claiming the pinned selection, then removes the association in `finally` after settlement. Physical failure keeps
its originating owner. Physical success is deferred until usable lease handoff and the send control's cancellation check; healthy reuse
uses that same once-only observation. Background connections still use the independent Session observer.

`MailConnectionRoute` prepares a `ReadyMailSend` or `RoutedMailConnection` outside its connection-failure catch. It catches only the final
`RoutedConnectionScope.acquireConnection` call. That method owns setup and failed-setup cleanup and has no submission callback.
The route returns before `ReadyMailSend.sendAndClose` or `MailSendRetryingSubmission` prepares MIME. A failure from the provider or `CustomMailer` cannot return to that catch, even with diagnostics disabled. The [retry continuation](11-mail-send-retries.md#owners-and-boundaries) uses the selected destination and its retained scopes. It can reacquire a transport there without reopening destination selection.

`ConnectionSetupFailure` is internal routing evidence but also a `MailException`. When no route is configured, or its policy forbids continuation, callers can still catch the documented public exception family. The observer and asynchronous completion retain that same failure instance; connection setup does not manufacture a submission receipt.

## Retained scopes and shutdown

Suppose A reached C via B. While choosing the next connection, `FailoverSharedSends.RetainedRoute` runs the recheck inside the previous scope's `executeWithinOwners`. If a provider on A tries to close B synchronously, the [self-wait guard](02-mailer-lifecycle.md#why-withinoperation-is-a-context-marker) sees B. A new traversal for this batch may reuse existing lifecycle admission on the retained stages. If B has begun draining, the batch can stay on C. An independent send must still obtain its own admission.

The configured Mailer chain is fixed. A batch reconsidering the route starts at the initiator and stops at the stage that supplied its retained connection, or earlier if a stage is draining. Those stages already admitted this batch. The last stage may have selected a separate cluster peer. The route retains that peer too, exactly once.

The batch keeps each visited cluster's original set of registration observers. Between untouched emails, a fresh traversal can reconsider those identities using current room and recovery permission. The first traversal captures the group. On later visits the pool makes a single choice among eligible original members with room. A replacement with the same Session belongs to a later send. See `retainedBatchRechecksBothRoomAndPermissionAcrossTheOriginalCluster` and `reusingAPeersSessionCannotBringItsReplacementIntoAnExistingBatch`.

If A is full, or another sender wins the place after selection, the batch can stay on C and reconsider A between later
emails. It can finish entirely on C. Both selection and borrowing skip waiting for another borrower. A free place can
still take time to open or validate. A due recheck permits trying A. Contention alone leaves backoff and incident history unchanged.

After setup and temporary visits finish, `MailConnectionRoute.checkProposedRoute` checks the path that would carry
the next email. Suppose email one went through A → B → C.

| Next connection | Whose permission does the batch need? |
| --- | --- |
| Keep C | A and B, even when A is busy, B is draining or both refer to the same cluster. |
| Switch to B | A. A new refusal at A can rule out B even when B connected successfully. |
| Switch to A | Neither. This route bypasses no earlier stage. |

When keeping C, A and B make separate decisions. Suppose both stop on an authentication refusal and
the two stages use separate pools. A passes its check. Before B checks, another sender reports a refusal.

| Which stage refused? | Current decision | Next decision if the incident persists |
| --- | --- | --- |
| [A, after its check](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-after-a.json) | Send email two on C. | Stop before reading email three. |
| [B, before its check](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-before-b.json) | Stop before reading email two. | The batch has ended. |

The model covers one handoff. The Java replay offers a third email to verify that the late refusal is still binding.
If A and B share a registration, B checks the evidence available to it under its own policy.

Direct stages check their own incident. Pooled stages combine the original members’ current incidents with evidence
seen during this pass. A departing peer cannot erase a refusal, and a later outage cannot obscure an unresolved cleanup
failure. These checks do no selection or connection work. [Replay a refusal while keeping C](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-refusal.json).

If A refuses bypass before its check, the route [returns the unused B](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-refused.json)
and the batch closes C. A cleanup error stays suppressed on the refusal. If A’s incident arrives
[while C is being released](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-late.json),
it belongs to the next routing decision. Each stage has its own check. There is no lock across Mailers or provider work.

[RetainedPoolProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/RetainedPoolProgressTest.java)
puts two batches on each other's preferred relays. [RetainedPoolJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetainedPoolJoinTest.java)
places a competing borrower between selection and claim.
[RetiredRouteMembershipTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetiredRouteMembershipTest.java)
checks the same busy recheck with and without permission to bypass a prior refusal.

When A recovers, `RetainedRoute` makes A the connection owed to outer cleanup before closing C. Even a failed close leaves A accounted for. The next `iterator.next()` waits for C's cleanup and another stop check. This leaves B protected while C's lease can already be serving another borrower.

```mermaid
sequenceDiagram
    participant Batch as Retained batch
    participant A as Primary A
    participant B as Intermediate B
    participant C as Previous lease C
    participant Other as Another borrower
    Batch->>A: Try selection and borrowing between emails
    alt No room or a lost place
        Batch->>A: Check original members and A’s policy
        Batch->>B: Check original members and B’s policy
        alt Both permit the route and no stop
            Batch->>C: Read and send the next email
        else Stop or refusal
            Batch->>C: Release and leave the next email unread
        end
    else Usable B
        Batch->>A: Check permission to bypass A
        alt A refuses or a stop wins
            Batch->>B: Return the candidate
            Batch->>C: Close the original scope without reading
        else A permits the route
            Batch->>Batch: Adopt B
            Batch->>C: Retire the previous scope
            Batch->>B: Continue only if cleanup succeeds and the batch is live
        end
    else Usable A
    Batch->>Batch: Take responsibility for A
    Batch->>C: Retire old cancellation and release
    C-->>Other: Available after a healthy return
    C-->>Batch: Finish retiring the old scope
    alt Cleanup failed or stop observed
        Batch->>A: Settle A and leave the next email unread
    else Ready to continue
        Batch->>Batch: Read the next email
        Batch->>A: Submit on A
    end
    end
```

[BatchSwitchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BatchSwitchTest.java) pauses both sides of the pool return. Another caller finds A occupied and can borrow the same physical C after release. A late cancellation must leave that borrower connected. [ConnectionFailoverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ConnectionFailoverTest.java) exercises direct and pooled routes in `primaryRecoveryStillOwnsTheRetainedConnectionWhileChoosingTheNextRoute` and `eachAdmittedParticipantDrainsTheRestOfTheRetainedBatch`.

One live Mailer owns each Session and its Properties object. Construction claims it before installing destination-specific configuration; a second constructor is rejected, including cross-factory use and distinct Sessions sharing Properties. Graceful shutdown holds ownership through admitted work and pool disposal, then retires only that Mailer's token/converter. Failed cleanup retains the guard. The [pool ownership page](06-pool-claims-and-leases.md#session-ownership-before-registration) and migration notes cover independent Sessions and reuse after completed shutdown.

Suppose B closes after it was selected and another Mailer takes over its Session. Looking up B
through the Session would already run the new owner's code. `withCurrentMember` starts from
the captured pool registration, retains B and checks the registration again before reading a
single setting. If shutdown wins, a selected B yields a capacity failure. When B was only a
cached skip, its retirement supplies no new outage evidence. An earlier, independent outage
can still justify moving on. See [the ownership checks](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerSessionOwnershipTest.java)
and [the two peer paths](../../tools/mail-execution/OperationEntry.tla).

`FailoverSharedSends` preserves one lazy iterator. The first `hasNext()` precedes acquisition. Once a connection is retained, `next()`, observer handoff and every subsequent `hasNext()` run inside `executeWithinOwners`. A source calling blocking `close()` on any retained Mailer encounters the same self-wait guard as a send observer. Check the control before each source call. Between completed email/observer boundaries it may acquire a recovered earlier destination before releasing its current eligible connection. A failed recheck may retain the current one. `withOpenConnection` resolves the initial destination and then stays pinned; its application callback runs once.

With failover configured and the batch module available, these scopes retain a selected pool lease and count against capacity until release/invalidation. Without that module, they own a direct connection. Without failover, the existing simple-batch/callback path remains dedicated and non-pooled. Application work, rate waits and inline observers can therefore keep a failover scope's lease occupied; a nested send cannot borrow from the same exhausted pool until the scope releases it.

Connection wrappers are execution-confined, not independently thread-safe: only the owning execution sends and closes them. `ScopedMailSender` checks callback-thread identity before reading the delegate. Clearing that reference in `finally` ends access and releases the sender's reference to the route before cleanup, including when the callback throws. Both ordinary and failover callbacks use this guard. Cancellation can abort the underlying socket concurrently and invalidate the lease. The owning thread still finishes wrapper cleanup and waits for disposal. No monitor spans the send or callback to enforce this boundary.

Lease health and exception propagation answer different questions. If a callback catches a send failure and returns normally, a later cleanup failure still fails the scope. If an exception escapes the callback, try-with-resources preserves it and attaches cleanup failure to that escaping exception.

**Can the next borrower use this lease?** Say the callback catches a provider failure and then an unsupported exact email. [AcquiredMailTransport](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/util/AcquiredMailTransport.java) remembers that the lease must be discarded. A later local error or success cannot reverse that decision. A compatibility refusal alone leaves a healthy lease reusable.

Each send uses the [control for its scope](05-stop-registration.md). A batch shares one control across emails. A pinned callback gives each email its own. Check a local preparation failure against that invocation's identity while handling it. [LeaseHealthTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/LeaseHealthTest.java) checks what the next borrower actually receives in both failure orders.

A physical abort consumes the lease immediately, even when the provider subsequently confirms acceptance.
The next call on that pinned sender fails before preparation. Once the callback exits, an independent send
can claim a fresh transport. A deadline on the previous email must never cause a later borrower to try the
aborted transport, record a false outage and skip a healthy primary. See [the two-relay example](06-pool-claims-and-leases.md#a-late-deadline-on-a-pinned-email).

Participants admit delegated use through existing lifecycle scopes. The same-thread execution-owner stack includes delegated owners so closing a participant from its own callback fails rather than waiting on itself. Borrowed Mailers are not closed by the initiator; privately constructed named Mailers are. No monitor spans application callbacks or another Mailer's drain.

## Evidence and limits

[RecoveryConformanceTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RecoveryConformanceTest.java) allows either claimant to take the due visit but requires exactly one winner. A physical setup failure stays private until the claim settles. [ClusterProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ClusterProgressTest.java) sends through another cluster while validation blocks and advances a waiting selector’s recheck without returning a connection.

[SelectorRecoveryJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SelectorRecoveryJoinTest.java) leaves the other connection leased throughout. It retires a listener before or after the recovery deadline and checks that the selector still wakes. If the first owner gives up its due visit, another selector needs the withdrawal signal. The test waits for its subscription to return before releasing the first owner.

[RetainedScopeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetainedScopeTest.java) covers two messages. If closing the previous connection fails after acquiring its replacement, the operation must still close the replacement. Its failure is suppressed on the first failure. The [disposal scenario](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-disposal-failure.json) also requires the second email to remain unread. An open callback keeps its original connection even when the primary recovers.

- `SelectedMailerPreparationTest` controls A-only invocation selecting B, selected templates and executor preparation.
- `ConnectionRecoveryTest.onlyOneDueRecheckRunsAndItsCancellationFencesLateResults` uses a deterministic clock and stale observation, not timing thresholds.
- Its multi-attempt cancellation regressions verify that late success and late failure cannot overwrite a replacement recheck after an earlier retry failed.
- Recovery-transition tests cover both start and completion orders for overlapping success/failure, once-only publication, deliberate recheck generations and work begun after successful recovery. An old successful visit must not own later observations or block the next incident's recheck.
- `ConnectionRecoveryOwnershipTest` enumerates completion orders for two foreground owners plus background work, including cancellation and abandoned handoff. The unchanged public pool-free regression protects independent success during a cancelled recheck.
- Real asynchronous direct sends reproduce overlapping refusal/success and assert primary preference is restored in both completion orders, with and without diagnostics.
- Public-boundary tests cover `MailException` and exact observer/completion identity for sync/async, direct/pooled, ordinary sends and policy-disallowed failover. Retained-scope tests compare dedicated close with healthy lease reuse for batches and callbacks.
- Recovery tests count one backoff step per failed recheck visit, preserve the initial interval across immediate retries, and reset after success. Direct and pooled sends exercise the same schedule through the actual route.
- Builder-level tests cover absent, cleared and nested failover relationships. The real-pool regression observes background replacement after a setup failure before submitting any email; the configured-route counterpart requires an operation-led recheck before background replenishment resumes.
- `FailoverProxyContractTest` exercises real authenticated SOCKS and SMTP peers. Sync/async sends with a nonzero core pool do not record a pre-send incident or contact the alternative; a second send reuses the healthy primary lease. Genuine setup failure through the same proxy still uses failover. `DestinationConnectionObserverTest` pins the foreground-only gate independently of scheduling, alongside anonymous proxy and non-SMTP sending modes.
- `FailoverProviderContractTest.cancellationDuringFailedSetupCleanupRetainsItsEvidenceWithoutUsingFailover` blocks provider cleanup before public cancellation, then releases it with or without a cleanup error. Observed/unobserved and pool-present/pool-absent runs retain setup evidence and exact observer/completion failure identity, close once, invoke no provider send and open no alternative connection.
- `ConnectionFailoverTest.aDueRecheckDoesNotHoldOtherSendsAwayFromTheWorkingDestination` holds acquisition at a barrier while another send continues through the working destination.
- `ConnectionFailoverTest.ordinaryPoolCapacityTimeoutIsNotAFailoverIncident` holds a lease and checks that saturation does not contact the alternative.
- `ConnectionFailoverTest.lazyBatchReturnsToRecoveredPrimaryOnlyBetweenEmails` advances a controlled clock between messages; one iterator and one outcome per email are retained.
- `ScopedMailSenderTest` checks both send methods, receipt identity, owner-thread access and scope expiry. `ConnectionFailoverTest.openConnectionRejectsForeignAndEscapedSenderCallsBeforeAnySendWork` checks ordinary and failover callbacks, including invalidation before physical cleanup; its throwing-callback regression preserves the original exception.
- The retained-callback cleanup regressions cover direct and pooled failover, caught send failures followed by normal return or another send, and cleanup suppression on the exact escaping callback/send exception.
- `SmtpConnectionFailoverWireTest` uses local SMTP sockets for greeting loss, temporary setup rejection and mandatory-STARTTLS stopping.
- The upstream tests cover background allocation gating and physical connection observations. [BackgroundAllocationGateTest](https://github.com/bbottema/generic-object-pool/blob/2.9.0/src/test/java/org/bbottema/genericobjectpool/BackgroundAllocationGateTest.java), [ConnectionObservationTest](https://github.com/simple-java-mail/smtp-connection-pool/blob/5.2.0/smtp-connection-pool/src/test/java/org/simplejavamail/smtpconnectionpool/ConnectionObservationTest.java).

These controlled interleavings are not a proof against every application/provider deadlock. Full verification results belong in the implementation plan, not inferred from these diagrams.

## Infographic review

The shared [resource-layer infographic](inside-a-mail-send.md) remains accurate at its level: one entry/operation, existing executor, selected transport and once-only observation. Failover coordinates destination selection; it adds no send executor or message replay layer. Its entry-point companion table now says preparation occurs during executor execution. No replacement raster was generated.

## Separately configured submission retries

[Mail-send retries](11-mail-send-retries.md) may replay a safely refused temporary whole-envelope attempt on the already selected registration.
They never reopen this route, apply another destination's templates, or weaken the no-failover-after-provider-entry boundary. Partial or uncertain
acceptance and failed cleanup remain terminal. If a provider exits with an undeclared checked failure after
entry, a retained sender refuses further submissions on that connection. A later borrower needs a fresh
connection. No outage is inferred from that failure. Dedicated scopes remain dedicated unless connection
failover itself selected a pooled route.

## Reading capacity during recovery

`ConnectionRecovery.evaluate` gives inspection, pool selection and the final claim one interpretation of the current incident. Readiness is a snapshot. Only `openVisit` can recheck that decision and claim a due visit under the recovery monitor. Publish changes after leaving the monitor so a waiting selector or dispatcher can re-enter safely.

| Decision | Inspect capacity | Select or claim a connection |
| --- | --- | --- |
| Ready | Count this member if its pool has room | Eligible for selection. Claim a due recheck only when opening a visit. |
| Skip | Check other eligible members | Retain the reason so a later stage can apply its own policy. |
| Blocked by policy | Report unavailable | Explain the caller’s restriction with the original failure. |
| Blocked by cleanup | Report unavailable | Explain why cleanup prevents continuing, even if policy allows the incident. |

The eligibility snapshot derives these answers from the incident and the failure blocking this caller. The observation claims its right to publish once, under the recovery monitor, before recording either success or failure.

The incident supplies the failure time and backoff count. The caller's policy determines the recheck interval, so two routes can derive different deadlines from the same incident. A finite delay of `Long.MAX_VALUE` nanoseconds still counts down. When another operation holds the recheck there is no alarm to arm. Its release signals a fresh inspection.

`recordFailedConnection` determines whether disposal completed before taking the recovery monitor. `eligibility` reads that fact and applies the current caller’s authentication and certificate permissions to all recorded failure kinds. The original cause stays available for reporting. Neither the recovery monitor nor a shared pool selector needs to walk the provider’s exception chain. An incomplete disposal blocks the failing send and a subsequent lookup while that failure remains cached. `ConnectionFailoverTest.incompleteDisposalStopsRoutingAndRetainsTheSuppressedFailure` checks both sends with direct and pooled transports.

**Overlapping failures.** Suppose one send waits for the greeting. A second connection reports an authentication rejection and a third caller takes the due recheck. The first send finally gets a temporary refusal. It cannot change the incident because the recheck advanced the generation. Before switching relays, it must still apply its own policy to the rejection. [The late-greeting replay](../../modules/simple-java-mail/src/test/resources/mail-execution/incident-late.json) holds that reply open and checks whether the alternative actually received mail.

Each incident keeps one cause per kind, the most recent failure and any unresolved cleanup. An outage cannot erase an earlier rejection in either order. The clock determines when the primary can be tried. A current usable connection clears all restrictions for future visits. A [cluster already traversed](#when-two-stages-share-a-cluster) keeps its own evidence through the rest of that pass. See the [four failover models](../../tools/mail-execution/README.md#failure-evidence-and-retained-ownership).

[PoolCapacity](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/PoolCapacity.java) reads each member's recovery facts using the invoking policy. A due recheck can make a member eligible again. Only a sending operation may take the recheck. A listener's earliest eligibility alarm requests a fresh inspection and performs no network work.

[PoolCapacityWatch](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/PoolCapacityWatch.java) follows the primary even if the last fallback pool disappears between inspection and subscription. It keeps the configured route subscribed for its lifetime. A failed check after a route change retains the earliest observed recovery alarm. A fresh snapshot reconciles the additional member subscriptions. A listener can then learn that the primary is ready without an application wake-up.

Each recovery observation keeps the recheck deadline on its destination's monotonic clock. Both a waiting selector and a listener use the time remaining **after** inspecting the other destinations. If the recheck is already due, request a fresh inspection immediately. An operation that already owns the recheck signals its completion instead.

[PoolCapacityWatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolCapacityWatchTest.java) closes a fallback during subscription, advances the primary's clock during the second snapshot and checks that selection can inspect membership without calling the application's Session properties.

Ordinary acquisition waits when the eligible group is full. A batch already holding a connection can keep using it. A full pool alone cannot authorize a new failover stage. A skipped group can lead to the next stage only under the existing failure rules. The same guard keeps a permissive caller's authentication or certificate choice from granting another caller permission to continue. Earlier retained selections preserve their original identities.
