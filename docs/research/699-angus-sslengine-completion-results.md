# SSLEngine SMTP PIPELINING verification

This report records checks for the accepted SSLEngine implementation. [#699 status note](../plans/699-angus-pipelining-prototype.md) · [Angus PR #220](https://github.com/eclipse-ee4j/angus-mail/pull/220)
Results below belong to their listed source revisions.
Use the configured Maven local repository and JDK 17 for focused local checks. [SJM verification guidance](../TESTING.md)

## Angus checks at the pending PR head

On 5 December 2026, the focused JDK 17 run at `c6e639bb93f76737ca76eb6d92002a21e208d1e0` passed all 40 tests across eight classes.
It checked envelope grouping, TLS sending, socket fallback and cleanup, and the SMTP and IMAP authentication changes.
The same revision passed upstream CI on JDK 11, 17 and 21. [Angus CI run](https://github.com/eclipse-ee4j/angus-mail/actions/runs/47457240440)

From the Angus root at that revision, use the matching reactor to package the source JARs before their combined-provider tests read them.

```powershell
$angusMavenArgs = @(
    '-B', '-pl', 'providers/angus-mail', '-am', '-Poss-release,staging,build-only',
    '-Dgpg.skip=true', '-Denforcer.skip', '-Dsurefire.failIfNoSpecifiedTests=false'
)
$angusFocusedTests = @(
    'SMTPPipeliningTest', 'SMTPPipeliningTlsTest', 'NioSocketFetcherTest', 'SocketFetcherIdentityCleanupTest',
    'SMTPAuthDebugTest', 'SMTPSaslLoginTest', 'IMAPAuthDebugTest', 'IMAPSaslLoginTest'
) -join ','
mvn @angusMavenArgs "-Dtest=$angusFocusedTests" clean package
```

Confirm that all eight classes ran in `providers/angus-mail/target/surefire-reports`.
The upstream instructions cover the broader transport contract, optional Conscrypt tests and STARTTLS checks. [Angus test README at this revision](https://github.com/eclipse-ee4j/angus-mail/blob/c6e639bb93f76737ca76eb6d92002a21e208d1e0/providers/angus-mail/src/test/resources/org/eclipse/angus/mail/smtp/README.md)

## TLS pressure and fragmentation

At `c9fb65b2d87bd18eadca94ffb4154891d83e212c`, the JDK 17 actual-transport matrix passed all 24 cases on retry.
The first matrix run failed one fragmented STARTTLS case. The targeted fragmentation retry passed both cases.
The same revision passed three valid-command pressure cases per PIPELINING setting across plain SMTP, STARTTLS and implicit TLS.

Reuse the Maven arguments above from the Angus root at the pressure-test revision.

```powershell
mvn @angusMavenArgs '-Dtest=SMTPSSLEngineTest' '-Dangus.sslengine.prototype=true' `
    '-Dangus.sslengine.modes=transport,sequential' clean package
mvn @angusMavenArgs '-Dtest=SMTPSSLEngineTest#testExchange*chunk37*' `
    '-Dangus.sslengine.prototype=true' '-Dangus.sslengine.modes=transport' clean package
$angusPressureTests = 'SMTPPipeliningTlsTest#testPlainValidCommandPressure+testStartTlsValidCommandPressure+testImplicitTlsValidCommandPressure'
mvn @angusMavenArgs "-Dtest=$angusPressureTests" '-Dangus.pipelining.tls.pressure=true' `
    '-Dangus.pipelining.tls.enabled=true' clean package
```

Save each run's reports before the next `clean`. Repeat the pressure command with `-Dangus.pipelining.tls.enabled=false`.

## Platform and repeated-send checks

The 13 November 2026 platform runs used Angus `beeece8ab8ed97d101964dc397dcce3eb44de95a`.
The Linux checks on JDK 11, 17 and 21 each reported 1,319 cases with zero failures or errors and 7, 11 and 11 skips, respectively.
The focused Windows checks on the same JDKs each reported 298 cases with the same skip counts and no failures.
Android API 24, 33 and 36 each passed 14 cases. API 24 used an explicit hostname verifier. The two API 19 checks covered plain SMTP.

Each PIPELINING setting delivered 740 messages over 50 connections using the actual Angus transport.
The workload combined a scripted TLS peer with Postfix and Exim over STARTTLS and implicit TLS.
Engine creation counts verified the enabled MTA path. The delivery checks verified content and metadata for all 2,800 MTA recipient deliveries across both settings.

The published isolation update describes the Linux and Android checks and the implementation they exercised. [Angus PR update](https://github.com/eclipse-ee4j/angus-mail/pull/220#issuecomment-6894386087)

## SJM downstream verification

The 14 November 2026 full Windows JDK 17 runs used SJM integration commit `126994a56a82edc84cae2434dba5db25d4234745` and Angus commit `e1fa8ff5685a5087a95c883509ba07d4e1c1d431`.
Both PIPELINING settings reported 9,060 cases each, with 9,056 passes, four identical skips and zero failures or errors.
Both passed the library and full-reactor configuration gates. Their case inventories, outcomes and external dependency JARs matched.

Both runs used `clean verify -Ppublish-cli,parallel-cli-tests` with the same instrumented Angus artifact.
The test harness aligned the default in Angus `SMTPTransport` and SJM `AngusSocketFactory` through `ANGUS_SUITE_PIPELINING`.
A direct factory probe verified socket selection and the precedence of explicit settings.
For a new local provider installation, use a distinct Maven version for each candidate and the configured local repository.

The initial enabled attempt left the SJM factory default disabled. The accepted enabled run used the corrected harness.
The accepted enabled run recorded 1,107 NIO connections. The gated SMTP tests separately proved command grouping.
