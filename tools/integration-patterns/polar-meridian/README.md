# Polar Meridian: shared enterprise mail service

The existing article Dispatcher, Mailer helper and JDBC limiter compile unchanged. This module supplies their concrete application adapters instead of
forking orchestration into SJM. Two dispatcher processes share PostgreSQL and use separate urgent/failover/bulk SMTP fixtures.

## Start here

[Prepare the case-study sources](../README.md#prepare-the-case-study-sources) before building. The Docker image needs both the Java checkout and its website helpers.

Run from the matching SJM checkout root with Docker's Linux containers. The scenario starts two dispatchers, holds bulk work, then sends urgent work through failover and recovery.

```text
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml up --build -d --wait
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml run --rm scenario
```

## Follow one job

Start at [`PolarMeridianApplication`](src/main/java/PolarMeridianApplication.java): its constructor wires the unchanged Dispatcher to concrete application adapters. Follow a claimed job through [`PolarStorage`](src/main/java/PolarStorage.java) into the original [`PolarMeridianDispatcher`](../../../simplejavamail.org/src/assets/journal/articles/polar-meridian/examples/PolarMeridianDispatcher.java). Return to the application's `preparation` method for composition, rehearsal and protection, then `PolarStorage.recordOutcome` for the result. Keep [`JdbcDispatchLimits`](../../../simplejavamail.org/src/assets/journal/articles/polar-meridian/examples/JdbcDispatchLimits.java) beside that route to see the separate, shared application allowance.

Only Docker with Linux containers/Compose is needed locally. All mail and development identities are synthetic; SMTP fixtures never forward.

`/jobs`, `/attempts`, `/events` and `/limits` on localhost:8787 expose synthetic evidence. Operator mutations use `X-Demo-Operator: local-operator`.
They are not a production management API. Producers select approved workload/scenario values, not SMTP endpoints, secret material or arbitrary SQL.

The scenario demonstrates the routine statement and invoice order, holds a bulk backlog while urgent mail completes, checks that two instances share the same application allowance, drives A→B→A connection
recovery, verifies/decrypts protected mail and compares retained/captured bytes. It then fills both queues with five protected jobs, verifies the submitted copy of a deferred job and injects a visible result-archive failure.

The archive proof's `verification` value describes the selected plain-text body's signature status, alongside independent byte identity and readability.

The dispatcher polls each workload separately. Urgent and routine requests share a Mailer with a failover route. Bulk requests have their own Mailer. Both processes charge the shared JDBC quota by recipient. The Mailers bound local workers, queues and connections.

Follow `reserveBeforePreparing` for a bulk request. Once composition has identified the Mailer, the dispatcher can defer for one second if no place is free. That avoids signing, charging and archiving a message that cannot yet enter the local queue. A granted place stays held through those steps. The other workloads submit normally after preparation.

For every workload, `prepareAndSend` previews all configured routes. They must agree on delivery instructions. The first quota check (`deferIfInsufficient`) can leave a statement in the database before signing. It creates no charge. The final transaction (`tryAcquireOrDefer`) checks the count from the rehearsed envelope again in case the other process spent the allowance while this one was preparing.

On that ordinary path, the dispatcher defers a job when `outcome.getAdmissionRejectionReason() == QUEUE_FULL`. That tells it this attempt never reached SMTP. A similar exception from an application callback might describe a different email.

A job refused after archiving can have more than one archived copy. `markSubmitted` saves the receipt's Message-ID as `submitted_attempt_id` in the same guarded job update. Both the retained bytes and the relay lookup use that attempt. Try `/archive-proof?id=<job-id>` after the observer-write failure scenario. The response still identifies the submitted attempt. If an older demo volume has no submitted attempt ID, run a new protected job. The endpoint returns 404 rather than guessing which copy was sent.
It does not declare every field trusted or settle delivery. For an application-owned approved-document decision, follow the
[protected-partners example](../protected-partners/README.md).

A job can run out of time while waiting for its next turn. Each poll also marks expired `READY` rows for that workload as `EXPIRED`, even when `not_before` is still in the future. If the owner knows an attempt never reached SMTP, it can also expire the job when returning it. Reusing the request ID keeps the original row. A stale `CLAIMED` job stays protected for investigation because SMTP may already have accepted it.

## Follow the statement and the two invoices

Look for `"routineRecipientCharges": [1, 1, 2, 1]`. In `/limits`, filter on `ROUTINE` and read the `request_id` suffixes in order. The seed message costs one place. The first invoice takes the last daily place because the statement needs two recipients. Once both places are available, the statement goes through before the later invoice. The scenario pauses the short window and increases the test budget to demonstrate this without waiting a day.

Compare [the allowance check](../../../simplejavamail.org/src/assets/journal/articles/polar-meridian/examples/JdbcDispatchLimits.java) with [the outbox claim](src/main/java/PolarStorage.java). The older job keeps its turn across processes while deferred and for up to thirty seconds during re-preparation. Only jobs that fit the remaining daily budget and the configured per-second ceiling have priority. If preparation stalls, another invoice may pass after thirty seconds. The original owner keeps the claim. An unresolved job must never be resubmitted just because its priority elapsed.

## Restart one instance while the other is sending

When a dispatcher records acceptance, PostgreSQL locks the job and then checks its reference to the archived attempt. A second dispatcher needs both tables during startup. `PolarStorage.initializeSchema` locks jobs first. Otherwise, startup could have the attempts table locked while waiting for the job update, and the update would be waiting for that very table.

Stopping the HTTP server closes connections, but a handler may still be saving a job. The shutdown hook waits for those handlers, stops polling, drains the Mailers and waits for result writes before it closes the database.

To check startup, settlement, expiry and quota ordering, run [PolarStoragePostgresIT](src/test/java/PolarStoragePostgresIT.java) from the checkout root with JDK 21, Maven and the matching SJM artifacts installed locally. Use a fresh PostgreSQL container with a temporary data directory. The test owns its tables and waits for PostgreSQL to confirm the competing lock request. For example, in PowerShell with port 55432 free, run

```powershell
$fixture = docker run --rm -d --tmpfs /var/lib/postgresql/data:rw -p 127.0.0.1:55432:5432 -e POSTGRES_DB=patterns -e POSTGRES_USER=patterns -e POSTGRES_PASSWORD=local-demo-only postgres:16.11-alpine@sha256:4327b9fd295502f326f44153a1045a7170ddbfffed1c3829798328556cfd09e2
if ($LASTEXITCODE -ne 0) { throw "Could not start the test database" }
$previousUrl = $env:DATABASE_URL
try {
    $env:DATABASE_URL = 'jdbc:postgresql://127.0.0.1:55432/patterns'
    $deadline = (Get-Date).AddSeconds(30)
    while ($true) {
        docker exec $fixture pg_isready -h 127.0.0.1 -U patterns -d patterns
        if ($LASTEXITCODE -eq 0) { break }
        if ((Get-Date) -ge $deadline) { throw "Database did not become ready" }
        Start-Sleep -Seconds 1
    }
    $version = ([xml](Get-Content -Raw -LiteralPath pom.xml)).project.version
    mvn -f tools/integration-patterns/pom.xml -pl polar-meridian -am "-Dsjm.version=$version" -Dtest=PolarStoragePostgresIT "-Dsurefire.failIfNoSpecifiedTests=false" clean test
    if ($LASTEXITCODE -ne 0) { throw "Database check failed" }
    $report = 'tools/integration-patterns/polar-meridian/target/surefire-reports/TEST-PolarStoragePostgresIT.xml'
    $run = ([xml](Get-Content -Raw -LiteralPath $report)).testsuite
    if ([int]$run.tests -le [int]$run.skipped) { throw "No database tests ran" }
} finally {
    $env:DATABASE_URL = $previousUrl
    docker stop $fixture
}
```

## Try the evidence boundary

Each instance has four workers and a queue for 128 storage tasks. The observer’s archive update and the dispatcher’s job update compete for those same places. A full queue can leave a claim unsettled even when SMTP succeeded. The dispatcher records the receipt and failure together from `getOutcome()`. A missing diagnostic cannot hide an acceptance. A failure generating the observation ID leaves the claim on hold with the startup error.

Inspect `/jobs`, `/attempts` and `/events` after the scenario. Protected urgent and bulk jobs should both have matching archived and captured bytes. The dispatcher updates each job from its own `MailSubmission.getOutcome()`, even if the archive observer failed. For the two held jobs ending in `_observer_partial` and `_observer_unknown`, match `held_attempt_id` to the `RESULT_WRITE_FAILED` event. Compare `submission`, `accepted` and `failure_type` on each job. Only the partial submission has a confirmed recipient. Neither request earns an automatic resend.

Both workers use the same Java build. `PolarStorage.insertAttempt` encrypts the serialized delivery envelope for each attempt. The `envelope` column displayed by `/attempts` lists the synthetic addresses for inspection. Only the encrypted snapshot retains every delivery instruction. Keep the equivalent addresses private in a real deployment. For retention across incompatible Java versions, store the envelope fields in a schema you control.

If the result executor rejects a job update, look for the attempt ID in the application log. The dispatcher leaves the claim and charge intact. Even the normal incident recorder uses SQL, so the sending thread skips it. Reconcile unfinished claims against the archive and relay before considering another send.

Application quota rows are separate from SJM factory-local limits. Jobs have fresh claim tokens; updates match owner and token. Unfinished claims remain
unavailable for blind replay, including if their process disappears. This is conservative reconciliation, not exactly-once SMTP or automatic recovery.
Bulk/routine/urgent allocations are fictional, not provider defaults. Do not infer the story's throughput from this small example.

Archived EML is AES-GCM encrypted in PostgreSQL with a PUBLIC development key; S/MIME uses the generated synthetic partner identity. Replace key management,
trust, access/audit/retention and reconciliation before considering production use. Metadata-only jobs do not retain an EML body.

At shutdown, `drainInOrder` stops before closing a resource that an unfinished stage could still use. Wait for the HTTP handlers, finish the polls, close the primary before its failover Mailer, drain the result workers and only then close storage. Investigate an interruption or timeout before retrying cleanup.

## Optional OpenTelemetry

Add `-f tools/integration-patterns/polar-meridian/observability.yaml` to every command above. The application owns its SDK and exports to the local Collector.
`docker compose ... logs collector` shows traces; `http://localhost:8789/metrics` exposes aggregate metrics. IDs/recipients are not metric dimensions.
Keep that additional file on cleanup so its container is removed too.

Start the optional stack from a fresh ordinary run:

```text
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml down --volumes --remove-orphans
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml -f tools/integration-patterns/polar-meridian/observability.yaml up --build -d --wait
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml -f tools/integration-patterns/polar-meridian/observability.yaml run --rm scenario
```

Use the same two files with `logs collector` to read traces, and with `down --volumes --remove-orphans` to clean up that variation.

For the ordinary stack, cleanup is:

```text
docker compose -f tools/integration-patterns/polar-meridian/compose.yaml down --volumes --remove-orphans
```

Run the complete allowance/failover experiment against a fresh stack. Its synthetic quotas are deliberately small and persist until you remove the project's volumes.
