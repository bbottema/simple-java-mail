# Checking mail execution contracts

Suppose Billing wins the last place on the Mailer. You close its listener and wait for closure to finish. Can the next sender still find that place occupied by Billing’s unused grant?

A **counterexample** is one sequence that makes the answer yes. A model checker can find that sequence without having to catch two real threads at just the right moment. [ADR 0047](../../docs/adr/0047-predictable-mail-execution.md) defines the promises. The [concurrency guides](../../docs/concurrency/README.md) explain how Java implements them.

## Run the checks

Use Python 3.10 or later and Java 17 on the path. From the repository root run

```shell
python tools/mail-execution/check.py
```

The first run downloads the [TLA+ tools 1.8.0 release](https://github.com/tlaplus/tlaplus/releases/tag/v1.8.0) to `~/.cache/simple-java-mail/tlc/1.8.0/`. The runner checks its SHA-256 digest every time. For an offline run, point `--jar` at a copy of that release. Each check gets an isolated temporary directory, one worker and a 512 MiB heap. The JAR and models stay outside the Java library and Maven lifecycle.

For a short run or to check the runner itself, use the commands below. The runner tests include small model checks with the pinned JAR.

```shell
python tools/mail-execution/check.py --model Admission --model Dispatch
python -m unittest discover -s tools/mail-execution -p "test_*.py"
```

The [workflow](../../.github/workflows/mail-execution.yml) defines three independent checks. GitHub Actions is disabled in this repository, so a push alone does not run them.

1. Run the model checker above to check the rules and reproduce known mistakes in deliberately faulty models.
2. [Compare the saved scenarios with the model](#verify-or-propose-scenarios) to check which answers are allowed.
3. [Replay the scenarios in Java](#replay-a-scenario-in-java) to see whether the Mailer gives one of those answers. Only this part runs with the regular Maven tests.

For TLC reports, look in `tools/mail-execution/target/` or set `--reports`. The runner exits unsuccessfully on missing or unexpected configurations, an incomplete check, an unexpected violation or a control that no longer finds the intended example.

## Read the result

- **Checked** means TLC explored the reachable states for that configuration without breaking the specified rules.
- **Expected failure** means the model deliberately uses a faulty decision. The runner requires the named violation and a trace. A syntax error, a different violation or a clean run fails the control.
- **Witness** means a deliberately forbidden example was reached. This checks that the scenario is possible in the model. For instance, a listener can retire while a send it admitted is still running.

For the Billing example the control `Admission-Split` produces

```text
Join("listener") -> Allocate("listener") -> Close -> Drain
```

Billing joins the queue and wins a place. In this variant, the grant has yet to become visible to the listener. Closing misses it. The listener reports that it has finished while the gate still counts its place. The normal model assigns a place and owner in one step. The Java regression holds timer installation open after that step and asks a second caller to reserve the place immediately after retirement.

A trace can also show a cycle. `Dispatch-Advisory` lets Orders take the last place just before Billing checks, every time. Both executors run. A FIFO grant lets Billing wait its turn. For a trace that ends in stuttering, inspect what would have to happen for the last state to change. In `Admission-Wait` only an application executor can run the abandoned task. Closing a listener must still finish without that executor.

## Replay a scenario in Java

The [reviewed scenarios](../../modules/simple-java-mail/src/test/resources/mail-execution/manifest.json) are ordinary test resources. To reproduce Billing’s unused grant, run this from the repository root with JDK 17 and Maven. Neither Python nor TLC runs during the Java build.

```powershell
mvn -pl modules/simple-java-mail -am test "-Dtest=AdmissionConformanceTest" "-Dexecution.scenario=listener-granted-close" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dlicense.skip=true"
```

Look for `SJM-REPLAY listener-granted-close` in the current run. An unknown ID or a scenario selected with the wrong class fails. For timer cases use `AlarmInstallationConformanceTest` and, for example, `-Dexecution.scenario=alarm-revoked`. For any other case, use its `suite` as `-Dtest` and its `id` as `-Dexecution.scenario`. To run the whole harness, follow the [test guide](../../docs/TESTING.md#replay-capacity-scenarios).

Here is what the [listener scenario](../../modules/simple-java-mail/src/test/resources/mail-execution/listener-granted-close.json) reports if a faulty implementation detaches the callback without returning the place.

```text
listener-granted-close (RetirementReturnsGrants) step 2
Inputs [hold-grant, retire]
Observed [installing=open/held]
Expected retired=[retired/free]
Actual retired=retired/held
Replay with -Dtest=AdmissionConformanceTest -Dexecution.scenario=listener-granted-close
```

A barrier timeout means the driver could not reach the checkpoint. Investigate the blocked effect or the fixture first. A mismatch means the Java observations have ruled out every permitted history. The [matcher](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionScenario.java) filters entire histories after each observation. It also checks checkpoint order and requires the last observation.

## Verify or propose scenarios

```powershell
python tools/mail-execution/check.py --verify-scenarios
python tools/mail-execution/check.py --propose-scenarios tools/mail-execution/target/proposal
```

Verification reads the reviewed fixtures without rewriting them. Proposal requires a new or empty directory outside the reviewed fixtures. Compare the proposal with `modules/simple-java-mail/src/test/resources/mail-execution/` before adopting changes. Keep historical scenario IDs. Review the input order, identities, checkpoints and **every** permitted history. Reordering equivalent histories is harmless. Adding or removing one changes the accepted behavior.

1. [Read the trace](execution_trace.py). The runner exports JSON with `-dumpTrace json`. Rebuild the graph by state ID, validate edge endpoints and distinguish sets from the arrival queue. A closing edge records a cycle. A self-edge records stuttering even if TLC labels it with the preceding action.
2. [Identify the inputs](scenarios.py). The source column names the control, witness or specification that motivates a schedule. A faulty FIFO decision supplies the two arrivals, never the winner. The abandoned-task case keeps the stutter as provenance, drops unrelated callers and runs the detached task once after closure. A successful safety check has no counterexample. Its extra schedules come from the reviewed catalogue. Unknown actions and unmapped scheduling changes require review.
3. [Ask the accepted model](scenario_model.py). Each registered profile supplies the model, starting state, legal steps, bounds and checks. The schedule invokes model actions under those settings even when a faulty variant suggested the inputs. [Replay.tla](Replay.tla) projects admission and timer observations. [WorkerReplay.tla](WorkerReplay.tla) projects completion and room for a competing caller. Schedule position and history distinguish paths that meet again. The `AlreadySeen` invariant intentionally fails on each new complete history. Only that goal excludes previously collected histories. The final pass must exhaust the search. A blocked prefix, zero completions or more than 16 distinct histories per scenario fails verification. This is a tooling bound.
4. [Drive Java independently](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AdmissionConformanceTest.java). Each driver controls inputs and reports facts. Only the matcher decides whether those facts agree. The Java-only boundary checks include SMTP acceptance, the original scheduler exception and the effect of firing an old alarm after a new reservation.

The manifest and catalogue must agree. Each v2 fixture records its stable ID, source, guarantee, model, accepted variant, bounds, constants, driver, JUnit suite, actor roles, coverage tags, cycle classification, ordered inputs and named checkpoints. The [Java driver registry](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionDriver.java) independently checks which combinations it can reproduce before any work starts. Each row of `histories` has one value per checkpoint. A single input can cross several checkpoints. For example, an immediate Java reservation combines joining and winning a place. A queued handoff has done neither. Raw TLC dumps, generated modules and logs stay in the reports directory.

## Reference coverage

| Case | What the driver controls and checks |
| --- | --- |
| [Listener transfer](../../modules/simple-java-mail/src/test/resources/mail-execution/listener-transfer.json) | Closing starts after callback entry. The callback spends its grant on its own thread. The registration retires while the send is outstanding. Repeat with a blocked CustomMailer and a loopback relay holding the final DATA reply. Extend the witness past retirement through the send’s finish. |
| [Unused grant](../../modules/simple-java-mail/src/test/resources/mail-execution/listener-return-race.json) | Run both orders of callback exit and closure. They lead to the same retired state. The earlier observations differ. |
| Pre-entry and abandoned tasks | Close while a granted place is waiting for its alarm or while the task is still queued. A late task cannot enter or take a successor’s place. |
| [FIFO](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/FifoReplay.java) | Occupy the worker, then put two requests through the same admission gate with the listener’s interest controlled by the test. Observe first choice, withdrawal and reuse. The separate public listener test below covers actual dispatcher handoff. |
| [Timer installation](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AlarmReplay.java) | Close before a request or while it is queued. After grant, reject or install on either side of shutdown. Expire an installed alarm before shutdown. Repeat rejection and shutdown without choosing the winner. |
| [Successful worker release](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WorkerReleaseTest.java) | Use the built-in executor, a real SMTP receipt and a second caller. Hold the inline observer or its handoff, then a synchronous future continuation. Repeat with a spare waiting place. |

The timer cases cover all 13 state-changing edges in the one-place `AlarmInstallation-Safety` graph. Its five terminal self-loops mean no further work. Java needs an occupied worker to keep a request queued before allocation. The waiting checkpoint measures unused reservations only. The driver also checks that no alarm was requested. In the [rejection race](../../modules/simple-java-mail/src/test/resources/mail-execution/alarm-race.json), shutdown observes whether the grant is still held in the same gate decision that drains admission. A scheduler throwing earlier does not establish who won.

### When a successful send returns its place

A second caller wants to reserve a place as soon as the relay has accepted the message. Does the Mailer have room? In these schedules one worker handles a single successful send. Each probe tries to reserve one place and immediately returns it. The first part of each observation describes the same completion future throughout. The second says whether the probe succeeded.

| Scenario | While reporting | While a synchronous continuation runs | After task exit | Later callback |
| --- | --- | --- | --- | --- |
| [Inline observer, no queue](../../modules/simple-java-mail/src/test/resources/mail-execution/worker-inline.json) | `pending/busy` | `complete/busy` | `complete/free` | Already ran |
| [One waiting place](../../modules/simple-java-mail/src/test/resources/mail-execution/worker-buffered.json) | `pending/free` | `complete/free` | `complete/free` | Already ran |
| [Deferred observer, no queue](../../modules/simple-java-mail/src/test/resources/mail-execution/worker-deferred.json) | `pending/busy` during handoff | `complete/busy` | `complete/free` | `complete/free` |

The waiting place explains why a reservation can succeed even though the worker is busy. While the worker is blocked the driver holds that reservation and requires a second request to fail. After exit it claims both places together. It checks the accepted receipt by identity and counts the messages received by the loopback server. A stopped queued send has [different reporting obligations](../../docs/concurrency/03-executor-admission.md#race-reporting-and-removal-finish-in-either-order).

[SendRetry](SendRetry.tla) separates release of the transport, the start of notification, completion, the end of the initiating scope and worker exit. The successful-send projection observes only completion and admission. Its Java driver exercises an ordinary send. It makes no claim about delegated Mailer lifetime or retained scopes.

## Replaying a handoff across domains

The four groups below use the same [manifest](../../modules/simple-java-mail/src/test/resources/mail-execution/manifest.json) and matcher as the reference cases. Pick the handoff that explains your change. The Java driver can hold an external event, such as a pool reply, and must then observe the decision that SJM makes.

### Admission and reservations

Billing has an offer but no place yet. Another caller takes the last place. Billing starts waiting and a direct request can join behind it. The [admission driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AdmissionHandoffTest.java) holds the gate across withdrawal, release and an immediate attempt to reserve. Billing cannot run between those events to remove its own stale ticket.

| Who is waiting when the place returns? | Can a newcomer take it? | Next claim |
| --- | --- | --- |
| Billing | No | Billing |
| Billing, then a direct request | No | Billing, then the direct request |
| Billing has closed, direct request still waiting | No | Direct request |
| Billing has closed, nobody else waiting | Yes | The newcomer |

Orders then gets an opportunity to use the returned place. With two places the [spare-opening case](../../modules/simple-java-mail/src/test/resources/mail-execution/spare-opening.json) releases both before a waiter resumes. The waiter must announce the spare and its held grant must count only once. [AdmissionHandoff](AdmissionHandoff.tla) reuses the FIFO actions in [Admission](Admission.tla). Untimed reservations stand in for occupied places in Java. The separate [direct pool test](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DirectPoolClaimTest.java) expires a pending reservation and gives its place to a successor before the old check reports room, saturation or failure.

### Dispatch and pool replies

[ListenerRotation](ListenerRotation.tla) adds a replaceable third registration to the two stable listeners.
The faulty [saved turn](ListenerRotation-Forget.cfg) disappears with its owner. Orders can keep missing every
opening while Billing continues. The corrected model checks both stable listeners under recurring replacement,
with either an active or paused third listener. [ListenerAlarm](ListenerAlarm.tla) separates an elapsed deadline,
delivery of the alarm and another registration's inspection. One control cancels the last refresh and another
restores a source that is waiting for work.

[ListenerContinuityTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ListenerContinuityTest.java)
replays `listener-retire-*` and `listener-due-*`. It controls the return of a grant and timer delivery. The actual
dispatcher chooses the next registration and decides which listeners may run. [Inspection schedules](inspection_cases.py)
map those events to observable checkpoints.

### When Bulk keeps getting there first

[MixedListeners](MixedListeners.tla) gives Orders and Bulk one worker and one SMTP connection.
Orders needs a pool opening too. If the worker runs every pool check during Bulk's send, each answer can
be negative. [The old scheduling rule](MixedListeners-Late.cfg) reaches that cycle even when every lookup
and send finishes. The corrected model lets a new pool signal prompt a read of published room. It checks
recurring service under worker, inspection and send progress with a stable route and both outboxes ready.
It checks Bulk separately when the shared inspection stalls or an external borrower holds the pool full.
That last control follows admission and release by a prepare-ahead handler that can return its grant unused.

[Four Java schedules](inspection_cases.py) cover publication before and after the return, loss of a connection
to another caller, and a new restriction before callback entry. [MixedListenerReplayTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MixedListenerReplayTest.java)
observes the first and next offers, the resources held and returned, and whether the handler entered.
Separate controls reject a lost opening during publication, provisional offers on a signal alone, stale room
after recovery, erased evidence after a sibling inspection and entry without a final check.
[Listener guidance](../../docs/concurrency/15-capacity-listeners.md#when-the-pool-returns-before-the-next-inspection)
describes the Java owners. The bounded model checks service, without promising an equal split of completed sends.

### Wake-ups and the final check

What happens if Billing wakes just after the dispatcher has checked both outboxes? [Inspection](Inspection.tla) lets a request race the end of an empty pass. The [lost-wake control](Inspection-Lost.cfg) ignores a request while the inspector is busy. The [duplicate control](Inspection-Double.cfg) schedules every request. Both violate the contract. The accepted model also checks eventual service of ready notifications while the dispatcher stays open, assuming producers finish posting and scheduled inspections run.

The [four schedules](inspection_cases.py) place a wake before a pass, after the last read, twice in that gap or after the dispatcher goes idle. [InspectionHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/InspectionHandoffTest.java) captures the actual worker submissions and delivers the wake at the gate's publication boundary. It checks how many passes were submitted, which callback ran and whether any work remains. It never writes the inspection state. Pool readiness and callback completion have their own checks below.

A grant expires while the final pool check is in flight. A second caller reserves the returned place. Can the old callback enter? What happens when the new caller gives the place back?

The [pool schedules](dispatch_cases.py) cover expiry alone, either order with an application wake or a pool change, and all six orders with both signals. With room at the reply, none of those eleven schedules allows entry on the expired grant. A newer application wake preserves demand for a fresh grant. A pool change alone leaves the source parked. Compare [a pool signal before expiry](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-expiry-se.json) with [a wake before expiry](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-expiry-we.json).

| What happened? | What permits another attempt? |
| --- | --- |
| Shared lookup returned full | A later pool signal can qualify a grant through a previously eligible registration that now reports room. Otherwise a signal or application wake prompts another inspection. |
| Shared lookup failed | Discard remembered members. Wait for a fresh pool change or application wake. |
| Final check found a full pool | Demand remains active. A new opening can trigger another check. |
| Final check failed | A pool change or application wake. Returning the admission place alone is insufficient. |
| Executor refused an offer | A new signal, including one received after the offer but before rejection. |
| The current callback found no work or threw | An explicit wake. An older callback cannot erase a newer wake. |

[PoolRecheckTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolRecheckTest.java) and [CallbackOverlapTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CallbackOverlapTest.java) drive a real registration and admission gate. [DispatchReplay](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DispatchReplay.java) supplies the clock, shared availability and final pool answer. After an inspection completes, the driver can observe that no work was offered without waiting for a timeout. The [overlap model](Dispatch.tla) and [pool model](PoolCheck.tla) make separate decisions. The Java tests for the [shared dispatcher and watcher](../../docs/concurrency/15-capacity-listeners.md#regression-evidence) still cover how the answers reach a registration.

### Execution and cancellation

A queued send that never started owes two acknowledgements. Its wrapper must leave the executor and the reporter must take the result. The second acknowledgement releases the place. In [one ordering](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-removal.json) the reporter is busy. In [the other](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-finished-before-pickup.json) the application already sees cancellation but the worker still has the inert wrapper.

The [execution driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionHandoffTest.java) also lets a worker pick up the wrapper during removal and stops a retry during worker creation. The [projection](ExecutionHandoff.tla) distinguishes an accepted send, cancellation with no SMTP receipt and cancellation retaining the first refusal. Java checks the exact 451 receipt, failure identity and number of messages seen on the wire. The model folds both physical removal and exit of an inert task into `WithdrawTurn`. Java exercises both paths.

The successful-send cases cover a rejected observer handoff, a borrowed worker and a one-email batch. Their common observation is when the executor has room again. The batch keeps its transport through per-email notification. These cases do not establish delegated ownership across a multi-email route switch.

### Routing and replacement

A refuses setup with 421 and B has become busy. [RoutingReplay](RoutingReplay.tla) supplies the relay responses. The [Java driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RoutingReplay.java) pauses the real selection or the server greeting. It never names a winner to the selector. C must be an eligible original member to take the send. The relay checks also exercise a cold connection, a reused one, selected headers, the effective message ID and C's sending limit.

A replacement using the very same Session has a new registration identity. A fresh send may reach it. A send already committed to the old registration cannot switch to it. The [strict-stage example](../../modules/simple-java-mail/src/test/resources/mail-execution/route-strict-inspect.json) removes a member after its previous refusal was seen but before selection finishes. A later stage must still apply its own policy to that refusal. [RetiredRouteMembershipTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetiredRouteMembershipTest.java) separately checks an exhausted retained membership snapshot at the route boundary.

The [routing schedules](routing_cases.py) distinguish a zero wait from a positive budget. The model uses a single wait tick and one healthy outside relay. Java drives the real pool with loopback servers. The bounded finishing steps allow shorter terminal paths to stutter, and the final checkpoint requires a decision.

## Which caller owns the next decision?

The [catalogue](scenarios.py) also checks the following races. Each row links the schedule to the model that decides its permitted outcomes. The Java tests deliberately delay a real effect, such as a worker starting or an alarm being installed. They compare what a caller can observe while that effect is still outstanding.

| Caller’s question | Schedule and specification | What Java must show |
| --- | --- | --- |
| Can a stopped retry free a permit twice? | [Retry schedules](retry_cases.py) · [RetryPermits](RetryPermits.tla) | Three tickets compete for two permits. Withdraw one before or after dispatch. Only reporting releases that permit, and closing the old ticket again leaves its successor alone. |
| Can I spend a reservation while its alarm is still waiting to run? | [Expiry schedules](expiry_cases.py) · [ReservationExpiry](ReservationExpiry.tla) | The deadline applies at entry and consumption. An old alarm can never free a successor’s place. |
| Who finishes an accepted job when the worker dies? | [Replacement schedules](replacement_cases.py) · [WorkerReplacement](WorkerReplacement.tla) | A new worker runs the job or the caller receives a failure. A restored worker cannot send a withdrawn job. |
| Can a callback accepted by my executor run after I pause and resume? | [Registration schedules](publication_cases.py) · [PublicationReplay](PublicationReplay.tla) | The old task drains without entering. A running callback may return. Closing waits only for work that still belongs to the registration. |
| Can a late pool reading wake the wrong listener? | [Watch schedules](publication_cases.py) · [WatchLifetime](WatchLifetime.tla) | Retiring a watch detaches it. A new watch can inspect independently. If a route switch fails, the relevant pool and recovery subscriptions must still work. |
| What if a timer fires before its own scheduling call returns? | [Retry schedules](retry_cases.py) · [RetryTurns](RetryTurns.tla) and [RetryGuard](RetryGuard.tla) | A late failure cannot settle a newer retry. A blocking close must fail fast on each retained owner during the handoff. An unrelated Mailer can close. |
| Is the earlier refusal still mine? | [Provider schedules](evidence_cases.py) · [ProviderEvidence](ProviderEvidence.tla) | Before re-entry the original refusal remains available. After re-entry only the new invocation can contribute a receipt. |
| Can two senders both test the same failed relay? | [Recovery schedules](recovery_cases.py) · [Recovery](Recovery.tla) | Either caller can win the due recheck. Exactly one can hold it. An old connection result cannot replace a newer decision. |
| Can an open connection move back to the primary? | [Retained schedules](retained_cases.py) · [RetainedScope](RetainedScope.tla) | A lazy batch can switch for an untouched email. An open callback stays pinned. Either way, clean up every acquired connection even if closing the previous one fails. |

### Timing and identity in the Java drivers

[ReservationExpiryTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReservationExpiryTest.java) advances the clock independently of the scheduler. Compare [no intervening caller](../../modules/simple-java-mail/src/test/resources/mail-execution/expiry-no-probe.json) with [a successor claiming first](../../modules/simple-java-mail/src/test/resources/mail-execution/expiry-before-entry.json). Successful transfers use the built-in executor and logging-only sending, so no SMTP acceptance is inferred from them.

`expiry-before-drain` and `expiry-delayed-alarm` both advance past the deadline and drain the gate. Only the first delivers the alarm before drain, so only that handle remembers expiry. These schedules isolate the gate after Mailer entry. `MailSendQueueTest` separately calls a closed Mailer with an expired handle and observes refusal at entry. `MailSendAdmissionTest` blocks alarm installation to check that `spare-opening` is already visible even if scheduling later fails.

The `callbacks-resume-*` cases separate resuming one source from telling it about new work. A resume rechecks a rejected offer or an unreadable pool. An empty queue stays quiet even if a sibling continued. A wake during the pause still counts. The Java controls also exercise notification-only callbacks and an executor that runs a task inline and then throws.

[ListenerPublicationTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ListenerPublicationTest.java) realizes a queued offer at four distinct boundaries in Java. It can be waiting on an executor, at the head of the FIFO, installing an alarm or awaiting a final pool reply. [WatchLifetimeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WatchLifetimeTest.java) controls the reply while real subscriptions change. [DispatchProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DispatchProgressTest.java) separately checks registration during an opening, two live sources contending again, replacement during an old inspection and a blocked logger.

[WorkerReplacementTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/WorkerReplacementTest.java) uses loopback SMTP and a controlled thread factory. A queued retry arrives with a real 451. The worker model starts at this handoff. It folds the reporter and withdrawal acknowledgements into the retired turn, while [SendRetry](SendRetry.tla) checks the two orders separately. [BufferedWorkerStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BufferedWorkerStartupTest.java) checks the JDK path where a null thread factory leaves a buffered job without a worker.

[RetryTurnTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryTurnTest.java) supplies a controllable scheduler to the operation owner and runs real submissions. Two 451 replies and a 250 must produce exactly three identical uploads and one terminal result. With a competing reservation, a rejected retry and a cancellation both retain the 451 but finish differently. The replay models contention as a rejected handoff. The Java driver claims the actual place. [RetryEntryScopeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryEntryScopeTest.java) covers a nested, failing synchronous connection check during worker creation.

### Reading a provider result

[AttemptCleanup](AttemptCleanup.tla) separates optional recording from transport and allowance release. `AttemptCleanup-Skip` skips the releases on recording failure. `AttemptCleanup-Veto` lets the same failure veto a permitted retry. The `history-*` cases in `HistoryDecisionTest` distinguish both mistakes from a genuine release failure. `MailSendCleanupControlTest` also checks dedicated connections, exception identity and suppressed failures.

The [provider driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProviderEvidenceTest.java) uses the independent Jakarta Mail test adapter. It reports the number of invocations, the receipt evidence and how the send completed. Suppose the first invocation got a temporary whole-message refusal.

| Next event | Terminal observation | Meaning |
| --- | --- | --- |
| Reconnection fails | `1/451/failure` | The original refusal is still the last SMTP result. |
| Lookup throws another email’s refusal | `1/451/failure` | The foreign exception propagates, but its receipt stays with the other email. |
| The next invocation throws without a receipt | `2/none/failure` | The new attempt cannot reuse the original refusal. |
| The provider reports uncertain acceptance | `2/UNKNOWN/failure` | The provider expressly reports uncertainty. No automatic third attempt follows. |
| The server accepts and direct close fails | `2/ACCEPTED/cleanup` | Preserve the acceptance receipt and fail completion. |

Java checks the actual exception, suppression and receipt identities. Rate-limited cancellation uses an available allowance to isolate the pre-entry stop. The model tracks whether limiting was requested and abstracts allowance bookkeeping. [MailSendAttemptDiagnosticsTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendAttemptDiagnosticsTest.java) and the [handler tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/MailSendHandlersTest.java) check that optional detail failures leave the outcome usable and that concurrent sends of one Email stay independent.

### Recovery and the next email

`RetainedScope` and `BatchRetryJoin` check when a retained owner is required. `RetryEntryScopeTest` adds Java identity and nesting checks. It holds A, B and C plus a selected peer D, releases D through B during an inline call, and checks that a failure retaining D rolls back C and B.

[RecoveryConformanceTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RecoveryConformanceTest.java) races two claimants without choosing a winner. It also delays settlement of a failed pool claim and checks cancellation and disposal failures. [ClusterProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ClusterProgressTest.java) makes a separate cluster actually send during a blocked provider check. A controlled recheck timer can wake a waiting selector without a lease returning.

The [retained driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetainedScopeReplay.java) begins with C serving email one. It uses controlled Jakarta transports and real pool registrations for the cluster cases. A and B can become eligible again, B can close during A’s setup, or B can be replaced under the same Session. If closing C fails after acquiring A, the caller must see C’s failure, with any failure closing A suppressed. The lazy iterator must still have yielded just one email. The model observes who owns the connection and when it is released. Java checks the physical closes, callback count, message identity and iterator reads.

### Failure evidence and retained ownership

[ADR 0029](../../docs/adr/0029-smtp-submission-failover.md#failure-evidence-and-retained-ownership) covers four decisions with different lifetimes. The [failover schedules](failover_cases.py) keep their inputs separate from the outcomes computed by the accepted models. To check just these models and their faulty variants, run

```shell
python tools/mail-execution/check.py --model LeaseHealth --model Incident --model RecheckVisit --model BatchSwitch
```

| Lifetime | Controlled inputs | What Java observes |
| --- | --- | --- |
| [One lease](LeaseHealth.tla) | A callback catches failures across at most two emails. Reverse the provider failure and local refusal, or follow either with a success. | [LeaseHealthTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/LeaseHealthTest.java) sends again on a pool of size one. The next borrower gets a fresh connection after a failure requiring invalidation. An unsupported exact email alone permits reuse. |
| [One incident](Incident.tla) | Two overlapping observations, one due recheck, four combinations of permissions and a fresh outage after recovery. | [IncidentTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/IncidentTest.java) compares inspection with the active visit. In `incident-late` a loopback relay holds the greeting until a different attempt reports a rejection and a recheck takes ownership. The older caller must still stop before the alternative. |
| [One due visit](RecheckVisit.tla) | Two attempts at ticks 10 and 15, with a possible cancellation, independent success or replacement owner. | [RecheckVisitTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RecheckVisitTest.java) checks that the doubled interval of 20 expires at tick 35. A late success from the cancelled owner cannot retire the replacement. |
| [One switch](BatchSwitch.tla) | Email one finished on C via B. A recovers. Stop, expire, close B, fail cleanup or lend C again while changing connections. | [BatchSwitchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BatchSwitchTest.java) tries to claim A while C is closing and borrows C after its pool return. Check the physical connection, B's drain, the next iterator read and both releases. |

For example, count a backoff step per socket in a disposable build. `visit-two-failures` then observes `waiting` at tick 35 instead of `due`. Omit the stop check after the handoff and `switch-cancel` can observe two iterator reads even though both leases are free. The first wrong checkpoint matters in both cases.

The models take failure classifications as inputs. Separate Java tests exercise the provider, wrapper and cleanup exception chains. In the switch model, termination assumes the pending replacement and disposal steps eventually run. The Java barriers put the actual pool return on either side of cancellation.

## When owners share a decision

A worker dies with a retry in its queue. Returning a place sounds right. But has the completion thread taken responsibility for the retry yet? The worker and the admission gate each have only half the answer. The [worker and scope schedules](joint_cases.py), [listener visits](inspection_cases.py) and [completion cases](completion_cases.py) let the corresponding decisions interleave. The Java tests then drive the corresponding Mailers through the same external events.

| Schedule | What the application can observe | What would expose a mistake |
| --- | --- | --- |
| [Listener visits and admission](DispatchAdmissionJoin.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DispatchAdmissionJoinTest.java) | Billing returns one place before, between or after two visits. Orders has work throughout. | Spending a turn on a full gate lets Billing win the next offer repeatedly. |
| [Stopped retry and reporting](RetryStopJoin.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryStopJoinTest.java) | A stopped ticket receives a late timer signal while its reporter is busy. | If cancelling the alarm throws, losing the pending report strands the permit and blocks shutdown. |
| [Terminal outcome](TerminalPublication.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/TerminalPublicationTest.java) | After cleanup an optional detail is unavailable. The handle still carries the actual result and the send’s own evidence. | Losing the outcome or copying a foreign receipt breaks the agreement between observer, outcome and original completion. |
| [Retry, worker and reporter](RetryWorkerJoin.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetryWorkerJoinTest.java) | A 451 parks the retry. Its first place is free. Once the retry queues behind another task, a competing sender is refused. When the worker dies, the competitor can send while the reporter remains blocked. | After a failed replacement, the competitor can reserve only the dead worker’s place. Returning the retry’s place as well changes `competitor` from `pending/busy` to `none/free`. |
| [Pool watch and recheck](SelectorRecoveryJoin.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SelectorRecoveryJoinTest.java) | One connection stays leased. A listener retires while a selector waits for the other member to become eligible. The selector can wake from its alarm or from a recovery signal. Only one caller can take the due visit. | Disconnect both subscriptions and `wake` fails on the signal path. Omit the withdrawal signal and `withdrawal` fails when the next selector depends on the first owner leaving. |
| [Batch, retry and shutdown](BatchRetryJoin.tla) · [Java](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BatchRetryJoinTest.java) | A and B fail to connect. C accepts the first email and temporarily refuses the second. B can begin closing between emails, during the retry wait or during the second report. | Dropping B from the worker’s owners changes `worker` from `guarded` to `unguarded`. An external close must still wait through the report. The same worker can close B after the batch. |

In `join-retry-startup` the first worker expires before the retry comes back. A thread factory checks the gate while starting the next worker, then throws. Another caller can still reserve one of the two places. While reporting waits, a second reservation must find no room. A premature release yields `none/free` at `competitor` even though the same `451` reaches the caller. Only the unrelated competitor uploads another message.

[Cancellation versus worker failure](../../modules/simple-java-mail/src/test/resources/mail-execution/join-retry-race.json) permits two complete histories. In one the caller sees cancellation with the earlier 451. In the other the 451 remains the failure and the loss of capacity is suppressed. Both paths give back the last place when the reporter takes over. Java also checks failure and receipt identity, the Message-IDs on the wire and the bytes of a successful retry.

The selector test holds the other lease even after the clock reaches the recheck time. It waits until the second selector has subscribed before withdrawing the first owner. Otherwise an immediate fresh inspection could succeed without any wake-up. A late result from the old visit must leave the new visit in control. No email is submitted by this test.

A simple batch keeps its worker and its connection during the retry delay. Its handoff is from the temporary refusal back to the same email. The scope model supplies the route and the provider model supplies the second email’s evidence. Java counts iterator reads, worker entries, DATA uploads and reports separately. Cancellation during the wait retains the 451. In `join-batch-refused` the relay answers the second attempt with 550, so the caller sees `failure/550/3`. The last number counts all three uploads, including email one. The standalone provider model reserves 550 for an unrelated lookup exception. The batch model reuses its reply action with a real SMTP refusal and checks the new invocation’s receipt separately.

These are finite schedules. Each progress check assumes enabled work eventually runs, including the controlled replies, worker exit, release of the observer and any requested shutdown. The selector model supplies a due recheck and an eventual successful connection. A provider that never responds remains outside this claim.

### When a rate-limited sender misses its connection

Run `python tools/mail-execution/check.py --model RatePoolJoin --model PoolTime --model RetainedPoolJoin --model RetryPoolJoin --model ClaimSetup`.
Each model separates actual work from a capacity miss. The [wait inventory](wait-contracts.json) names the producers
and the source anchors. The replay fixtures below are paired with independent loopback tests.

| Question | Bounded check | Java evidence |
| --- | --- | --- |
| Can the holder finish? | [RatePoolJoin](RatePoolJoin.tla) has an invoice, a retained holder, two newsletters and a competing borrower. It separates publication, wake, re-entry and the grant. Faults strand a follower, pass a delayed sender or displace an active grant. | [RatePoolJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RatePoolJoinTest.java) checks the grant across one or two misses. [The delayed invoice](../../modules/simple-java-mail/src/test/resources/mail-execution/rate-pool-delayed.json) pauses the earlier sender while a younger one competes. [PoolAllowanceProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolAllowanceProgressTest.java) includes a 451 retry and cancellation. |
| Can a miss renew the clock? | [PoolTime](PoolTime.tla) gives borrowing three ticks within five total. The model counts provider validation, missed places, time after the grant and pickup. A zero-wait claim can use four setup ticks. A fifth exhausts the overall deadline and requires a return. | [PoolTimeTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolTimeTest.java) compares the accumulated time sent to the pool with the live measurements and history. |
| Can two batches keep each other waiting? | [RetainedPoolJoin](RetainedPoolJoin.tla) extends [BatchSwitch](BatchSwitch.tla) with an occupied primary and a possible competing borrower. It uses [Incident](Incident.tla) to retain an earlier refusal across a later outage. Keeping C checks A and B. Switching to B checks A before adoption. Returning to A bypasses neither stage. | [RetainedPoolJoinTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetainedPoolJoinTest.java) replays a lost claim and [a refusal at B](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-refusal.json). [RetainedPoolProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/RetainedPoolProgressTest.java) crosses two real leases. |

In [the delayed-grant replay](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-time-after-grant.json),
the worker spends one tick at the pool, one waiting for its rate grant and one returning to the pool.
The last observation `1/2` means one tick of rate waiting and two of acquisition. The pool has one tick left.
[PoolRateTimingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolRateTimingTest.java)
uses the actual limiter to check reporting delays on either side of the grant, cancellation and a competing reservation.

When a batch stays on C, `Keep` fixes C as the proposed route even after a lost B claim. `CheckA` and `CheckB`
sample the incident separately. The invariant derives the expected decision from those samples.
With two strict policies and distinct registrations, [a late incident at A](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-after-a.json)
permits email two, while [a timely incident at B](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-before-b.json)
stops it. The model ends at the second email. Java checks the next decision by offering a third.
The `Revisit` and `EarlyB` controls respectively reconsider an owner already checked and overlook evidence at an upcoming check.

[RetryPoolJoin](RetryPoolJoin.tla) runs the limiter inside a retry that still owns its delegated Mailer.
The result observer of another send starts asynchronous closure. One independent task can always run.
The holder already has admission on the closing Mailer. A competing borrower may enter only before closure.
The two newsletters share its rate account through another Mailer. They can outlive the invoice and shutdown.
Controls with cancellation disabled strand the second newsletter by omitting its grant or freezing the model when
the invoice finishes. The Java control closes admission while an open callback holds the lease, compares the refused
and retried content and submits another newsletter after closure.

Two histories pin down when the batch can switch. A [refusal before adoption](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-refused.json)
requires B to return before C. An [incident during C’s release](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-late.json)
allows the approved switch to finish. Both tests borrow from each pool again.

[ClaimSetup](ClaimSetup.tla) tracks a claim through abandonment, disposal and a later borrower taking the place.
The observer can clear an interrupt. A controlled claim must still stop. A busy result leaves the previous holder
responsible for returning the place before a new borrower can acquire it.
Stop inputs in this model end at provider work. After physical notification, [lease pickup](LeasePickup.tla) and
the Java handoff tests cover cancellation racing acceptance of a usable lease.
Use it alongside [LeasePickup](LeasePickup.tla) and [PoolCallbackJoin](PoolCallbackJoin.tla) for the later handoff
and shutdown during provider work. The lock, predicate and observer controls each remove one activity check.
The [upstream test selections](../../docs/TESTING.md#replay-capacity-scenarios) exercise those same stops
through a controlled claim and an SMTP selection. The inventory records `rate-reentry` separately from
`pool-room`. A younger request waiting on a live older sender needs that thread to resume, a new wait
notification or the end of its precedence. It cannot depend on the return of a connection it may hold itself.

The progress checks assume enabled work runs and providers return. They cover sustained availability after finite
competition. A stream of younger borrowers can win repeated brief openings. Rotation of listener offers and FIFO
for executor admission have separate owners. No check promises ordering of SMTP submissions.

## Who can end a wait?

An observer on Mailer A calls `B.close()`. B has no busy workers. Can A still be the reason B cannot close?

Yes. The first email went through B and received a temporary refusal. It left A's worker free for a second email, but the first send still counts towards B's shutdown. Its retry goes back to A. If the second email's observer is waiting for B, the only worker that can run the retry is occupied.

The [dependency model](ExecutionDependencies.tla) starts before either submission. It follows who owns each executor, each admitted turn and the Mailers retained by each send. The [wait inventory](wait-contracts.json) identifies what can end each wait. Its arrows point to possible producers across configurations. Check whether the participants can actually hold those resources at the same time before treating a cycle as a defect.

```shell
python tools/mail-execution/wait_contracts.py --graph
python tools/mail-execution/check.py --model ExecutionDependencies --model SharedClose
```

| What changes | What the check must show |
| --- | --- |
| A closes itself, or B borrows A's worker and tries to close A or B | `GuardReach`, `Worker` and `Operation` distinguish a live operation from an owned worker. `TerminationReach` holds B inside its observer after A finishes its own work. |
| A closes independent B | `DrainReach` witnesses B still working. `Independent` verifies completion. An idle borrower can close as well. |
| B needs A's only worker | `Guarded` and `Overlap` protect both a queued turn and a send that entered B before the executor knew about it. `Borrowed` and `Busy` deliberately disable that protection to reproduce the original wait. |
| A sends through B and gets 250 or 451 | `Accepted` releases B before reporting. `Retry` retains B through another operation's retry on A. This indirect blocking wait still requires application cooperation. |
| A retry has a place before the worker takes its next task | `HandoffReach` reaches a full buffer with a separate retry handoff. `CorrectLifetime` checks B's participation from send phases independently of the records used for drain. |
| Two callbacks compete on one executor | [SharedClose](SharedClose.tla) checks the same target, different borrowers, already-started shutdown, admission races, interruption and withdrawal. A spare worker cannot run a callback that already started. |

The [trace mapping](dependency_cases.py) preserves the circumstances of the old blocking failures. The [single-worker driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionDependenciesTest.java) also exercises closure before the timer, while dispatch is entering the executor and after queueing. It holds the final SMTP reply on the retry and checks that B still owes cleanup. [Two-worker replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SharedCloseTest.java) require the first worker to wait and the second to receive a refusal. [Boundary tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BorrowedExecutorCloseTest.java) exercise simultaneous callers, the interval before queue entry, independent reporting, longer chains, interruption during QUIT and private descendants.

**Bounds and assumptions.** The first model starts with two unadmitted sends, one worker and one queue slot per built-in executor and at most one retry. The second starts at two overlapping callbacks, with an extra idle worker in the callback-cycle case. The checks assume enabled worker and timer steps run, external calls return and cleanup can start. They do not model arbitrary blocking code, opaque executor wrappers or unbounded workloads. Blocking controls check eventual return with the global deadlock check disabled so a stuttering trace can name the individual wait.

### Who can finish a pool callback?

Suppose a provider closing a pooled transport tries to close a different Mailer. A send already admitted by that
Mailer can still fail over and need the occupied disposal worker. Inspecting the current route misses the dependency.
Even two Mailers that have finished sending can wait for each other's final provider call.

[PoolCallbackJoin](PoolCallbackJoin.tla) reuses the admission, worker, reporting and drain actions of
[ExecutionDependencies](ExecutionDependencies.tla). Its caller is a physical pool callback. The other Mailer has
one admitted job and an independent executor. `Snapshot` loses progress when the route changes after the close call.
`Joining` allows two previously started shutdowns to wait on each other. `Overreach` catches a restriction that
also rejects an independent caller outside pool work. The passing cases include a final result that is already
available, a refused wait during drain and a request that starts shutdown and returns.

[PoolRetirement](PoolRetirement.tla) follows one registration, two worker starts, a possible permission check,
one lease and one cancellation. Each action moves a finite participant forward. Both models assume a continuously
enabled step eventually runs and external code returns. They do not model thread creation internals, arbitrary
application waits or unlimited contention. The negative controls lose a worker, skip the last permission check,
depend on a failed cleanup launch, cancel the only producer or lose track of a late registration.

Check the state when each close is requested. In particular, a reciprocal close can complete just before
the second call. The protected cases require refusal exactly when a physical callback tries to wait for
unfinished shutdown. They also check that an async request really starts shutdown. The publication cases
hold the registration monitor through worker creation. The retirement checks distinguish a cancelled
view, the result owed to a waiting caller and a failed resource disposal. A failure during disposal still
leaves the worker responsible for the rest of the drain. `CancelledStable` protects a cancelled view on
every subsequent step. `DisposalAck` requires the callback to finish before the lease can settle.
`ReverseWait` checks the reciprocal answer while the first caller still depends on the other provider.
The Java fixture holds both providers until both close decisions have been made.

The order of the witness matters. `LateReach` and `AsyncReach` choose a pool after the request.
`RegistrationReach` publishes after view cancellation. `DisposalReach` acknowledges an outstanding
callback after cancellation. A final state containing both events would also allow the opposite order.

[PoolRegistration](PoolRegistration.tla) follows one pool key through cancellation, later initialization,
recursive entry and replacement. A selected claimant can finish startup. The next waiting selector must hear
about the returned place. An older failed initializer must leave its replacement intact.
`OnlyCurrentReady` and `CurrentSubscription` also exclude a late success or notification from the old pool.

[LeasePickup](LeasePickup.tla) joins [provider evidence](ProviderEvidence.tla) to [lease health](LeaseHealth.tla).
Its bounded example covers one checkout, one submission, one stop and one later borrower. `ReadAfterDisposal`
loses the tracked lease before the caller can pick it up. `Reused` returns an aborted transport after a successful
reply. `EarlyStop` requires cancellation with zero invocations when a stop wins before entry.
`DisposalSettled` checks handback to the caller. Java can remove the tracking entry earlier.
The positive witnesses reach cancellation before pickup, an abort after acceptance, and healthy reuse.
The [managed Angus regression](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PinnedConnectionAbortTest.java)
checks where the next two messages actually go. Repeating that schedule with retries enabled exercises a second
Java path beyond the one-submission model.

The [provider tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolCallbackCloseTest.java)
hold both physical callbacks or delay failover while a disposal is in progress. The
[scope tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SimpleBatchTransportSetupCleanupTest.java)
check the thread that invokes an abort, including a later email on a pinned connection. These are Java boundary
tests alongside the generated replays. Follow the [testing guide](../../docs/TESTING.md#replay-capacity-scenarios)
to verify the upstream worker contracts against the actual dependency versions.

### Cleanup startup and progress reporting

[BatchCleanupLaunch](BatchCleanupLaunch.tla) checks what happens when the standalone facade publishes a cleanup attempt
and starting the worker throws. The first callers must receive the failure. A later call can start a new cleanup worker
while admission remains sealed. `SelfWait` models a launcher waiting for its own worker during construction.
The reachability control requires that wait to be refused during a retry with the old failure still visible.
The [batch shutdown tests](../../modules/batch-module/src/test/java/org/simplejavamail/batch/BatchTransportExecutorShutdownTest.java)
also exercise rejection during a supplied-executor handoff, reentrant provider inspection and forced escalation.

The progress dispatcher wakes on a new notification, acknowledgement or close. The default observer and a caller-runs
executor can both leave interruption on that thread. The [dispatcher tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendProgressDispatcherTest.java)
and [public send tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendProgressSmtpTest.java)
check that delivery continues and a separate application executor retains its own interrupt flag.

### Keeping the wait inventory current

Each entry ties a wait to Java methods, its release path and either a replay or a checked Java boundary suite. The classpath check also requires fresh, passing reports for those boundary suites. Add a producer for each internal dependency, record the minimum edges in [the checker](wait_contracts.py) and mark an external leaf explicitly. Each source anchor must name a declaration in its reviewed file. Check the connected participants together when two producers depend on each other. The [source check](wait_contracts.py) covers the listed Java files, including helpers and lock scopes. A change to an unrelated method or comment in those files also requests review. New dependencies in unlisted files still need maintainer attention.

After inspecting a change, update the affected contracts and their checks, then record the new SHA-256 shown by the command. It reads UTF-8 with line endings normalized to LF. CI also checks the five named artifact versions against the current Java replay classpath. A rebuilt snapshot with the same version requires separate inspection. These checks identify when to revisit the model. The replay and TLC results establish the evidence for the bounded cases.

## Extend the harness

Add a typed trace mapping, an accepted model profile and a named schedule. If the trace came from a faulty configuration, keep only the inputs needed to reproduce the situation. For example, an unrelated caller that joins and withdraws can disappear from a listener trace. Reversing two competing FIFO arrivals changes the schedule and requires review. The [trace tests](test_registration.py) also check the closing edge of a real `Dispatch-Fixed` cycle. They recover an opportunity to make a new offer without prescribing which listener receives it.

Register the Java driver with its suite, supported configurations, actor roles and inputs. Propose and review fixtures outside the resource directory. Run the independent model and replay checks below. Keep the independent tests for provider effects and worker scheduling. A finite Java run cannot establish indefinite fairness.

## Check the harness itself

Run the [focused suite](../../docs/TESTING.md#replay-capacity-scenarios) and the model checks separately. Run the [scenario comparison](#verify-or-propose-scenarios) when the model or the fixtures change. The [report check](check-replays.ps1) requires one passing case with the matching ID in the correct class for every manifest entry. Supply the same run ID to Maven and the check so stale reports cannot fill a gap.

When changing a driver, reproduce a known defect in a disposable copy of the same local build inputs, including uncommitted sources. Establish a passing baseline, change only the faulty decision, confirm the first mismatch and restore the original inputs. Require the unchanged scenario to pass again. For `alarm-revoked`, exposing the raw refusal after revocation must fail at `rejection`. For `listener-granted-close`, losing the unused grant at detach must fail at `retired`. For `worker-inline`, returning the place before inline notification must fail at `observer`. Returning it between notification and completion must fail at `continuation`. A timeout or compilation error does not establish a mismatch. Keep fault switches out of the library.

## From each promise to a regression

| Model and bounds | What to check | Java owners and replay cases |
| --- | --- | --- |
| [Admission](Admission.tla), one or two places, a callback, a direct reservation, a send and a retry | `Conservation`, `Fifo` and `RetirementReturnsGrants`. Look for an unowned or double-counted place, a bypassed waiter, or a stale grant surviving retirement. `EventuallyRetired` and `WaitingEnds` check progress. [Timer installation](AlarmInstallation.tla) reuses the same gate. `AlarmRejection` checks whether shutdown revoked a place during timer installation. | [MailSendAdmission](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendAdmission.java), [MailSendAdmissionTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendAdmissionTest.java) and [CapacityDispatchTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CapacityDispatchTest.java) · `shutdownWhileArmingExpiryReportsMailerClosure`, `rejectedExpiryInstallationCannotHoldTheOnlyPlaceOrCallOutUnderTheGate` and `retirementAccountsForAnAcquiredGrantBeforeCallbackEntry`. |
| [Listener and gate](DispatchAdmissionJoin.tla), two sources and one place | `BothOffered` and `BothAdmitted` distinguish recurring offers from actual FIFO admission. | `CapacityDispatcher.inspectAdmission` and `DispatchAdmissionJoinTest` · `join-dispatch-*` |
| [Retry withdrawal](RetryStopJoin.tla), one parked retry and a busy reporter | `StillReportable` and `Drained` protect publication and shutdown when the alarm fails. | `MailSendOperation.reportUnstarted` and `RetryStopJoinTest` · `stop-alarm-*` |
| [Terminal publication](TerminalPublication.tla), one send and at most one retry | `KnownResult` and `EventuallyReported` preserve the actual send when a detail is missing. | `MailSendAttempt.complete` and `TerminalPublicationTest` · `terminal-*` |
| [Dispatch](Dispatch.tla), two sources competing for one place, plus a two-slot parallel listener with a spare candidate | `Turn` checks rotation independently of execution. `BothAdmitted` checks competition once tasks run. `Bounded`, `NoLateEntry` and `NoLostWake` cover parallel callbacks. `RejectionWaitsForSignal`, `FailureNeedsPool` and `EmptyNeedsWake` distinguish the reasons to wait. | [CapacityDispatcher](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityDispatcher.java), `billingGetsTheNextPlaceOnceItsTaskJoinsBehindOrders` and [CapacityListenerModelTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CapacityListenerModelTest.java) · `anOlderEmptyReadCannotCancelTheWorkOfferedAfterAWake`. |
| [Inspection](Inspection.tla), two notification sources and one cursor | `OneInspector`, `WakeStillOwned` and `EventuallyOffered` check coalescing and progress across the last empty read. | `CapacityDispatcher.requestInspection`, `offerNext` and the four `inspection-*` replays. |
| [Expiry](ReservationExpiry.tla), one place, two owners | `ExpiryWins` checks which decision retired a handle. Admission after shutdown is a separate lifecycle check. | `ReservationExpiryTest` · `expiry-before-drain` and `expiry-delayed-alarm`. `MailSendQueueTest` checks a closed Mailer. |
| [Resuming a listener](Dispatch.tla), one registration with two overlapping reads | `ResumeRechecks` and `EmptyNeedsWake` distinguish a resource failure from an application wait. | `CapacityRegistrationImpl.settle`, `CapacityHandler.resume` and the five `callbacks-resume-*` cases. |
| [Pool check](PoolCheck.tla), a shared lookup and a final check with an intervening change or expiry | `RefreshAfterChange` preserves a newer signal through a failed or negative inspection. With room available, `WakeSurvivesExpiry` gives new work a fresh check while `ExpiryParksWithoutWake` prevents a pool signal alone from restarting an expired grant. `EnterWithValidPlace` forbids calling the handler with an expired grant. | [CapacityRegistrationImpl](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityRegistrationImpl.java) and [CapacityInvocation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/CapacityInvocation.java) · `poolRecoveryRestartsAnUnreadOutboxAfterTheFinalCheckFails`, `aFullPoolKeepsDemandEvenWhenTheGrantExpiresDuringTheFinalCheck` and `aNewerWakeWinsIfTheGrantExpiresDuringThePoolRecheck`. |
| [Send and retry](SendRetry.tla), initial turn plus two retries, A → B → C and an unrelated D | `CannotWaitOnSelf`, `TurnOwnership`, `WorkerHeldThroughCompletion`, `StaleReplyIsHarmless`, `StopAndReceipt`, `OneCleanupPerEntry`, `SubmissionSafety`, `SingleDecision` and `EventuallyDone`. A stale handoff cannot claim its successor. `AcceptedOutcome` keeps acceptance through a late stop and distinguishes clean release from a separate cleanup failure. | [MailSendOperation](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailSendOperation.java), [MailSendRetrySchedulingTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetrySchedulingTest.java) and [MailSendRetrySmtpContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/retry/MailSendRetrySmtpContractTest.java) · `aRejectedRetryHandoffProtectsEveryRetainedMailerAgainstSelfWait`. [LateCancellationCleanupFailureTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/LateCancellationCleanupFailureTest.java) checks both cleanup results. |
| [Worker failure](RetryWorkerJoin.tla), one worker and one queued place | `RetryPlace` requires an admitted retry to keep its place while reporting waits. | `MailSendExecutor.finishTurn` and `RetryWorkerJoinTest` · `join-retry-startup`, `join-retry-decline` and `join-retry-race`. |
| [Retry permits](RetryPermits.tla), three tickets and two permits | `Balanced` and `SameReady` require the counter and the ready queue to agree with the live tickets. | `MailSendRetryCoordinator.Ticket` and `RetryPermitTest` · `permits-early` and `permits-double`. |
| [Attempt cleanup](AttemptCleanup.tla), two possible replies and two cleanup actions | `BothReleases`, `ReplayAuthorized`, `RefusalPrimary` and `HistoryIndependent` check that optional history cannot veto a safe retry and real cleanup failure stops it. | `MailSendRetryingSubmission` and `MailSendCleanupControlTest.recordingFailureStillRetiresTheAttempt`. |
| [Retained scopes](RetainedScope.tla), one replacement and a draining participant | `RecheckGuarded` and `ReplacementReleased` check protection and cleanup during replacement. | `RoutedConnectionScope`, `RetryEntryScopeTest`, `RetainedScopeTest` and `BatchRetryJoinTest`. |
| [Recovery](Recovery.tla), two foreground claimants and one background observation | `ExclusiveRecheck`, `WaitForDisposal` and `OlderCannotOverrule` protect the current observation. | `ConnectionRecovery.Eligibility`, `RecoveryConformanceTest` and `SelectorRecoveryJoinTest`. |
| [Routing](Routing.tla), A, B and C, one replacement, a finite wait and a stricter stage | `MembershipStaysFrozen`, `FiniteMembership`, `ChoosesAvailablePeer`, `OnlyOutagesAdvance`, `RefusalPreserved`, `PinnedVisit`, `PinnedSubmission`, `EventuallySelected` and `EventuallyDecided`. | [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java), [PoolRoutingCapacityTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolRoutingCapacityTest.java) · `afterSetupFailsCurrentRoomChoosesTheNextOriginalMember` and [ConnectionFailoverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ConnectionFailoverTest.java) · `aDepartingPeerCannotEraseTheAuthenticationFailureSeenByAnEarlierStage`. |

## Assumptions and limits

Safety asks what must hold after every step. Progress asks whether an execution can keep going forever without serving a live request or finishing closure. Time is represented by event order, such as a timeout arriving before a worker can run. Positions in a queue model arrival order. Membership uses registration identities. The route uses one deterministic strategy and a budget of zero or one wait tick. The models deliberately abstract the email content, connection internals and database.

A progress configuration states which continuously enabled actions eventually run. For admission, earlier callers must release, spend or lose their places and entered handlers must return. For dispatch, each executor must service each accepted task. Giving an executor some work forever is insufficient if it can ignore Billing forever. For retry and routing, timers, selection, setup, cleanup and reporting must progress. The models do not assume that the desired listener wins, a particular relay recovers or an external job is acknowledged.

When a check fails, compare the action sequence to the public contract first. The model may permit an impossible step, miss an environmental assumption or expose a real defect. Replay the sequence in Java with a controlled executor, clock or loopback fixture. Keep that test and the corresponding property together when the contract changes. Use [the test guide](../../docs/TESTING.md#replay-capacity-scenarios) for the reactor checks. TLC cannot check Java memory visibility, provider I/O or all possible production sizes.
