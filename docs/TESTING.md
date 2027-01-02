# Selecting verification

Choose tests for the behavior and boundary affected by a change. The table is a starting point, not an automatic selector; inspect the affected code, tests, and build when choosing a narrower or broader scope.

Use one local JDK, normally JDK 17. Full-project verification and checks across JDK versions and operating systems belong to the pipeline. Do not repeat the full suite locally on JDK 11, 17 and 21. An actual version-specific failure can justify a focused reproduction on that version.

When switching JDKs, rebuild the affected reactor dependencies with the selected compiler. Changing `JAVA_HOME` alone can leave cached classes from the previous JDK; coverage comparisons also require matching production class files.

| Change | Default development checks |
| --- | --- |
| Investigation or documentation | Relevant inspection or documentation checks. Run Java tests when tested or packaged content is affected. |
| Localized behavior fix | Run a focused baseline, the regression and neighboring controls, and the nearest integration boundary. |
| Production Java changes that affect execution | Use the [advisory review](DEVELOPMENT.md#reviewing-production-java-changes) to find affected owners, including unregistered ones. Exercise the competing orders at each changed decision. Use the [execution checks](#replay-capacity-scenarios) where the model or replay applies. |
| Shared configuration, public API, provider boundary, or cross-module lifecycle | Expand to affected modules and applicable contract and consumer checks. |
| Test consolidation or runtime improvement | Check the affected tests and nearest boundaries on the local JDK; leave complete verification to CI. |
| Release | Confirm the pipeline's required full and compatibility checks passed for the release revision. |
| Explicit request for a local full verification | Run the requested scope and JDK; do not expand to additional JDKs automatically. |

Tests for shared core behavior can live in `modules/simple-java-mail`, even when the implementation lives in `modules/core-module`. Use `-am` to compile required reactor dependencies from current sources. The following examples run on JDK 17 or newer from the repository root; adjust the selection to the change:

```powershell
# Pool configuration: resolver, public Mailer wiring, pool and batch boundaries
mvn -pl modules/simple-java-mail -am test "-Dtest=ConfigurationResolverTest,LayeredMailerConfigurationContractTest,MailerConfigurationWiringTest,PoolConfigurationContractTest,BatchConfigurationResolutionTest" "-Dsurefire.failIfNoSpecifiedTests=false"

# MIME conversion: public conversions and parser
mvn -pl modules/simple-java-mail -am test "-Dtest=EmailConverterTest,FluentEmailConversionTest,MimeMessageParserTest" "-Dsurefire.failIfNoSpecifiedTests=false"

# CLI parsing and generated option bindings
mvn -pl modules/cli-module -am test -Pparallel-cli-tests "-Dtest=CliCommandLineConsumerTest,CliRepeatedBuilderOptionsTest,CliConfigurationInputContractTest" "-Dcli.test.forkCount=4" "-Dsurefire.failIfNoSpecifiedTests=false"

# Shared configuration: core input checks and main-module consumers
mvn -pl modules/simple-java-mail -am test "-Dtest=ConfigLoaderRequiredInputsTest,ConfigLoaderTest,ConfigurationResolverTest,SimpleJavaMailFactoryTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

The Surefire option allows upstream reactor modules without a matching test to continue; it can also hide a misspelled or misplaced selection. Check the current run's output or fresh Surefire reports to confirm that **each intended class ran with cases**, and treat a missing or zero-case class as failure. Add CLI process or packaged-distribution checks when those boundaries are affected. A focused `test` run does not establish complete configuration-contract coverage. A partial `-Dtest` run reaching `verify` needs `-Dconfiguration.contract.skip=true` and remains a partial check.

The pipeline owns the full JDK 17+ checkpoint (`mvn clean verify -Ppublish-cli`) and the real JDK 11 library lane (`mvn -pl '!modules/cli-module,!modules/jacoco-aggregator-module' verify`). The [CLI daemon](../.github/workflows/cli-daemon.yml) and [Spring Boot compatibility](../.github/workflows/spring-boot-compatibility.yml) workflows describe the JDK and platform combinations. GitHub Actions is disabled in this repository. Check the actual pipeline reports for the revision you intend to release. Keep existing release and CI obligations, including SMTP conformance, as documented in [MAINTAINER_WORKFLOW.md](MAINTAINER_WORKFLOW.md) and [DEVELOPMENT.md](DEVELOPMENT.md). These commands are not routine local development checks. On affected Windows checkouts, add `"-Dlicense.skip=true"` as described in the development guide.

The CircleCI root-verification job can be explicitly requested on `codex/10.0.0` or `codex/test-reduction-20261113`. Trigger a pipeline for that branch with `run-root-verification: true` and `root-verification-scope: full`. Use `failure-control` for the fixed main-module diagnostic selection, `main-reuse-control` for the fixed JVM reuse and global-state selection, or `cli-fork-control` for the fixed CLI process/cache selection; a passing control is not complete verification. The request parameter defaults to `false`, so normal pushes do not start the full suite. Release and SMTP-conformance workflows retain their existing triggers.

The main module reuses its test JVMs by default. `-Dtest.forkCount=4` sets the number of ordinary test JVMs; methods remain sequential inside each JVM. Five classes tagged `fresh-parent-jvm` run in a second execution with a fresh JVM per class: `SmimeSignAndEncryptTest` installs a global security provider, `MimeMessageHelperTest` and `MimeMessageHelper2Test` enable the permanent module-recheck switch, `ModuleLoaderTest` clears the shared module cache, and `AutomaticImageCidLocaleTest` reseeds the shared random generator. Keep these exceptions explicit. Tests that already use their own child JVM or classloader retain those boundaries. `BatchSupportTest` exercises shutdown on a fresh component so the cold path remains covered even after the shared batch module has been initialized.

For a focused before/after reuse control, add `-Dtest.reuseForks=false` to run the ordinary selection in fresh JVMs again; leave the selection and fork count identical. Confirm selected cases across both main-module executions, including tagged-only and untagged-only selections, and treat an overall zero-case result as failure. The main reuse CI control checks every expected class. This control does not run the verify-phase configuration gates.

The opt-in `parallel-cli-tests` profile runs ordinary CLI test classes in four reused JVMs, followed by a separate one-JVM execution of the `cli-process-pressure` classes. The saturation and bounded-shutdown tests retain their original eight-client workloads, assertions and short deadlines; they run after the other test forks have exited. Both executions are part of the `test` lifecycle and retain every case. Methods remain sequential inside each JVM.

Override the parallel phase with `-Dcli.test.forkCount=1`, `2` or `4` when comparing the same focused selection. A test fork can start several child JVMs, so record actual runner capacity and process load. The explicitly requested CircleCI root and CLI controls use this profile. Without the profile, CLI tests keep their previous single reused JVM; existing release and compatibility jobs retain their settings. Confirm selected cases across both executions, including tagged-only and untagged-only selections. Treat an overall zero-case selection as failed even if Maven exits successfully; the focused CI controls check their expected classes automatically.

For performance work, compare the same focused selection before and after on the local JDK. Record actual cases, suite timings and relevant fixture/process starts; Maven wall time can also include compilation and metadata work. Start with one comparison and repeat only when noise or a failure requires it. Obtain the whole-reactor timing from the next normal pipeline run rather than repeatedly running all tests locally.

JaCoCo instruments the project namespaces `org.simplejavamail.*`, `testutil.*`, and `demo.*`. This keeps project and fixture probes while avoiding instrumentation of unrelated libraries. Align the agent filter with any new owned namespace, including generated classes; compare compiled class identities and project probe hits when changing this filter. The aggregate report's module list is a separate scope and does not include every reactor module.

Repeat a completed check if relevant sources, tests, build inputs, dependency artifacts, environment, or scope change, or if a failure or new concern appears. Reuse earlier evidence only when those relevant inputs match. Report the selection and its limits accurately; do not describe a focused run as a full reactor or configuration-gate pass.

## Replay capacity scenarios

Maven runs the Java replays as JUnit tests. Use the [CircleCI workflow](../.circleci/config.yml) when
you want to check whether the implementation, the reviewed histories and the models still agree.
In [CircleCI](https://app.circleci.com/pipelines/github/bbottema/simple-java-mail), select **Trigger Pipeline**,
choose the branch and add the boolean parameter `run-mail-execution` with value `true`. Leave the other
parameters at their defaults. This runs three jobs in parallel on the selected commit. On `master`
this request runs the checks alone, without starting publication. The parameter defaults to `false`.
Regular pushes and the existing root and SMTP options keep their usual behavior. GitHub Actions stays disabled.

Open the **mail-execution** workflow. Each job's **Artifacts** tab has a `result.json` with the checkout
commit, tool versions, commands, durations and links back to CircleCI. Start with the failed step.

| Job | What to inspect | How to narrow it down locally |
| --- | --- | --- |
| `mail-execution-models` | Runner and tooling tests, then [ordinary rules and deliberate faults](../tools/mail-execution/README.md#read-the-result). Open `models.log` and the matching TLC log in `tlc.zip`. | Run `python tools/mail-execution/check.py --model SendRetry` for a retry failure. For a missing rule, check the ordinary configuration even if its faulty counterpart still fails as expected. |
| `mail-execution-scenarios` | `scenarios.log` identifies the [difference in the permitted histories](../tools/mail-execution/README.md#verify-or-propose-scenarios). The generated inputs and traces are in `tlc.zip`. | Run `python tools/mail-execution/check.py --verify-scenarios`. Compare the named fixture with the model before considering a change. Verification leaves the reviewed files alone. |
| `mail-execution-java` | Check the Tests tab, `maven.log`, `replays.log` and `boundaries.log`. The two report checks share the Maven run ID. The summary identifies the resolved Angus JAR by filename and SHA-256. | Use the selection below or reproduce one scenario by its suite and ID. Use Linux for the signal test. |

Use the three successful jobs from **one workflow**. A cancelled or incomplete job leaves the check
open. For the one-time 10.0.0 release check, see [Release](MAINTAINER_WORKFLOW.md#10-release).
These jobs leave the full Maven build, compatibility matrix and server checks to their own pipelines.

For the combined Java check, select the [reviewed replay suites](../tools/mail-execution/README.md#replay-a-scenario-in-java)
and the ordinary tests that guard the decisions between them. The CLI has its own test classes, fixtures
and Surefire reports. Use PowerShell 7 from the repository root. Both report checks need the same fresh
run ID. The dependency check uses the classpath recorded by the main-module test.

```powershell
$replays = ./tools/mail-execution/check-replays.ps1 -ListTests -IncludeCli
$boundaries = python -B tools/mail-execution/wait_contracts.py --list-tests --include-cli
if ($LASTEXITCODE -ne 0 -or !$boundaries -or !$replays) { throw 'Incomplete test selection' }
$tests = "$replays,$boundaries,ModuleLoaderTest"
$run = [guid]::NewGuid().ToString()
mvn -pl modules/cli-module -am -Pparallel-cli-tests verify "-Dtest=$tests" "-Dexecution.replayRun=$run" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dconfiguration.contract.skip=true" "-Dlicense.skip=true"
if ($LASTEXITCODE -ne 0) { throw 'Focused execution verification failed' }
./tools/mail-execution/check-replays.ps1 -IncludeCli -RunId $run
python -B tools/mail-execution/wait_contracts.py --include-cli --report modules/simple-java-mail/target/surefire-reports/TEST-org.simplejavamail.mailer.internal.ExecutionDependenciesTest.xml --run-id $run
```

Check the ordinary and fresh-parent runs in the main module and both the ordinary and
`cli-process-pressure` runs in the CLI. Keep the platform assumptions visible. The signal case
requires a Unix host. Unix-domain socket cases can skip only when the runtime reports that transport
unavailable. The forced TCP cases still have to run. This focused selection leaves the configuration
contract and release checks to CI.

For library work alone omit both CLI flags from selection and verification, target
`-pl modules/simple-java-mail -am test` and omit `-Pparallel-cli-tests`. This route needs no CLI build
or daemon test reports. A single-scenario run is useful for debugging but cannot supply complete evidence.
If an incremental build still links tests to a previous version of a shared test helper, rebuild the affected
test classes before interpreting the result.

For one scenario use the `suite` and `id` from its JSON fixture, for example `-Dtest=WorkerReleaseTest` with `-Dexecution.scenario=worker-inline`. The report check requires the entire replay selection. For model or fixture changes, run `python tools/mail-execution/check.py --verify-scenarios` separately. See [the fixture review procedure](../tools/mail-execution/README.md#verify-or-propose-scenarios). A green replay alone cannot detect an omitted legal alternative.

Choose neighboring Java tests from the [domain guide](../tools/mail-execution/README.md#which-caller-owns-the-next-decision).
The selection includes handoff, retry, subscription, idle-expiry and nested shutdown cases outside the named replays.
Add `BufferedWorkerStartupTest` and `ClusterProgressTest` when changing physical worker startup or cluster selection.

When changing who can report a failed send or give back a worker place, run
`python tools/mail-execution/check.py --model SendRetry --model RetryWorkerJoin --model RetryTurns --model RetryStopJoin`.
Run the [harness checks](../tools/mail-execution/README.md#run-the-checks) too. Several deliberate faults
violate the same invariant. Check the owner and release count in the resulting trace.
On the Java side, `MailSendInitialHandoffTest`, `MailSendStartupHandoffTest`, `MailSendPeerStartupTest`
and `MailSendReportFirstTest` distinguish physical pickup, logical ownership and reporting.
`MailSendRetryHandoffTest` holds a worker before and after the task read on a disputed retry.
For daemon changes run `python -B tools/mail-execution/check.py --model DaemonAdmission --model DaemonMailerRegistry --model DaemonShutdown`
and check the [real processes and their owners](DEVELOPMENT.md#exercising-cli-process-modes).
For changes to Email’s serialized identity, include `EmailSerializationIdentityTest`,
`EmailSerializationSnapshotTest`, `EmailSerializationStreamTest`, `EmailSerializationFieldCoverageTest`
and `EmailSerializationTest`. Run against matching core and main modules.

For [failover and retained connections](../tools/mail-execution/README.md#failure-evidence-and-retained-ownership), the manifest includes `LeaseHealthTest`, `IncidentTest`, `RecheckVisitTest` and `BatchSwitchTest`. Pair them with `ConnectionFailoverTest`, `ConnectionRecoveryOwnershipTest` and `DestinationConnectionObserverTest` for public routing, overlapping observations and reporting. `FailoverDirectClasspathTest` repeats the socket contracts in child JVMs without pool artifacts.

For a change that spans owners, start with the [joined schedules](../tools/mail-execution/README.md#when-owners-share-a-decision). `RetryWorkerJoinTest` covers worker loss during a retry, `SelectorRecoveryJoinTest` covers the last wake-up after listener retirement and `BatchRetryJoinTest` covers participant shutdown during a retained retry. The manifest also covers opening a place between two listener visits (`DispatchAdmissionJoinTest`), stopping a retry while reporting waits (`RetryStopJoinTest`) and preserving the send when optional reporting fails (`HistoryDecisionTest` and `TerminalPublicationTest`). To check the first three models, run `python tools/mail-execution/check.py --model RetryWorkerJoin --model SelectorRecoveryJoin --model BatchRetryJoin`.

For pooled sends that share a sending limit, run `python tools/mail-execution/check.py --model RatePoolJoin --model PoolTime --model RetainedPoolJoin --model RetryPoolJoin --model ClaimSetup`.
Pair the named replays with `PooledRateOrderTest`, `PoolWaitDeadlineTest`, `RetainedRoutePolicyTest`, `PoolCapacityWatchTest`,
`RetiredRouteMembershipTest` and `ZeroWaitPoolContractTest`. They cover a suspended sender, an actual deadline,
lost openings, departing peers, repeated clusters and immediate setup. `PoolRateTimingTest` separates a delayed
worker from the rate wait on a real reservation. `MailSendTelemetryDiagnosticsTest` checks the same measurements
and failure attribution for the logical span. The
[handoff checks](../tools/mail-execution/README.md#when-a-rate-limited-sender-misses-its-connection) explain the failing controls.

When changing how a reservation transfers to a send, include `MailSendQueueTest`. Its close-during-handler-setup case checks that a handle cannot return the place once the send owns it. A second reservation and a stale close make that transfer visible from the public API. If a callback is already running, wait for `closeAsync()` before checking that its unused place returned. Closing a listener starts retirement while the entered callback continues.

When changing shutdown, worker sharing or the lifetime of a delegated retry, run `python tools/mail-execution/check.py --model ExecutionDependencies --model SharedClose` and include `ExecutionDependenciesTest`, `SharedCloseTest`, `BorrowedExecutorCloseTest`, `MailSendRetrySchedulingTest`, `RetryEntryScopeTest` and `MailSendQueueTest` in the Java selection. The [dependency guide](../tools/mail-execution/README.md#who-can-end-a-wait) explains the replays and deliberately blocking controls. Use the same report command as in the replay run above to check the actual dependencies.

When changing shutdown entry or Session snapshots, run
`python tools/mail-execution/check.py --model MailerShutdown --model BatchCleanupLaunch`.
Include `MailerShutdownContractTest`, `BatchShutdownContractTest`, `MailerRehearsalConcurrencyTest`,
`MailerRehearsalLifetimeTest` and `MailerSessionOwnershipTest`. Keep the monitor-cycle cases in their
bounded JVMs. Check launch, live copies and Session retirement separately, including a failed worker
start and calls made from inside property access.

When changing [route inspection](../tools/mail-execution/README.md#connection-diagnostics), run
`python tools/mail-execution/check.py --model ProbeCapture --model ProbeStartup --model ProbeSetup --model ProbeHandoff --model PoolRegistration --model PooledDiagnostic` and include
`ProbeCaptureReplayTest`, `ProbeSessionTest`, `ProbeStartupTest`, `ProbeHandoffTest`, `DeliveryRouteInspectionTest`, `SmtpConnectionProbeTest`, `MailerConnectionTestLifecycleTest` and
`RetryEntryScopeTest` in the Java selection. Hold the diagnostic lock and lifecycle monitor separately. Interrupt
the caller or close a path owner during each wait. Also close an intermediate Mailer after the last relay
admits the exchange and require a successful answer. Repeat interruption during the last recipient reply,
reset, close and each scope return. Use different Mailers for the two returns. An interrupt at the last
destination's return fails that check. At the initiating Mailer's return, every route can have succeeded
while the aggregate reports interruption. For the complete wait check use
the full replay selection above and `wait_contracts.py --report`. It also runs the JDK's `javap` on the
[reviewed admission methods](../tools/mail-execution/README.md#reviewing-java-waits) after the build.

For managed setup, include `ProbeInterruptionContractTest`, `ProbeFactoryInterruptionTest`,
`SmtpSocketFactoryFallbackCharacterizationTest` and the Angus module's `ProbeSocketHandoffTest`,
`AngusSslSocketFactoryTest` and `AngusProbeTlsObserverTest`. Count physical connections at A,
the first command and any visit to B separately. Compare the interrupted case with an ordinary
failure using identical fallback settings. Run `ExecutionScenarioTest` when changing the Java
driver. It checks that swapping the wait still fails when the reports look alike.

For a probe that uses a proxy, include `ProbeProxyInterruptionTest` and the authenticated SOCKS
module's `SocksSocketProviderTest`. Interrupt during each pending reply. Count actual requests at
the proxy before checking whether A or B saw any SMTP work. Retain the ordinary send, pending
setup and established abort cases in the [SOCKS guide](concurrency/14-authenticated-socks-bridge.md).
For a malformed reply, login or TLS stop, run `ProbeReplyBoundaryTest`. Pair a local stop with a real
refusal and a close that consumes the signal. Exercise the second destination's own return separately
from the initiating return. Check peer closure and actual socket state before fixture disposal.

For private route setup, run the [three focused models](../tools/mail-execution/README.md)
`RouteActivation`, `CoreDemand` and `PinRoute` with the current replay and boundary selections.
Include `SessionApplicationContractTest` and `BatchSupportTest` for preparation and rollback.
Constructor changes also affect `MailerImplTest`, `MailerLifecycleTest`, `ReusedSessionOAuth2ProviderTest`
and `SessionConstructionContractTest`. Use `ProbeSettingsDecorationTest` for changes made during
adapter setup. Pair it with `ProbeSessionTest` and try both matching and crossed class selectors
for SMTP and SMTPS. Check which fixture saw a connection and which endpoint the report names.
For provider changes exercise both kinds of probe with pins on and off, a faithful copy and a
changed copy, and the third-party consumer on the classpath and module path.
For source resolution, add `SpringEnvironmentConfigSourceTest`, `SimpleJavaMailSpringTlsConfigurationTest`,
`SimpleJavaMailPlainSpringRuntimeIsolationTest`, `CliTlsConfigurationTest` and `CliHelpOptionValuesTest`.

The harness tests use the pinned TLC parser to check effective profiles. They need a JDK on
the path. Listing Java suites and running ordinary JUnit replays do not invoke that parser.

For checks inside a pooled operation, run `PooledDiagnosticTest`, `PooledDiagnosticReplayTest` and
`AcquiredConnectionObservationTest`. With one connection, reproduce a health check waiting for its
own connection and a probe queued behind a health check that needs it. In both cases require refusal
before waiting, a successful send on the original connection and a later check on the same thread.
Check both orders of returning overlapping leases, including a failed return. Keep the spare-capacity,
dedicated-connection and independent-worker cases as controls.
Repeat the competing check before handoff with one place and with two. The second case
must exercise allocator contention while a spare place exists. Run `PoolCallbackCloseTest`
for foreground and background callbacks, including disposal.

Exercise both orders of executor rejection and pickup. Interrupt the probe before a token request,
while the supplier waits, and as it returns a token. Check both the next connection and the next route.
Use `DeliveryRouteInspectionTest` for an invalid draft followed by a provider lookup that clears the flag.
Exercise successful callbacks too. Let the following call consume the flag, then check
both relays for actual connection attempts. The uninterrupted controls must reach both.
Use `ProbeSessionTest` for direct, locked and inherited settings, setup on the provider's
private Session and delivery options read after connection. `ProbeSettingsTest` checks
the settings copy, scheduler and socket factory callbacks, including a failed nested copy.
Check actual credential requests, MAIL and RCPT commands and preserve the earlier relay's
answer. Hold an earlier stage when closing a cluster member before its turn.
`ProbeCaptureReplayTest` and the offline cases in `ProbeSessionTest` check both monitor
owners in child JVMs. See [how to challenge a promise](../tools/mail-execution/README.md#challenge-a-promise)
for the ordinary profile and the separate wrong-decision checks.
For authenticated probes, check the two credential lookups separately. The second can clear
an interruption from the first. Count calls to both suppliers independently of socket activity.
Use `ProbeInterruptionContractTest` for actual peer activity and interruption consumed during setup or cleanup.
Compare the first relay's commands with a healthy conversation. Check the AUTH command and the response
to a challenge separately. Check a broken exact From header with and without an explicit return address.
Use `MailerPickupContractTest`, `BatchPickupContractTest` and `PickupControlContractTest` for the
[shared Java handoff checks](../tools/mail-execution/README.md#checking-the-same-promise-across-java-operations).
For CLI changes include `DaemonShutdownRelayTest` with two probes sharing a cached Mailer.

For group resolution, use `GroupDeliveryContractTest`, `MailDeliveryRoutePreviewTest`,
`MailerRehearsalTest`, `OverrideRecipientValidationTest`, `MailQueueFinalizationTest`,
`RecipientDsnSubmissionTest`, `MailerSendingLimitsTest` and the affected recipient builder tests.
Compare intended mailboxes and notification choices with the commands a loopback relay actually received.

For standalone batch lifecycle changes, include `BatchTransportExecutorShutdownTest` and `BatchTransportExecutorAdmissionErrorTest`.
Run `python tools/mail-execution/check.py --model BatchCleanupLaunch` to check launch-time self-waits, a failed start and a successful retry.
For pool worker or provider lifecycle changes, run `python tools/mail-execution/check.py --model PoolCallbackJoin --model PoolRetirement --model PoolRegistration --model LeasePickup --model ExecutionDependencies`.
For the stop checks in `ClaimSetup`, run `ControlledClaimTest` in Generic Object Pool, `ResourcePoolSelectionTest` and
`ControlledClusterClaimTest` in Clustered Object Pool and `SmtpTransportSelectionTest` in SMTP Connection Pool.
Build the selected upstream candidates in that order. Verify the actual pool jars using the classpath check above. When changing upstream, exercise `PoolWorkerLifecycleTest` and
`PoolCallbackFailureTest` in Generic Object Pool, then `PoolThreadFactoryTest`, `RegistrationOwnershipTest`, `DeferredPoolShutdownTest`
and `ResourcePoolsShutdownTest` in Clustered Object Pool. Check `TransportCallbackFailureTest`, `SmtpLeaseCancellationTest` and
`PoolAuthenticationRegistrationTest` in SMTP Connection Pool. The loopback test in `PinnedConnectionAbortTest` follows the next two
sends after an accepted email loses its connection. The command above runs the boundary suites
alongside the replay manifest. `wait_contracts.py --report` checks the fresh Surefire report for each boundary suite.
It requires the [named witnesses](../tools/mail-execution/boundary_evidence.py) and the current dependency
suite, including its replay markers and resolved classpath. Use the same nonblank run ID for both checks.
Passing unrelated tests from a required class cannot stand in for the missing cases.

For listener scheduling, check recurring service and alarm ownership with
`python tools/mail-execution/check.py --model ListenerRotation --model ListenerAlarm --model DispatchAdmissionJoin --model MixedListeners`.
Run `MixedListenerProgressTest`, `MixedListenerReplayTest`, `PublishedPoolRoomTest`, `ListenerContinuityTest`,
`DispatchProgressTest`, `DispatchAdmissionJoinTest`, `SelectorRecoveryJoinTest` and
`PoolCapacityWatchTest` alongside the admission and public send races below.

```powershell
mvn -pl modules/simple-java-mail -am test "-Dtest=MailSendAdmissionTest,CapacityListenerModelTest,CapacityDispatchTest,MailSendQueueTest,MailSubmissionOutcomeTest,PoolRoutingCapacityTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

Check that all six classes ran. The deterministic cases also check all 24 orders of four reservation-ending events and 2,401 four-event demand sequences, including resume. The grant model pairs six outcomes in both orders with five possible follow-ups, giving 180 further schedules. They report the triggering sequence. Run `PoolCapacityWatchTest` and `ConnectionFailoverTest` alongside them for route changes and retained batches.

Run `python tools/mail-execution/check.py` for the separate [TLA+ checks and counterexample controls](../tools/mail-execution/README.md). Check the affected handoffs in Java even when TLC succeeds. Its models describe bounded behavior and assume explicit progress conditions.

Keep the application rules in these JUnit models. For smaller isolated synchronization questions, [Lincheck model checking](https://kotlinlang.org/docs/lincheck-testing-strategies.html) can explore controlled schedules under sequential consistency. For publication and memory-ordering questions, consider a separate [OpenJDK jcstress](https://github.com/openjdk/jcstress) experiment. Neither is required to run the regression suite.

The admission model drives a clock and checks a ledger after each action. The listener model controls callback workers and compares the offers visible to competing outboxes at the end of each round. JUnit names the seed. Repeat the failing class with the same seed list and use the failing step or action trace to isolate the first disagreement. Keep a focused example when a sequence exposes a new failure. Generated schedules complement the [specific races](concurrency/README.md#scope-and-evidence) and cannot establish correctness for all thread interleavings.
