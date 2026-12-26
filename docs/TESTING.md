# Selecting verification

Choose tests for the behavior and boundary affected by a change. The table is a starting point, not an automatic selector; inspect the affected code, tests, and build when choosing a narrower or broader scope.

Use one local JDK, normally JDK 17. Full-project verification and checks across JDK versions and operating systems belong to the pipeline. Do not repeat the full suite locally on JDK 11, 17 and 21. An actual version-specific failure can justify a focused reproduction on that version.

When switching JDKs, rebuild the affected reactor dependencies with the selected compiler. Changing `JAVA_HOME` alone can leave cached classes from the previous JDK; coverage comparisons also require matching production class files.

| Change | Default development checks |
| --- | --- |
| Investigation or documentation | Relevant inspection or documentation checks. Run Java tests when tested or packaged content is affected. |
| Localized behavior fix | Run a focused baseline, the regression and neighboring controls, and the nearest integration boundary. |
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

Maven runs the Java replays as JUnit tests. The [model checks](../tools/mail-execution/README.md#run-the-checks) and [scenario comparison](../tools/mail-execution/README.md#verify-or-propose-scenarios) run separately. Ordinary pushes to `codex/10.0.0` do not run the [mail execution workflow](../.github/workflows/mail-execution.yml).

Run the [trace-driven reference harness](../tools/mail-execution/README.md#replay-a-scenario-in-java) against the current reactor. It reads reviewed Java test resources. Use PowerShell 7 to list all registered suites and run the report check immediately after that selection. The run ID prevents a leftover XML report from masking a skipped suite. The check identifies each scenario even when Surefire reports only parameter indices.

```powershell
$boundaries = 'BatchTransportExecutorShutdownTest,PoolCallbackCloseTest,SimpleBatchTransportSetupCleanupTest,MailSendProgressDispatcherTest,MailSendProgressSmtpTest,LifecycleDelegatingTransportImplTest,PinnedConnectionAbortTest,AcquiredConnectionObservationTest,OAuth2AccessTokenProviderTest,FailoverProviderContractTest,RetryProviderBoundaryContractTest,MailTransportAdapterResolverTest,PoolAllowanceProgressTest,RetainedPoolProgressTest,BatchTransportSelectionTest,MailSendRateLimiterTest,RetiredRouteMembershipTest,PoolCapacityWatchTest,RetainedRoutePolicyTest,PooledRateOrderTest,PoolWaitDeadlineTest,ZeroWaitPoolContractTest,ClaimObservationOwnershipTest,PoolRateTimingTest,MailSendTelemetryDiagnosticsTest,CapacityDispatchTest,DispatchProgressTest,CapacityListenerModelTest,ListenerProgressTest,MixedListenerProgressTest,PublishedPoolRoomTest'
$tests = (./tools/mail-execution/check-replays.ps1 -ListTests) + ',' + $boundaries
$run = [guid]::NewGuid().ToString()
mvn -pl modules/simple-java-mail -am test "-Dtest=$tests" "-Dexecution.replayRun=$run" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dlicense.skip=true"
if ($LASTEXITCODE -eq 0) { ./tools/mail-execution/check-replays.ps1 -RunId $run }
```

For one scenario use the `suite` and `id` from its JSON fixture, for example `-Dtest=WorkerReleaseTest` with `-Dexecution.scenario=worker-inline`. The report check requires the entire replay selection. For model or fixture changes, run `python tools/mail-execution/check.py --verify-scenarios` separately. See [the fixture review procedure](../tools/mail-execution/README.md#verify-or-propose-scenarios). A green replay alone cannot detect an omitted legal alternative.

Choose neighboring Java tests from the [domain guide](../tools/mail-execution/README.md#which-caller-owns-the-next-decision). `BufferedWorkerStartupTest`, `DispatchProgressTest`, `RetryEntryScopeTest` and `ClusterProgressTest` exercise physical worker, subscription, nested shutdown and cluster behavior outside the named replays. Add them to the Maven selection when changing those boundaries.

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

When changing shutdown, worker sharing or the lifetime of a delegated retry, run `python tools/mail-execution/check.py --model ExecutionDependencies --model SharedClose` and include `ExecutionDependenciesTest`, `SharedCloseTest`, `BorrowedExecutorCloseTest`, `MailSendRetrySchedulingTest`, `RetryEntryScopeTest` and `MailSendQueueTest` in the Java selection. The [dependency guide](../tools/mail-execution/README.md#who-can-end-a-wait) explains the replays and deliberately blocking controls. Check the actual Java dependencies after the replay run above.

```powershell
python tools/mail-execution/wait_contracts.py --report modules/simple-java-mail/target/surefire-reports/TEST-org.simplejavamail.mailer.internal.ExecutionDependenciesTest.xml --run-id $run
```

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
