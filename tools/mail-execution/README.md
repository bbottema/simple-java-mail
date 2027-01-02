# Checking mail execution contracts

Suppose Billing wins the last place on the Mailer. You close its listener and wait for closure to finish. Can the next sender still find that place occupied by Billing’s unused grant?

A **counterexample** is one sequence that makes the answer yes. A model checker can find that sequence without having to catch two real threads at just the right moment. [ADR 0047](../../docs/adr/0047-predictable-mail-execution.md) defines the promises. The [concurrency guides](../../docs/concurrency/README.md) explain how Java implements them.

## Run the checks

Use Python 3.10 or later and Java 17 on the path. From the repository root run

```shell
python tools/mail-execution/check.py
```

The first run caches the [December 16 build of TLA+ tools 1.8.0](https://github.com/tlaplus/tlaplus/tree/7c00e6c4f31e587b17fdd8a9a619ddd150d2bd6e)
in `~/.cache/simple-java-mail/tlc/1.8.0/`. Upstream replaces the download under the same release number.
The runner therefore reads just `extension/tools/tla2tools.jar` from the project's
[dated editor package](https://open-vsx.org/extension/tlaplus/vscode-ide/2026.12.160236).
It checks the JAR against the [pinned SHA-256](check.py) before caching it and on every use. You need
no editor or extension. For an offline run, point `--jar` at a copy of that exact JAR.

Each check gets an isolated temporary directory, one worker and a 512 MiB heap. The JAR and models stay outside the Java library and Maven lifecycle.

For a short run or to check the runner itself, use the commands below. The runner tests include small model checks with the pinned JAR.

```shell
python tools/mail-execution/check.py --model Admission --model Dispatch
python -m unittest discover -s tools/mail-execution -p "test_*.py"
```

To check a branch for drift, [start the CircleCI workflow on demand](../../docs/TESTING.md#replay-capacity-scenarios)
with `run-mail-execution: true`. The [three jobs](../../.circleci/config.yml) run independently on the same
commit. Ordinary pushes leave them off. GitHub Actions is disabled.

1. Run the model checker above to check the rules and reproduce known mistakes in deliberately faulty models.
2. [Compare the saved scenarios with the model](#verify-or-propose-scenarios) to check which answers are allowed.
3. [Replay the scenarios in Java](#replay-a-scenario-in-java) to see whether the Mailer or CLI daemon gives one of those answers. The JUnit replays also run with the regular Maven tests.

For TLC reports, look in `tools/mail-execution/target/` or set `--reports`. In CircleCI, open the job's
`result.json` and `tlc.zip` artifacts. The runner exits unsuccessfully on missing or unexpected configurations,
an incomplete check, an unexpected violation or a control that no longer finds the intended example.

When changing the [CI runner](../../.circleci/record-mail-execution.py), run
`python -B -m unittest discover -s .circleci -p "test_record_mail_execution.py"` from the repository root.
The CI jobs use Linux and JDK 17. The tooling tests and Java report checks also need PowerShell 7.
The CI runner treats an empty or skipped tooling suite as incomplete.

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

A barrier timeout means the driver could not reach the checkpoint. Investigate the blocked effect or the fixture first. A mismatch means the Java observations have ruled out every permitted history. The [shared matcher](../../modules/core-test-module/src/main/java/testutil/execution/ReplayFixture.java) filters entire histories after each observation. It also checks checkpoint order and requires the last observation.

Call `finish()` on each replay after its last checkpoint. Call `scenario.report()` once in the
outer test after cleanup and the remaining Java assertions. If a helper returns early, an unfinished
replay cannot earn a success marker. The report checker also catches a test that skipped reporting
entirely. Keep both checks.

Some scenarios call for two distinct runs. For example, [returning a listener grant](../../modules/simple-java-mail/src/test/resources/mail-execution/listener-return-race.json)
must exercise both closing first and returning first. Pass the expected number of runs to
`scenario.report(count)` and check what actually happened in each run. Two copies of the same
order give the right count and still miss half the case. In contrast, [an alarm race](../../modules/simple-java-mail/src/test/resources/mail-execution/alarm-race.json)
can end either way in a single run. Require one complete allowed history there.

The [daemon scenarios](../../modules/cli-module/src/test/resources/daemon-execution/manifest.json) use the
same matcher. For example, to see why disconnecting one client need not cancel a command, run

```powershell
mvn -pl modules/cli-module -am test "-Dtest=DaemonAdmissionReplayTest" "-Dexecution.scenario=daemon-admission-shared" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dlicense.skip=true"
```

[Main](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionScenario.java)
and [CLI](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonScenario.java)
decode JSON only in their tests. Each registers its own drivers and checks the roles, inputs and constants it
can reproduce. The [suite inventory](replay-suites.json) fixes the owning module, model and test class
independently of the report. The [combined check](../../docs/TESTING.md#replay-capacity-scenarios) reads each
module’s own reports with a single run ID. It also checks the ordinary tests for decisions that cannot
be driven by a named scenario. Keep the resolved classpath from the main `ExecutionDependenciesTest`.

## Verify or propose scenarios

```powershell
python tools/mail-execution/check.py --verify-scenarios
python tools/mail-execution/check.py --propose-scenarios tools/mail-execution/target/proposal
```

Verification reads the reviewed fixtures without rewriting them. Proposal requires a new or empty directory outside the reviewed fixtures. Compare its `mail-execution/` and `daemon-execution/` directories with the matching resources under `modules/simple-java-mail/src/test/resources/` and `modules/cli-module/src/test/resources/`. Each module has its own manifest. An ID may appear in only one of them. Keep historical scenario IDs. Review the input order, identities, checkpoints and **every** permitted history. Reordering equivalent histories is harmless. Adding or removing one changes the accepted behavior.

1. [Read the trace](execution_trace.py). The runner exports JSON with `-dumpTrace json`. Rebuild the graph by state ID, validate edge endpoints and distinguish sets from the arrival queue. A closing edge records a cycle. A self-edge records stuttering even if TLC labels it with the preceding action.
2. [Identify the inputs](scenarios.py). The source column names the control, witness or specification that motivates a schedule. A faulty FIFO decision supplies the two arrivals, never the winner. The abandoned-task case keeps the stutter as provenance, drops unrelated callers and runs the detached task once after closure. A successful safety check has no counterexample. Its extra schedules come from the reviewed catalogue. Unknown actions and unmapped scheduling changes require review.
3. [Ask the accepted model](scenario_model.py). Each registered profile supplies the model, starting state, legal steps, bounds and checks. The schedule invokes model actions under those settings even when a faulty variant suggested the inputs. [Replay.tla](Replay.tla) projects admission and timer observations. [WorkerReplay.tla](WorkerReplay.tla) projects completion and room for a competing caller. Schedule position and history distinguish paths that meet again. The `AlreadySeen` invariant intentionally fails on each new complete history. Only that goal excludes previously collected histories. The final pass must exhaust the search. A blocked prefix, zero completions or more than 16 distinct histories per scenario fails verification. This is a tooling bound.
4. [Drive Java independently](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/AdmissionConformanceTest.java). Each driver controls inputs and reports facts. Only the matcher decides whether those facts agree. The Java-only boundary checks include SMTP acceptance, the original scheduler exception and the effect of firing an old alarm after a new reservation.

The two manifests and the catalogue must agree. Each v2 fixture records its stable ID, source, guarantee, model, accepted variant, bounds, constants, driver, JUnit suite, actor roles, coverage tags, cycle classification, ordered inputs and named checkpoints. The [main Java driver registry](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionDriver.java) independently checks which combinations it can reproduce before any work starts. Each row of `histories` has one value per checkpoint. A single input can cross several checkpoints. For example, an immediate Java reservation combines joining and winning a place. A queued handoff has done neither. Raw TLC dumps, generated modules and logs stay in the reports directory.

Read `source` as the reason for choosing a schedule. Read `guarantee` as the rule to check.
Those can come from different configurations. For example, `Dispatch-Reach` exhibits a useful
callback order. `Dispatch-Parallel` checks `NoLostWake`. A `RetryTurns` fixture can exercise
an inherited `SendRetry` rule even when the ordinary `RetryTurns-Safety` configuration checks
only stale alarms and tasks. Read the assertions and progress assumptions enabled in each
configuration before drawing a conclusion from a passing replay.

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

### Who owns a turn before submission?

Suppose a stop arrives while a thread factory is still deciding whether it can start a worker.
The [send model](SendRetry.tla) starts after admission, with one executor place held. A stop records
the request. The next decision depends on who takes responsibility for the turn.

| What happens next | Who reports | When another sender can use the place |
| --- | --- | --- |
| The stop wins after the executor accepts the queued task | Completion worker | After both withdrawal and report pickup |
| Repeated factory refusals leave a buffered task without a worker | Completion worker | After both physical exit and report pickup, in either order |
| A peer removes the stranded task | Completion worker | The original caller can return or throw before the peer acknowledges exit. The two acknowledgements still govern reuse. |
| Direct startup failure wins the physical exit decision on the first turn | Submitting caller | Before the caller freezes the result or invokes its observer |
| On the first turn the worker starts, then the submitting caller reports failure before the worker claims the turn | Submitting caller | The worker skips the body and returns the place on exit. Reading the task earlier does not change the winner. |
| Retry startup fails before the worker claims the turn | Completion worker | After the physical owner returns the place and the reporter takes the result, in either order. The earlier SMTP refusal remains primary. |
| A worker claims the logical turn and then observes a stop | That worker | After synchronous callbacks and worker exit |

`StrandedReach` shows that a result can finish while the executor still owes a place.
`PeerExitReach` distinguishes a peer doing that cleanup from the original caller doing it.
`RejectionReach` preserves the factory’s own exception after physical handoff. A library capacity
failure can instead become a cancellation or timeout. In `PickedRetryReach` the stopped worker
has returned the retry permit and still holds the executor place. It retains the previous refusal.

[WorkerHandoff](WorkerHandoff.tla) follows the wrapper on every turn, including retries. Imagine a worker
reading its task just as the caller gets an exception from the thread factory. In
[one schedule](SendRetry-InitialBarrierReach.cfg) the caller reports failure. The worker must still leave
before another task can use its place. [A different winner](SendRetry-WorkerWinsReach.cfg) claims the send
before the exception. The original submitter then has no authority over the outcome or the next retry.
The [admission guide](../../docs/concurrency/03-executor-admission.md#who-returns-one-physical-place)
explains how the worker, caller and reporter divide the work.

[MailSendRetryHandoffTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendRetryHandoffTest.java)
holds the real worker on either side of the task read after a 451 refusal. Check the original receipt,
the number of provider calls, the retry permit and the executor place separately. The borrowing Mailer can
finish before the executor returns the place. `FinishShutdown` observes both obligations drained.
[Removing worker progress](SendRetry-NoWorkerFairness.cfg) shows why the model needs an assumption
about a started worker eventually running again. [The ordered checks](test_handoffs.py) also stop
at the transfer itself. A wrong owner can leave the final count unchanged.

Two controls check different ways to free a place too soon. [MissingReport](SendRetry-MissingReport.cfg)
skips the obligation when the starter rejects the retry. [DropReport](SendRetry-DropReport.cfg)
first establishes the obligation and then loses it as the worker exits. The Java test holds the
reporter busy across worker exit. A late cancellation must preserve the 451 and the place stays
unavailable until the reporter takes over.

## CLI daemon coordination

A client disconnects after the daemon has accepted a command. A second client asks for the same result.
Can it still get the answer while someone stops the daemon? Start with [the command and its owners](../../docs/concurrency/16-cli-daemon.md).

| Question | Bounded check | What to observe in Java |
| --- | --- | --- |
| Who may start the command? | [Admission](DaemonAdmission.tla) separates a reserved reply, ledger registration and application submission. [The schedules](daemon_admission_cases.py) include a duplicate held across output eviction and expiry. | The original may submit once. Each observer keeps the result it captured. A later request can find the result missing. Disconnecting releases no other owner’s slot. |
| Who still owes a close? | [Registry](DaemonMailerRegistry.tla) tracks two slots, a replacement and detached close work. [The schedules](daemon_registry_cases.py) hold a factory or close across shutdown. | Removing the entry frees lookup capacity. A failed close cannot settle a still-pending peer. A late completion cannot close a replacement. |
| What must finish before releasing the instance? | [Shutdown](DaemonShutdown.tla) shares [admission decisions](DaemonAdmissionDecision.tla) and [cleanup accounting](DaemonCleanup.tla). [The schedules](daemon_shutdown_cases.py) keep work pending on either side of grace. | A repeated stop cannot renew the deadline. The network pools can use the time left after grace. A still-live embedded daemon must retain the lock while cleanup is outstanding. |

The joined check carries the relevant obligations across owners. It abstracts the clock into grace and
the total deadline. It assumes uninterrupted network waits and leaves OS scheduling and process
termination to [the process tests](../../docs/DEVELOPMENT.md#exercising-cli-process-modes).
[Loopback tests](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/DaemonShutdownRelayTest.java)
count commands separately from SMTP attempts. Two observers may see one command. A temporary refusal can give
that same command a second SMTP attempt. Neither client loss nor process exit proves delivery.

The result can become visible just before the ledger records its completion. Hold that
interval open and issue a second request for the same job. Both callers must still see
the same work. [RequestLedgerTest](../../modules/cli-module/src/test/java/org/simplejavamail/internal/clisupport/daemon/RequestLedgerTest.java)
uses zero and negative clock readings to check the retention and output limits.
`Registration` compares the handle a caller receives with the one the ledger retains
at that instant. An earlier caller can legitimately have a different answer after eviction.

At application saturation, `AdmissionAvailable` and `AvailableWork` count the free waiting
place independently of the executor decision. The Java test holds four commands in their
handlers and checks the fifth command's queue position and eventual reply.

At Mailer capacity, `SweepAvailable` keeps expiry possible with both slots occupied.
The Java tests return a lease while the scanner waits for the entry monitor, then check
which Mailer closes. They also compare idle ages across clock rollover.
`CapacityDecision` follows a place released by a failed factory through to its new owner.

At the first clock tick, `DrainAvailable` allows the controller to drain a still-running
command. The Java test checks that the controller lets a worker finish at 20 seconds
and requests interruption at 30 seconds. `Publication` checks which shutdown result wins
near the end of the grace period. `ResultStable` protects that answer against later changes.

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

Shutdown removes a waiter for its first send. A retry already in line keeps its position.
Both waits eventually end. `AdmissionEffects` checks which request survived, and
[the Java test](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendAdmissionTest.java)
lets a newer retry compete before the first caller wakes up. Check who enters and who
still owns the place. Look for an alarm installed after withdrawal and a reservation
spent on the last eligible tick too.

A worker can fail to start after two checks have queued. `WorkerEffects` tracks the task
and the earlier result. [BufferedWorkerStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BufferedWorkerStartupTest.java)
checks both completions after the factory returns. Once a send has a place, an
interruption during the executor handoff still leaves one task to run.

### Dispatch and pool replies

[ListenerRotation](ListenerRotation.tla) adds a replaceable third registration to the two stable listeners.
The faulty [saved turn](ListenerRotation-Forget.cfg) disappears with its owner. Orders can keep missing every
opening while Billing continues. The corrected model checks both stable listeners under recurring replacement.
If the third registration stays active, it must also get turns. A paused source can stay idle.

[ListenerAlarm](ListenerAlarm.tla) separates an elapsed deadline, delivery of the alarm and
another registration's inspection. `Silent` disables the timer. The listener must get its turn
even if no other registration resumes to supply a wake. `Cancel` replaces the timer just before
its worker runs. An empty outbox still needs a wake from the application.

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

A job arrives while the dispatcher checks the pool. Compare
[room available](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-wake-room.json)
and [lookup failed](../../modules/simple-java-mail/src/test/resources/mail-execution/pool-wake-failure.json).
In the first case the handler gets to inspect the queue. If it finds no work, it can go idle.
In the second case the application wake must still earn it a turn. In the
[overlap case](../../modules/simple-java-mail/src/test/resources/mail-execution/callbacks-two-reads-wake.json)
two reads are already in flight when the job arrives. Neither empty answer can clear the new wake.

### Execution and cancellation

A queued send that never started owes two acknowledgements. Its wrapper must leave the executor and the reporter must take the result. The second acknowledgement releases the place. In [one ordering](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-removal.json) the reporter is busy. In [the other](../../modules/simple-java-mail/src/test/resources/mail-execution/execution-finished-before-pickup.json) the application already sees cancellation but the worker still has the inert wrapper.

The [execution driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionHandoffTest.java) also lets a worker pick up the wrapper during removal and stops a retry during worker creation. The [projection](ExecutionHandoff.tla) distinguishes an accepted send, cancellation with no SMTP receipt and cancellation retaining the first refusal. Java checks the exact 451 receipt, failure identity and number of messages seen on the wire. The replay can use `WithdrawTurn` for direct removal. The composed send model also follows a worker that has taken the wrapper and must leave without running its body.

The successful-send cases cover a rejected observer handoff, a borrowed worker and a one-email batch. Their common observation is when the executor has room again. The batch keeps its transport through per-email notification. These cases do not establish delegated ownership across a multi-email route switch.

A 451 refusal can leave a retry waiting while another email uses the only worker.
`RetryDecision` checks when the send can try again and when a valid retry must proceed.
`ResumeWinner` distinguishes a failed resumption from a stop even when both keep the
same receipt. [RetryPermits](RetryPermits.tla) checks that each ready ticket gets its
own handoff or withdrawal. A second email should never have to wake a stalled dispatcher.
When two tickets are ready, dispatch either one first and account for the other separately.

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

The provider, cleanup code and result handler can all fail in the same send. Count
provider entries independently of the reported history. Keep each release obligation
and check that the caller gets exactly one result, even if a logger throws while
reporting a failure. The [reporting tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReportingFailureTest.java)
also check the next progress notification and the next authorized retry.

### Recovery and the next email

`RetainedScope` and `BatchRetryJoin` check when a retained owner is required. `RetryEntryScopeTest` adds Java identity and nesting checks. It holds A, B and C plus a selected peer D, releases D through B during an inline call, and checks that a failure retaining D rolls back C and B.

[RecoveryConformanceTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RecoveryConformanceTest.java) races two claimants without choosing a winner. It also delays settlement of a failed pool claim and checks cancellation and disposal failures. [ClusterProgressTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ClusterProgressTest.java) makes a separate cluster actually send during a blocked provider check. A controlled recheck timer can wake a waiting selector without a lease returning.

The [retained driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/RetainedScopeReplay.java) begins with C serving email one. It uses controlled Jakarta transports and real pool registrations for the cluster cases. A and B can become eligible again, B can close during A’s setup, or B can be replaced under the same Session. If closing C fails after acquiring A, the caller must see C’s failure, with any failure closing A suppressed. The lazy iterator must still have yielded just one email. The model observes who owns the connection and when it is released. Java checks the physical closes, callback count, message identity and iterator reads.

A caller can cancel a due recheck while its direct connection is still being disposed
of. Another send may now recheck the primary. Keep cleanup paused and compare both
calls with an otherwise identical owner who did not cancel. This separates recheck
ownership from physical disposal. A pooled connection may still have to wait for room.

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
The ordinary retry must wait for its worker to pick up the task before touching the selected pool.
[RetryPoolJoin](RetryPoolJoin.tla) checks this handoff both with and without cancellation.
A held connection changes the picture. [BatchRetryJoin](BatchRetryJoin.tla) keeps all three participating Mailers
on the worker through the inline report. [MailerSendingLimitsTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ratelimit/MailerSendingLimitsTest.java)
checks the account after a temporary refusal and a successful retry. With a limit of two recipients, the next
one-recipient email must wait for a new window. It also checks which Mailer supplies the limit on a retained route.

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
A worker can report a grant late. In the model, `Resume` passes the send deadline check. A worker that spent
its last borrowing tick after the grant can still reach the pool, where `Validate` must refuse provider work.
The check uses elapsed ticks at each decision, so validation that started in time may finish late.

When a batch stays on C, `Keep` fixes C as the proposed route even after a lost B claim. `CheckA` and `CheckB`
sample the incident separately. The invariant derives the expected decision from those samples.
With two strict policies and distinct registrations, [a late incident at A](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-after-a.json)
permits email two, while [a timely incident at B](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-before-b.json)
stops it. The model ends at the second email. Java checks the next decision by offering a third.
The `Revisit` and `EarlyB` controls respectively reconsider an owner already checked and overlook evidence at an upcoming check.

[RetryPoolJoin](RetryPoolJoin.tla) runs the limiter inside a retry that still owns its delegated Mailer.
The result observer of another send starts asynchronous closure. One independent task can always run.
The holder already has admission on the closing Mailer. In the current one-worker order
the observer starts closing before the retry can borrow. The competing claim requires
an open Mailer, so these runs give no evidence for a new competitor during the retry.
Use `RatePoolJoin` to exercise a competing claim separately. Its wake can run whenever
room remains available. Check the actual registration and wake producer in Java too.
The two newsletters share its rate account through another Mailer. They can outlive the invoice and shutdown.
Controls with cancellation disabled strand the second newsletter by omitting its grant or freezing the model when
the invoice finishes. The Java control closes admission while an open callback holds the lease, compares the refused
and retried content and submits another newsletter after closure.

Two histories pin down when the batch can switch. A [refusal before adoption](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-refused.json)
requires B to return before C. An [incident during C’s release](../../modules/simple-java-mail/src/test/resources/mail-execution/retained-pool-switch-late.json)
allows the approved switch to finish. Both tests borrow from each pool again.

[ClaimSetup](ClaimSetup.tla) follows one controlled claim and a second call made after it returns.
A busy result leaves the previous holder responsible for the place. The first call can lose its setup to
an interrupt even if the observer clears the flag. It must wait for disposal to settle. The pool can
[publish room earlier](../../docs/concurrency/06-pool-claims-and-leases.md#borrowing-with-a-sending-limit).
The model allows either order and leaves concurrent claims on different transports outside this schedule.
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
python tools/mail-execution/check.py --model ExecutionDependencies --model SharedClose --model WorkerWaitGraph
```

| What changes | What the check must show |
| --- | --- |
| A closes itself, or B borrows A's worker and tries to close A or B | `GuardReach`, `Worker` and `Operation` distinguish a live operation from an owned worker. `TerminationReach` holds B inside its observer after A finishes its own work. |
| A closes independent B | `DrainReach` witnesses B still working. `Independent` verifies completion. An idle borrower can close as well. |
| B needs A's only worker | `Guarded` and `Overlap` protect both a queued turn and a send that entered B before the executor knew about it. `Borrowed` and `Busy` deliberately disable that protection to reproduce the original wait. |
| A sends through B and gets 250 or 451 | `Accepted` releases B before reporting. `Retry` retains B through another operation's retry on A. A direct borrower of A's executor records its worker dependency. A wait across separate executors can still require application cooperation. |
| A retry has a place before the worker takes its next task | `HandoffReach` reaches a full buffer with a separate retry handoff. `CorrectLifetime` checks B's participation from send phases independently of the records used for drain. |
| Two callbacks compete on one executor | [SharedClose](SharedClose.tla) checks the same target, different borrowers, already-started shutdown, admission races, interruption and withdrawal. A spare worker cannot run a callback that already started. |

The [trace mapping](dependency_cases.py) preserves the circumstances of the old blocking failures. The [single-worker driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ExecutionDependenciesTest.java) also exercises closure before the timer, while dispatch is entering the executor and after queueing. It holds the final SMTP reply on the retry and checks that B still owes cleanup. [Two-worker replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SharedCloseTest.java) require the first worker to wait and the second to receive a refusal. [Boundary tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/BorrowedExecutorCloseTest.java) exercise simultaneous callers, the interval before queue entry, independent reporting, longer chains, interruption during QUIT and private descendants.

[WorkerWaitGraph](WorkerWaitGraph.tla) follows up to four callbacks sharing one executor.
Two calls on A can wait for B and C at the same time. Neither B nor C can then wait for A.
Interrupt only the wait for B and B can safely wait for A. C still has to refuse.
`BranchesReach` and `InterruptReach` check both orders. `RingReach` and `ChainReach`
compare a cycle that a spare worker cannot break with a chain that needs a worker for a queued job.

**Bounds and assumptions.** The dependency model starts with two sends, one worker
and one queue slot per built-in executor and at most one retry. `SharedClose` starts
with two overlapping callbacks, with an extra idle worker in the callback-cycle case.
The graph models actual wait relationships. The Java tests establish when a handoff,
a live settings read, a retained participant or a shutdown launcher contributes a
dependency. The models assume enabled workers and timers run, external calls return
and cleanup can start. They do not model waits hidden in application resources or
opaque executors. A progress check must name the waiting caller even if an unrelated
worker keeps running.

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

### Session and cluster ownership

[SessionClaim](SessionClaim.tla) covers a second builder entering from a settings
callback, even through a different Session over the same Properties. Keep the claim
until the first owner's work has drained and release succeeds. A failed rollback
can lose the marker itself. `FirstClaim` checks the first opportunity for reuse, since
a later successful build could conceal an incorrect initial refusal.

[OperationEntry](OperationEntry.tla) separates owning a scope from running as its
current operation. A supplied settings getter can call `close()` before the open
connection callback starts. Java exercises the same dependency when a thread
hook checks interruption after probe admission, creates a deadline worker or
starts the cancellation reporter for a queued send. A blocking close would wait
for the caller's own return. Refuse it without starting shutdown. An asynchronous
close can still begin and must drain the admitted work. Successful setup permits
that work to continue. An SMTP opening inside the open connection call needs
separate admission and can still be refused during shutdown.

A selected peer and a peer skipped because of a cached outage both require the
original registration's scope before accessing its Session. If shutdown wins,
even reading the replacement's settings and then refusing the visit is too late.
A lost selection means capacity failure. A lost skip supplies no new reason for
failover. An independent outage may still allow the healthy fallback. The path,
earlier outage and setup response must remain as given when the call began.

Run `python tools/mail-execution/check.py --model OperationEntry`. Each run follows
one direct call or one peer, one close and one successful reuse. Progress assumes
that callbacks and cleanup return and both the closer and the next builder run.
The failure witness closes admission before the getter runs and checks that a
throwing getter releases its scope. Java checks the actual hooks, nested callers
and lifetime in [MailerShutdownContractTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerShutdownContractTest.java)
and [MailerSessionOwnershipTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerSessionOwnershipTest.java).

[RegistryJoin](RegistryJoin.tla) compares the Sessions visible in the cluster and
by direct lookup. Let a key callback request shutdown while another registration
waits for the registry. The callback must be able to return. The registering thread
checks admission after gaining the turn. Java also checks a startup logger registering
a different Session and two independent registries using the same key.

### Cleanup startup and progress reporting

Run `python tools/mail-execution/check.py --model ReporterHandoff` to check the
gap between withdrawing a queued send and the completion worker taking its
result. [ReporterHandoff](ReporterHandoff.tla) follows one or two cancellations.
A peer can post while the first caller is creating the worker. If construction
throws, both reports still need an owner. Only the reporter can take a result.
The observer and future must each receive the original cancellation once.
Shutdown must wait through both callbacks. [SendRetry](SendRetry.tla) covers
the separate decision to withdraw the turn and release its admission place.

The caller retries startup once. After two failed launches the queue can stay
pending until another caller succeeds or an independent shutdown worker helps.
Shutdown can already be waiting or begin later. It must arm the next wake before
checking for a busy launch, since that launch can still fail. The check assumes
that thread hooks and callbacks return, enabled work runs and the shutdown
worker can start the reporter when the slot is free. It assumes no future
shutdown. [ReporterStartupTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReporterStartupTest.java)
checks actual thread identity, startup exceptions and the admission places
held through pickup. Cancellation and deadline signalling never run observers.

[BatchCleanupLaunch](BatchCleanupLaunch.tla) checks what happens when the standalone facade publishes a cleanup attempt
and starting the worker throws. The first callers must receive the failure. A later call can start a new cleanup worker
while admission remains sealed. `SelfWait` models a launcher waiting for its own worker during construction.
The reachability control requires that wait to be refused during a retry with the old failure still visible.
The [batch shutdown tests](../../modules/batch-module/src/test/java/org/simplejavamail/batch/BatchTransportExecutorShutdownTest.java)
also exercise rejection during a supplied-executor handoff, reentrant provider inspection and forced escalation.
An earlier force request still owes its cancellation effects. Once cleanup admits no
more work, another request joins it. Hold two live leases when issuing a forced
shutdown and check both before allowing either callback to return. The final close
count alone could conceal a missed invalidation. Let either callback return first
and check that cleanup still waits for the other. Force can invalidate both leases
before either return or just the remaining lease after the first return. The Java
tests check the accepted count under its lifecycle monitor in both orders.

[MailerShutdown](MailerShutdown.tla) applies the same single-launch rule to a Mailer. A preparation
can be copying the live Session when a callback that holds its properties calls `closeAsync()`.
The initiator can also call application code while freezing settings or creating the worker.
Either callback must be able to join an existing attempt and return. A blocking caller cannot wait
for its own launch or for a live copy it still holds. The cleanup worker releases the Session only
after the last such copy finishes. Rehearsal can carry on using the private settings.

The model bounds this interaction to one reader, one admitted operation and one possible launch retry.
It assumes property callbacks return and a caller retries a refused launch. The `Monitor`, `Wait`,
`Pin` and `Self` controls must reach different blocked participants. The [model checks](test_mailer_shutdown.py)
also distinguish a launch failure from cleanup that started and failed. The
[Mailer tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerShutdownContractTest.java)
observe actual monitor owners and worker construction. The [batch tests](../../modules/batch-module/src/test/java/org/simplejavamail/batch/BatchShutdownContractTest.java)
share the check that each caller gets a separate future for one attempt.

The progress dispatcher wakes on a new notification, acknowledgement or close. The default observer and a caller-runs
executor can both leave interruption on that thread. The [dispatcher tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendProgressDispatcherTest.java)
and [public send tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailSendProgressSmtpTest.java)
check that delivery continues and a separate application executor retains its own interrupt flag.

### Connection diagnostics

Imagine that reading a Session setting starts a second connection test. The getter can
already hold a monitor that another check needs. In [ProbeCapture](ProbeCapture.tla)
the other check has the diagnostic lock. Asking for that lock inside the getter would
strand both threads. `Wait` reproduces this order with the guard removed. `OverlapReach`
requires the other reader to hold the lock at re-entry. Refusal lets the getter
return and the other check finish. The ordinary check explores every order.
The [Java replay](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeCaptureRace.java)
waits for the competing reader to block on the caller's settings, then checks that
the reader still holds the exact diagnostic lock. Shortening that critical section
must fail the ownership assertion even if the nested check still refuses. A child
process can record the two reciprocal owners without depending on the cycle to unwind.
A timeout alone supplies no evidence of a cycle.

The same restriction applies when the getter runs during an offline preview, even
if it asks B to check all routes and only a later route leads back to A. Refuse before
B makes a connection. `InnerExit` drops protection when an inner copy ends. `Sticky`
keeps it too long. `NestedReach` shows that an inner copy can fail, the outer getter
can still refuse a check and a later check on the same thread can proceed.
Only this witness restricts re-entry to after the copy. `InsideReach` exercises the inner
call itself. `InsideGap` drops protection only while that call runs and restores it on return.
A check solely at the end of the outer copy would miss the gap. `HeldReach` requires the other reader
to own the lock before the inner call. Acquiring it after the refusal cannot establish that order.

Suppose the executor reports rejection after running a check inline. The application still receives
the result of the check it ran. If rejection wins before pickup, even a late worker holding a copy
must leave the relay alone. The [startup model](ProbeStartup.tla) checks both orders.
The [Java pickup contract](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/MailerPickupContractTest.java)
also checks an executor that throws an `Error`. The caller receives the original error in either
order. Count actual credential requests and connection checks to establish who won pickup.

After pickup, the same model follows successful and failed local checks, credential requests,
connection setup and the decision to visit a second route. It assumes admission succeeded.
It separates the interrupt event from the current
thread flag because a blocking supplier can clear the flag while passing on an interrupted wait.
An ordinary credential refusal still allows the inspection to continue. The
[Java replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeStartupTest.java)
observe credential calls, connection attempts and the outcome at the relevant boundaries.

| Faulty control | Java observation |
|---|---|
| `Inline` | A completed check keeps its report even if the executor throws. |
| `SkipToken` | Hold the supplier open until the executor throws. A successful return must still lead to a connection. `SupplyReach` checks this ordering. |
| `LoseClaim`, `SkipReady` | Pause a worker just after pickup and make the executor throw. The worker must still own the check and open the first connection if healthy. |
| `Invent`, `EarlyPeer` | An ordinary return leaves the flag clear. Never grant even temporary permission to inspect a peer before the routing decision. |
| `InvalidWrite`, `ReadEntry` | A command needs a connection. A pending read can consume a signal visible at entry. The next command must stay unsent. |
| `Rejected` | Running the saved task after rejection never requests credentials. |
| `Premature`, `Discarded`, `Restart` | Rejection settles immediately, a discarded copy has no effects and a late executor failure cannot reactivate a completed check. |
| `Revive`, `EarlyReport` | A saved task cannot erase a rejection. A running worker owns completion even when the executor throws. |
| `InvalidContact`, `LocalToken` | Support discovery for an invalid draft needs no connection. An interrupted settings copy must not reach the credential supplier. |
| `BypassCleanup`, `NoRestore` | Even a stop before the next write decision requires cleanup. The caller must regain the interrupt flag on exit. |
| `Credentials` | An interruption while waiting for Session access prevents the token request. |
| `Source` | Reading the fixed token can clear the flag left by the supplier lookup. Neither supplier should run. |
| `Token` | An interrupted supplier wait prevents the next relay's credential request. |
| `Connect` | Returning a token with the interrupt flag set leaves the listening socket untouched. |
| `Invalid` | Provider discovery clears the flag after validation failed. The next relay receives no credential request. |
| `Command` | After an interrupted EHLO, Angus can clear the flag while choosing a login mechanism. The first relay must see no AUTH. |
| `Abandon` | A stopped setup still goes through cleanup. The Java test independently counts socket closes. |
| `Settings` | A converter, locked value or inherited fallback can clear the previous read's flag. Observe the first socket and the following route separately. |
| `Capture` | An interruption while taking the route snapshot survives the next setting lookup. |
| `Address` | One successful validation returns with the flag set. The next can clear it. |
| `Prepared` | An interruption while resolving local metadata or the sender prevents connection. |
| `Support` | The provider lookup can return normally with the flag set. Neither relay should see a connection. |

These local steps may repeat. The model lets a later call consume the thread flag
independently of the inspection's record. Check both the first connection and permission
to continue. `LocalReach` requires an uninterrupted run to reach both relays.
`InvalidReach` lets the next route try an ordinary rejected draft.
`LocalTokenReach` shows that a healthy preparation can lead to a credential request.
The Java driver input for the route decision covers two model actions. `Decide` records
permission to continue. `Exit` restores the flag and completes the caller's result.
`CommandReach` requires a healthy first relay to see AUTH and the next route to request credentials.
The [Java driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeInterruptionContractTest.java)
also checks the first EHLO, fallback HELO, STARTTLS and a login challenge response. It observes the
commands on the relay independently of the connection report.

The [Session tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeSessionTest.java)
also force paired reads in the managed adapter. A socket setting can stop the first
connection. The next getter can clear that flag and throw before a transport exists.
The interrupted caller must still skip the next relay. The same setup failure without
the interrupt must leave that relay eligible. Reading a delivery option can also
stop MAIL FROM on a connection that is already open.

The [copy tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeSettingsTest.java)
also exercise an interrupt between inherited getters, between cloning and enumeration,
while rebinding a managed factory and while replacing the write-timeout scheduler.
`probe-prepared` checks the same history for both a sender lookup and an inherited read.
Compare an ordinary failure with a failure that consumes a stop. Only the former permits
the next visit. The validator control starts a fresh check as soon as the copy is complete.

For `ReadEntry`, observe the flag before the greeting or challenge reply and let the read
clear it. `ConsumedReach` checks that cleanup is still reachable without another command.
The [factory tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeFactoryInterruptionTest.java)
count physical attempts on A separately from B. A replacement inside a provider call is possible
when fallback is enabled. The model checks the next authorization by SJM.

[ProbeSetup](ProbeSetup.tla) zooms in on one already admitted operation. A pending
reply can trigger cleanup before the outer read returns. The test must distinguish
a visible signal from a local decision to stop a new action, and a real refusal from
a provider exception that merely translates that decision. `ReplacementReach` shows
a provider replacing a socket after the signal was raised, before SJM observed it.
Check the first request separately from the later routing decision. A refused login
can leave a different relay eligible without ever authorizing CONNECT on the same proxy.

If an application socket throws when asked whether it is closed, follow what happens
next. `DisposalAttempt` checks which owner still had to try. `ReleaseEvidence` checks
what the outcome tells us. `StatusReach` exercises the case where that close succeeds.
`SecondaryReach` keeps a cleanup problem alongside an earlier refusal. A confirmed
previous close (`PriorReach`) permits the owner to skip a redundant call. The Java
tests let the physical socket throw both before and after releasing it. Only the test
fixture can distinguish those outcomes. The report must acknowledge that uncertainty
in either case.

| Observation | Java check |
| --- | --- |
| The proxy receives login but never CONNECT after the caller stops. | [Proxy handoffs](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeProxyInterruptionTest.java) and [socket callbacks](../../modules/authenticated-socks-module/src/test/java/org/simplejavamail/internal/authenticatedsockssupport/socks5client/SocksSocketProviderTest.java) |
| The cleanup writer runs inside the read. The check remembers the signal. A local stop never becomes evidence of a TLS or login failure. | [Nested replies and setup](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeReplyBoundaryTest.java) |
| The relay refused a login before an interruption prevented a second credential lookup. | [Login replies](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeAuthenticationReplyTest.java) |
| QUIT fails inside the read of a malformed answer. The unanswered recipient stays unknown and the connection report shows the cleanup problem. | [Cleanup replies](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeCleanupReplyTest.java) |
| A throwing trust callback releases the TLS wrapper and keeps the first exception. | [Provider ownership](../../modules/angus-mail-provider-module/src/test/java/org/simplejavamail/internal/mailprovider/angus/AngusSslSocketFactoryTest.java) and [loopback checks and sends](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/SmtpSocketFactoryFallbackCharacterizationTest.java) |

The two route models overlap at admission. In `ProbeStartup` the executor can report
rejection just before the worker requests a token or just afterward. The worker keeps its
turn in either case. Compare both orders with rejection before pickup. The handoff model
assumes a worker has already picked up the task. Use the Java checks for the actual Session,
credentials, protocol responses and [daemon leases](../../docs/concurrency/16-cli-daemon.md).

An application has checked A and B successfully. The next relay is C. What happens if B closes
before C's credential supplier runs? The answer depends on whether C has admitted the exchange.
Before admission, skip C. Once C admits the exchange, let it finish and keep its answer.
Now make B a member of A's cluster, with C configured as A's failover. Closing B alone
leaves C available. The [route tests](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeRouteClosure.java)
hold the same reply in each case. `EarlyMemberReach` also covers B closing before admission.
An earlier relay holds its reply until B closes, so either cluster order works.
The caller keeps B's unsuccessful finding and C's successful one. `FalseStop`
checks that a retired path alone cannot produce an interruption. `EarlyResult` checks
that a successful destination cannot settle the aggregate before release. `DestinationPending`
also keeps the individual result open through reset, close and the wait to return the destination.

Hold B's QUIT open and ask one Mailer to close. Check which Mailer is closing, which
command B still owes an answer to, and whether that Mailer's operations have drained.
A close future alone can stay pending while a separate cleanup task runs. For a held
destination the operation itself must still be outstanding.

Now retire an owner, interrupt the caller or do both after the last visit. Sample the peer
when it answers and again when the aggregate is published. `EraseRetired` and `EraseInterrupted`
rewrite that final row. Only a stop or retirement before admission can justify skipping a peer.
Likewise, a stop during RCPT, RSET, QUIT or scope return can give the same unsuccessful answer.
The Java fixture records the actual trigger and compares it with the named schedule before
publishing a replay marker. A shared schedule must be listed once for each wait it exercises.
A listener publication and a connection check have separate drivers. Moving a schedule
from one to the other must fail even if the global list stays complete.

`captured` fixes whether the list contains a further destination before any callbacks run.
`EveryFinding` requires a decision for that destination, even if it is skipped.
`NoRetiredPeer` checks permission to contact it and `AllSucceeded` checks the combined
outcome. `CheckPeer` represents admission and a successful exchange on an otherwise
healthy peer. The detailed two-wait admission and post-admission checks apply at
`Enter` for whichever destination is under test.

The [probe handoff model](ProbeHandoff.tla) begins after the earlier findings. C's diagnostic lock
can become available while the caller still has to wait to enter C's lifecycle. A check between
those waits could let a retired route through. Returning C's scope can block again after QUIT.
Even then, the caller can wait a second time to release A. Imagine the caller is interrupted
at that last wait. Every relay can have succeeded while the overall inspection was interrupted.

```mermaid
flowchart LR
    Lock[Wait for diagnostic lock] --> Scope[Wait for lifecycle monitor]
    Scope --> Check{Interrupted or retired?}
    Check -->|Yes| Skip[Skip login]
    Check -->|No| Exchange[Check relay]
    Exchange --> Cleanup[Reset if needed and close]
    Cleanup --> Return[Return destination scope]
    Return --> Record[Record destination result]
    Record --> Finish[Release initiating scope]
    Skip --> Finish
    Finish --> Publish[Check interruption and report overall result]
```

[DeliveryRouteInspectionTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/DeliveryRouteInspectionTest.java)
holds B's final reply until route capture has finished. It then blocks C's caller on the chosen monitor.
[ReplayBarrier](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ReplayBarrier.java)
checks the owner, monitor identity and blocking method. This distinguishes membership capture, admission
and scope return even when they use the same monitor. Both connection and recipient checks must retain
the earlier successes and skip C's login if permission expires before entry. The final-release
test uses distinct Mailers so holding A's monitor cannot accidentally block C's return instead.
Interrupt at B's own return to check that its successful replies survive while its result
becomes unsuccessful. Move the interruption to A's final release and both rows stay successful.
At admission, check which owner actually closed while the destination is blocked. On the wire,
read the pending command immediately before interrupting. A label that moves with a callback
cannot prove that RSET was pending.

`SkipClose` checks that retiring a member before its recipient reply cannot let it skip disposal
after reset. `BeforeResetReach` and the [member test](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeRouteClosure.java)
exercise this earlier order. A confirmed reset alone cannot discharge the close obligation.

| Faulty control | What can go wrong | What to observe in Java |
|---|---|---|
| `Early`, `Retired` | Permission expires while waiting for the diagnostic lock. | Interrupt the caller or close A, B or C before releasing the lock. |
| `AdmissionInterrupt`, `AdmissionRetired` | The caller passes the first lock, then loses permission during lifecycle admission. | Hold C's `MailSendOperations.enter` and repeat both events. |
| `Drain` | The initiator can finish shutdown while the caller still owns A's scope. | A's logical drain stays pending until the caller skips the unavailable route and releases A. |
| `Late`, `LostReply` | A final positive reply hides an interruption, or the interruption erases the reply. | The recipient answer survives, any later recipient stays unattempted and the check fails. |
| `Reset`, `Close` | Successful cleanup hides an interruption. | The relay interrupts the caller before answering RSET or QUIT. |
| `Forget` | Socket cleanup consumes the thread flag after a reply. | The destination keeps the reply and the inspection still reports interruption. |
| `Peer` | The report says interrupted, yet the next relay receives the sample. | Count actual connections on an eligible second relay. `PeerReach` requires a connection on the uninterrupted path. |
| `RetiredPeer`, `MissingPeer`, `Partial` | A closed path allows contact, loses a row or returns success. | `InitiatorReach` and `SharedReach` keep the earlier reply, a reason for skipping C and an unsuccessful inspection. |
| `WrongOwner` | A former member closing unnecessarily disqualifies a healthy peer. | `MemberReach` requires all three findings and actual contact with C. |
| `Return` | The provider finished but the caller was interrupted while releasing C. | Hold C's `MailSendOperations.finished` after QUIT. Both the destination and the overall inspection must report interruption. |
| `Finish` | The aggregate missed an interruption while releasing A. | Hold A's `MailSendOperations.finished` after C returns. Keep every successful destination result and mark the overall inspection interrupted. |

`ReplyReach` requires the accepted model to reach an interrupted exchange with its reply intact.
`AdmittedReach` checks that closing B during C's exchange still permits a successful result.
`DrainReach` checks that A can finish draining after the caller releases A but before it assembles
the aggregate. The caller uses the detached findings and the interruption record for this execution.
In [the two-relay replay](../../modules/simple-java-mail/src/test/resources/mail-execution/probe-stop-peer.json),
`Consume` remembers the observed interruption and clears the simulated thread flag during cleanup.
`CheckPeer` models the decision to contact an otherwise healthy next relay. The
[Java driver](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeInterruptionContractTest.java)
observes the second socket independently of the first relay's report. It also checks the
[uninterrupted case](../../modules/simple-java-mail/src/test/resources/mail-execution/probe-visit-peer.json).
The [Java replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeHandoffTest.java)
read `isInterrupted()` from the last recipient report and the aggregate independently.
They never need to infer an interrupted destination from warning text. The Java assertions
also check the embedded connection separately. For instance, a completed login remains
successful when a later reset is interrupted. Compare the
[destination return](../../modules/simple-java-mail/src/test/resources/mail-execution/probe-return.json) and
[initiator release](../../modules/simple-java-mail/src/test/resources/mail-execution/probe-finish.json)
histories to see why an aggregate failure alone would miss a regression.
Run `python tools/mail-execution/check.py --model ProbeStartup --model ProbeSetup --model ProbeHandoff` to explore the orders.
Use `-Dtest=ProbeHandoffTest -Dexecution.scenario=probe-finish` for the initiating Mailer's final wait alone.
To challenge that replay in a disposable build, pass `false` for the interruption flag in
`SmtpProbeRequest.all`. The first three checkpoints should still show an accepted reply, confirmed
reset and successful destination. Only the last checkpoint, `outcome`, should fail.

Progress assumes earlier checks and credential suppliers return, the thread runs, the lifecycle monitor
becomes available and the relay eventually answers. An application callback can request `closeAsync()`
and return. Waiting inside that callback for its own inspection to drain would break this assumption.
A separate Java test exercises the supported callback on a borrowed executor.

[Route capture](../../docs/concurrency/10-connection-failover.md#inspecting-routes) can wait on pool publication
before taking any diagnostic lock. Only `testConnection()` can need a pool lease. The caller holds the initiating
lifetime throughout the inspection and at most one destination check lock. An async probe occupies an executor turn.
The [lifecycle guide](../../docs/concurrency/02-mailer-lifecycle.md#closing-while-a-connection-check-is-running)
explains why a credential callback cannot start a second synchronous check. `MailerConnectionTestLifecycleTest`
and `RetryEntryScopeTest` exercise shutdown and nested calls.

#### Checks from a pooled operation

Imagine that a callback has the last connection. Which thread can give it back?
The [pooled diagnostic model](PooledDiagnostic.tla) follows that borrower and one optional
health check. It uses the active operation from [ExecutionDependencies](ExecutionDependencies.tla)
and gives the health check a turn on the Mailer's diagnostic monitor. A probe only needs that
turn. A health check can also need a pooled connection.

| With the guard removed | What prevents the callback from returning |
| --- | --- |
| [Own connection](../../modules/simple-java-mail/src/test/resources/mail-execution/diagnostic-own-lease.json) · `Open → Request → TakeTurn` | The callback has the diagnostic turn. Its health check waits for its own connection. |
| [Busy monitor](../../modules/simple-java-mail/src/test/resources/mail-execution/diagnostic-busy-turn.json) · `Open → Compete → Request` | A health check holds the turn while waiting for the connection. The callback's probe waits for that turn. |

With only the lease guard in place, the following two cases must still expose the wait.
Neither thread has borrowed a connection yet.

| While opening a connection | What prevents the health check from finishing |
| --- | --- |
| [Last place](../../modules/simple-java-mail/src/test/resources/mail-execution/diagnostic-last-place.json) | Setup has reserved the last place. The health check holds the diagnostic turn and needs that place. |
| [Spare place](../../modules/simple-java-mail/src/test/resources/mail-execution/diagnostic-spare-place.json) | The health check can reserve a second place but needs the first allocator to return. |

Run `python tools/mail-execution/check.py --model PooledDiagnostic`. All four faulty versions must
stall without a timeout. The [Java replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PooledDiagnosticReplayTest.java)
use the same arrival orders up to the request. With the guard enabled the callback can catch
the refusal and the invoice can go through. The competing check can reuse the returned
connection or finish opening its own. The original thread can run a fresh probe after
handback. The [loopback test](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PooledDiagnosticTest.java)
checks actual connections and deliveries. If a regression blocks the callback, the test identifies the waiting thread
and interrupts the pool claim to release the test threads.

The two setup cases instead run in a [child JVM](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PoolSetupDiagnostics.java).
The socket factory waits for the competing health check to reach the relevant pool wait,
then asks for a probe. A blocked allocator and the owner of the diagnostic lock identify
the cycle. The test can terminate the child without depending on that cycle to unwind.
Elapsed time alone cannot establish that the cycle occurred.

For a [driver check](#verify-or-propose-scenarios) in a disposable build, remove only the
physical callback guard. Both setup cases must diverge at the first observation,
`nested=waiting`. Omitting the observation between address validations must instead let
`probe-address` see `connection=started`. Omitting the check between credential lookups
must let `probe-token-source` see `credentials=requested`. Restore each decision and
require the original observations again.

The other configurations check spare capacity, dedicated connections, separate workers and
a switch with two overlapping leases. Clearing a single flag on the first return would allow
a check too early. Keeping it after the last return would reject the next independent check.
These cases assume the callback eventually returns after the refusal. They cannot establish
progress for application code that waits on another worker's future.

`LostLease` and `Drain` make the refusal itself damage the outer operation.
`RefusalPreservesOwner` checks both the loan and admission at that transition.
The [disposal regression](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolCallbackCloseTest.java)
also calls a health check after a nested setup failed. The enclosing callback must still be protected.

### Reviewing Java waits

Use the [advisory report of changed Java paths and declarations](../../docs/DEVELOPMENT.md#reviewing-production-java-changes)
to find decisions outside the inventory. Run `python -B tools/mail-execution/review_java.py --revision HEAD` for uncommitted changes or supply a reviewed revision or saved tree. An incomplete report lists unreadable paths and still shows the changes it could inspect. For each decision that authorizes work, follow Java calls in both directions. Look for an
implicit monitor on a helper, a callback, an executor handoff or a resource returned by try-with-resources.
For each place where the caller can still wait, ask what another participant can change before it resumes.

- **A different outcome is possible.** Give the competing action room to occur. In
  [ProbeHandoff](ProbeHandoff.tla), `Release → Interrupt → Enter` reaches the second wait.
  A combined release and entry would exclude it. The [wait checker](wait_contracts.py) walks the
  uninterrupted path and requires a separate interruption schedule at each wait through release
  of the initiator. It checks retirement at both entry waits and again after admission.
- **The same decision still applies.** Keep one modeled state and exercise each Java wait. A queued
  [listener offer](PublicationReplay.tla) can wait on an executor, FIFO admission, alarm installation
  or a pool recheck. Pause and close must each reach all four places while the callback is still unentered.

When supplied with a Surefire report, the [checker](handoff_checks.py) uses the JDK's `javap`
to compare monitor entries, synchronized methods
and call order in selected probe and listener methods against the reviewed build. It cannot
establish which monitor is still held at a callback. This comparison can flag a new
helper or a moved check after a source digest has been updated. A difference asks for review. A compiler
change can alter this order too. Examine the affected path and adjust the model, barriers and expected
calls together where needed. The comparison does not infer what arbitrary callees do, cover every branch
or discover all Java waits. The behavioral tests still need to reach the actual wait and observe the decision.

For example, the compiler can put a call inside a lambda in a separate method. A new monitor in its
callee can leave the enclosing call list unchanged. Start with the changed Java paths, including new
files and initializers, even when the inventory reports no differences. Identify the last check,
the next effect and any owner that can change the answer in between. An unchanged monitor entry
also says nothing about which object was locked.

### Checking relay setup and background demand

Ask two independent questions when a connection fails. Was it safe to leave the first relay? Has its
owner actually returned the resources? [PinRoute](PinRoute.tla) checks the first verdict against
the provider input and the permission against the caller's choice. Keep both steady through
cleanup. Comparing two recorded verdicts alone would miss the same mistake in both. A factory retry that could erase a key
rejection fails preflight. The witnesses also require a strict stop, an authorized switch and an
ordinary outage. [PinRouteTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/PinRouteTest.java)
replays seven schedules with pooling, a scoped connection and direct sends. A real 421 reply
in the loopback fixture allows a switch. An unclassified provider exception stops both callers
before any login or submission. The replay holds A's local close and independently records
whether B started before that close returned. Each Surefire index must identify its own
manifest entry even when two schedules have identical observations.

[RouteActivation](RouteActivation.tla) asks when a child pool can start. Rejecting a parent's
configuration must prevent registration. If the parent's pool fails later, an already warm
child has to drain before the first restoration write, and restoration precedes release.
Check the provisional property while drain is blocked. A second owner being refused alone would
miss an early write. Also require the final registration check and a fully activated route for
a successful build. The Java construction tests exercise an invalid middle destination too.

[CoreDemand](CoreDemand.tla) covers one worker pass and one competing foreground allocation. In
[CoreDemandTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/CoreDemandTest.java)
an application Session blocks the first or final permission check, tries a synchronous close and a
live inspection, and allows shutdown to finish only after the callback returns. The allocator’s own
tests count permission calls, foreground claims and allocations. The SJM replay checks ownership
through Session reuse and checks the only pool place while each callback is held. The initial
call leaves that place available. The final call holds it. The model checks actual reservation
and publication against the preceding demand, permission and shutdown state. It also checks
entry into both callbacks. In the Java replay, hold the callback until the pool has acknowledged
the shutdown request and its retirement future is still pending. Calling `Mailer.closeAsync()` alone
would let the callback return before the cleanup thread even reached the pool. Check the original
Session owner during this wait, then verify reuse after drain. A foreground allocation can publish its own place without worker permission.
A worker cannot discard that claim or finish it on the borrower's behalf. If shutdown wins
after reservation, skip the final callback. If it has already entered, drain through return.
The allocation and disposal tests in Generic Object Pool observe these effects directly.

Run `python -B tools/mail-execution/check.py --model RouteActivation --model PinRoute --model CoreDemand` for these models.
The [Java evidence check](../../docs/TESTING.md#replay-capacity-scenarios) also requires provider rollback,
warmup, key rotation, refusal before a retry and the daemon’s authenticated lease under changed pins.

## Keeping the wait inventory current

Each entry ties a wait to Java methods, its release path and either a replay or a checked Java boundary suite. The classpath check also requires fresh, passing reports for those boundary suites. Add a producer for each internal dependency, record the minimum edges in [the checker](wait_contracts.py) and mark an external leaf explicitly. Each source anchor must name a declaration in its reviewed file. Check the connected participants together when two producers depend on each other. The [source check](wait_contracts.py) covers the listed Java files, including helpers and lock scopes. A change to an unrelated method or comment in those files also requests review. New dependencies in unlisted files still need maintainer attention.

After inspecting a change, update the affected contracts and their checks, then record the new SHA-256 shown by the command. It reads UTF-8 with line endings normalized to LF. The report check also compares five named artifact versions with the current Java replay classpath. A rebuilt snapshot with the same version requires separate inspection. These checks identify when to revisit the model. The replay and TLC results establish the evidence for the bounded cases.

## Checking the same promise across Java operations

Start with a decision an application can observe. For example, can a task retained by a failing
executor call the application later? Reuse the [controlled executor](../../modules/core-test-module/src/main/java/testutil/execution/PickupExecutor.java)
to vary failure timing and type independently. Let each operation supply its own entry point,
the callback that counts actual work, and its own result assertions. A retry already has an earlier
refusal to preserve. A capacity callback can owe the Mailer a grant. A diagnostic owes no send receipt.

When comparing checks, keep cases chosen independently of the test authors separate from examples
used to develop the drivers. Freeze the inputs and expected effects before disclosing the cases.
Score discovery first. Then try the supplied inputs against the unchanged assertions or history
matcher. Report the first wrong effect, whether a valid neighbor still works, and any case the
driver cannot express. A change to a fingerprint only requests review. A timeout alone cannot
identify a deadlock. See [ADR 0047](../../docs/adr/0047-predictable-mail-execution.md#measuring-what-the-checks-detect).

### Challenge a promise

Start with [the caller's contract](../../docs/adr/0047-predictable-mail-execution.md#check-promises-independently).
For example, after an executor refuses an inspection, nobody needs to run the saved task
to tell the application about the refusal. Count any actual credential requests as well.

1. Write down who can act, the point at which permission changes and the first visible
   effect. Include a legal order in which the operation must proceed. If someone is
   waiting, name the actor that can release them and the conditions required for progress.
2. Record the ordinary assertions in [obligations.py](obligations.py) alongside the
   decision, Java evidence and an example where applicable. Keep the ordinary
   [input choices](expected_profiles.py) separate from the configuration under test.
   A profile with the wrong number of workers can check every named assertion
   without ever exercising the intended contention.
   The [profile reader](tlc_profiles.py) runs [TlcProfiles.java](TlcProfiles.java) in source mode
   against the same verified TLC jar. One process reads a batch. It distinguishes invariants
   from temporal properties and compares typed scalar bindings, specifications, constraints
   and deadlock settings. An operator substitution or unsupported exploration setting
   requires review. Keep witness constraints out of ordinary profiles so they explore all orders.
   The reader belongs to the tooling tests. It adds no dependency to the Java replays or library.
   It cannot tell whether an assertion expresses the right behavior. Check the facts that
   distinguish controls too. For example, `Command` remembers the stop but ignores it,
   while `ReadEntry` loses it. Both end with the same write. In `PooledDiagnostic`,
   inspect the lease and shutdown together to distinguish `LostLease` from `Drain`.
   Check each wait's required examples independently before combining the lists.
3. Keep the approved histories and existing tests fixed. Challenge a single decision
   in an isolated copy, then restore it. Record the first wrong effect and confirm
   that the legal neighbor still passes. Run the existing tests first, then supply
   any missing schedule. Keep the two results distinct.
4. Choose observations that can differ. The first socket and the next credential request
   can both be absent. Interrupt after the first connection and before AUTH. Now the
   socket observation must say `started` while the next request says `skipped`.
   In the other direction, an ordinary token failure permits a second request
   although the first connection never opened.
5. Check progress beyond the first successful turn. Require evidence that a purported
   competitor can actually enter. If only a released slot can wake a borrower, identify
   how a release just before wait registration reaches that caller.

For example, remove `NoLateCommand` from a disposable copy of
[the ordinary profile](ProbeStartup-Progress.cfg) and run `python -B -m unittest test_check`
from the tooling directory. The minimum check must name the missing rule even though
the separate command control still fails as expected. Restore the rule and reorder
the declarations. That change must pass.

## Extend the harness

Add a typed trace mapping, an accepted model profile and a named schedule. For a new driver register its module, model and suite in [the inventory](replay-suites.json) and its local Java reader. List supporting modules in `check.DEPENDENCIES` so isolated checks and projections stage the same transitive dependencies. If the trace came from a faulty configuration, keep only the inputs needed to reproduce the situation. For example, an unrelated caller that joins and withdraws can disappear from a listener trace. Reversing two competing FIFO arrivals changes the schedule and requires review. The [trace tests](test_registration.py) also check the closing edge of a real `Dispatch-Fixed` cycle. They recover an opportunity to make a new offer without prescribing which listener receives it.

Register the Java driver with its suite, supported configurations, actor roles and inputs. Propose and review fixtures outside the resource directory. Run the independent model and replay checks below. Keep the independent tests for provider effects and worker scheduling. A finite Java run cannot establish indefinite fairness.

## Check the harness itself

Two controls can violate the same rule for different reasons. In `RetryWorkerJoin`, `Report` gives
back the place before the worker leaves. `Lost` keeps it after both acknowledgements. The runner
checks the expected violation. The Python suite also checks that the profiles differ and that the
last action, outstanding obligations and release count distinguish the two mistakes. It allows
other interleavings on the way there.

For Java, the [minimum witness list](boundary_evidence.py) names the observations a passing
boundary suite must contain. A filtered run is sufficient only if every required case and parameter
variant still ran. The report checks verify identity, passing status and a shared run ID. They cannot
tell whether a test body still asserts the right result. Exercise a deliberately wrong implementation
when changing what a driver observes.

Run the [focused suite](../../docs/TESTING.md#replay-capacity-scenarios) and the model checks separately. Run the [scenario comparison](#verify-or-propose-scenarios) when the model or the fixtures change. The [report check](check-replays.ps1) requires one passing case with the matching ID in the correct class for every manifest entry. Supply the same run ID to Maven and the check so stale reports cannot fill a gap.

When changing a driver, reproduce a known defect in a disposable copy of the same local build inputs, including uncommitted sources. Establish a passing baseline, change only the faulty decision, confirm the first mismatch and restore the original inputs. Require the unchanged scenario to pass again. For `alarm-revoked`, exposing the raw refusal after revocation must fail at `rejection`. For `listener-granted-close`, losing the unused grant at detach must fail at `retired`. For `worker-inline`, returning the place before inline notification must fail at `observer`. Returning it between notification and completion must fail at `continuation`. A timeout or compilation error does not establish a mismatch. Keep fault switches out of the library.

## From each promise to a regression

| Model and bounds | What to check | Java owners and replay cases |
| --- | --- | --- |
| [Pooled diagnostics](PooledDiagnostic.tla), one caller preparing a connection or holding up to two leases and one competing check | `Ownership`, `NoNestedWait`, `NoStaleRefusal`, `BorrowerReturns` and `ChecksFinish`. Refuse a nested check before it can wait for the monitor or pool. | [Four waits before and after handoff](#checks-from-a-pooled-operation) and [ownership through handback](../../docs/concurrency/06-pool-claims-and-leases.md#checking-while-borrowing). |
| [Probe startup](ProbeStartup.tla), two destinations and a repeatable sequence of local calls | `NoLateCredentials`, `NoLateConnect`, `NoLateCommand`, `StopBeforePeer` and `PeerEligible`. Remember an interruption independently of the current thread flag. | [Java replays](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ProbeStartupTest.java) check credential requests, connections and commands on the relay. |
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
| [Worker failure](RetryWorkerJoin.tla), one worker and one queued place | `RetryPlace` keeps the place until the second acknowledgement. Reporting can finish before physical exit. | `MailSendReportFirstTest` and `RetryWorkerJoinTest` · `join-retry-startup`, `join-retry-decline` and `join-retry-race`. |
| [Retry permits](RetryPermits.tla), three tickets and two permits | `Balanced` and `SameReady` require the counter and the ready queue to agree with the live tickets. | `MailSendRetryCoordinator.Ticket` and `RetryPermitTest` · `permits-early` and `permits-double`. |
| [Attempt cleanup](AttemptCleanup.tla), two possible replies and two cleanup actions | `BothReleases`, `ReplayAuthorized`, `RefusalPrimary` and `HistoryIndependent` check that optional history cannot veto a safe retry and real cleanup failure stops it. | `MailSendRetryingSubmission` and `MailSendCleanupControlTest.recordingFailureStillRetiresTheAttempt`. |
| [Retained scopes](RetainedScope.tla), one replacement and a draining participant | `RecheckGuarded` and `ReplacementReleased` check protection and cleanup during replacement. | `RoutedConnectionScope`, `RetryEntryScopeTest`, `RetainedScopeTest` and `BatchRetryJoinTest`. |
| [Recovery](Recovery.tla), two foreground claimants and one background observation | `ExclusiveRecheck`, `WaitForDisposal` and `OlderCannotOverrule` protect the current observation. | `ConnectionRecovery.Eligibility`, `RecoveryConformanceTest` and `SelectorRecoveryJoinTest`. |
| [Routing](Routing.tla), A, B and C, one replacement, a finite wait and a stricter stage | `MembershipStaysFrozen`, `FiniteMembership`, `ChoosesAvailablePeer`, `OnlyOutagesAdvance`, `RefusalPreserved`, `PinnedVisit`, `PinnedSubmission`, `EventuallySelected` and `EventuallyDecided`. | [MailConnectionRoute](../../modules/simple-java-mail/src/main/java/org/simplejavamail/mailer/internal/MailConnectionRoute.java), [PoolRoutingCapacityTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/failover/PoolRoutingCapacityTest.java) · `afterSetupFailsCurrentRoomChoosesTheNextOriginalMember` and [ConnectionFailoverTest](../../modules/simple-java-mail/src/test/java/org/simplejavamail/mailer/internal/ConnectionFailoverTest.java) · `aDepartingPeerCannotEraseTheAuthenticationFailureSeenByAnEarlierStage`. |

## Assumptions and limits

Safety asks what must hold after every step. Progress asks whether an execution can keep going forever without serving a live request or finishing closure. Time is represented by event order, such as a timeout arriving before a worker can run. Positions in a queue model arrival order. Membership uses registration identities. The route uses one deterministic strategy and a budget of zero or one wait tick. The models deliberately abstract the email content, connection internals and database.

A progress configuration states which continuously enabled actions eventually run. For admission, earlier callers must release, spend or lose their places and entered handlers must return. For dispatch, each executor must service each accepted task. Giving an executor some work forever is insufficient if it can ignore Billing forever. For retry and routing, timers, selection, setup, cleanup and reporting must progress. The models do not assume that the desired listener wins, a particular relay recovers or an external job is acknowledged.

When a check fails, compare the action sequence to the public contract first. The model may permit an impossible step, miss an environmental assumption or expose a real defect. Replay the sequence in Java with a controlled executor, clock or loopback fixture. Keep that test and the corresponding property together when the contract changes. Use [the test guide](../../docs/TESTING.md#replay-capacity-scenarios) for the reactor checks. TLC cannot check Java memory visibility, provider I/O or all possible production sizes.
