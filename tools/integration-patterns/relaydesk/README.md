# RelayDesk: customer-owned mail routes

Follow two customer routes through a real database and local SMTP servers. The application uses the case study’s
`RelayDeskMailExamples.java` for Mailer construction, dispatch, result recording and authenticated probes.

## Start here

[Prepare the case-study sources](../README.md#prepare-the-case-study-sources) before building. The Docker image needs both the Java checkout and its website helpers.

From the matching SJM checkout root, use Docker with Linux containers. Start with the scenario: it makes one customer wait while the other finishes, then exercises credential replacement.

```text
docker compose -f tools/integration-patterns/relaydesk/compose.yaml up --build -d --wait
docker compose -f tools/integration-patterns/relaydesk/compose.yaml run --rm scenario
```

## Follow one job

Start in [`RelayDeskApplication.enqueue`](src/main/java/RelayDeskApplication.java). A committed job wakes its tenant’s registration.
Each route uses `onAdmissionGrantedWhenPoolHasRoom`. When the customer's SMTP pool has room, the Mailer saves one place
on its executor and rechecks the pool before calling the dispatcher. Follow `TenantRoute.dispatchNext`
into [`RelayDeskMailExamples.dispatchNextReply`](../../../simplejavamail.org/src/assets/journal/articles/relaydesk/examples/RelayDeskMailExamples.java).
Only now does the application claim a row, assign a Message-ID and record the route revision. The preparer builds the reply,
`grant.sendMail(...)` submits it and `send.getOutcome()` supplies the result for that job. If the route is empty, the Mailer
takes the unused place back. Other senders can use the SMTP connections throughout preparation.

Look at `recordOutcome`. A storage worker updates the original job, tenant and Message-ID. If the executor refuses a write,
the application logs the attempt’s Message-ID and failure type and leaves it in `SENDING` for reconciliation. If the write itself fails,
the guarded hold keeps the original SMTP status and accepted recipient when available. The observer executor handles optional
timings separately, so a dropped sample leaves the job update intact. A reply becomes `SUBMITTED` when `outcome.isSuccessfulAndFullyAccepted()` confirms a clean send and acceptance for all recipients. Check the saved
`submission` on a `HELD` job before considering another attempt, particularly after cleanup fails.

The application, PostgreSQL and two STARTTLS/authenticated fixtures need no host JDK/Maven or real account. Reserve Docker memory as described in the
shared workbench README. Synthetic credentials/certificates are public demo material, never production identities. Fixtures have no forwarding code.

`/jobs` uses `X-Demo-Tenant-Token: tenant-a-local` or `tenant-b-local`; requesting another tenant returns 403. `POST /jobs?id=job1` queues an application job.
If the database committed the insert but the acknowledgement never arrived, repeat that same ID. An existing `READY` row wakes its own tenant's route. Later states stay untouched.
After a database outage, reconcile unfinished attempts. Use `POST /wake` with that tenant's token once the outbox can be read again. It asks the current registration to check for work. A paused route still needs an approved replacement.

`/routes` needs `X-Demo-Operator: local-operator`. Route replacement retires only the affected tenant's Mailer and probes its replacement before resuming.
These inspectable local tokens are not production authentication or an SSRF defense. Only the preconfigured fixture hosts are eligible.

Inspect A's evidence without installing a host HTTP client:

```text
docker compose -f tools/integration-patterns/relaydesk/compose.yaml exec app curl --silent -H "X-Demo-Tenant-Token: tenant-a-local" http://localhost:8080/jobs
```

The scenario holds A at DATA permission while B completes. A second reply stays in PostgreSQL with no attempt ID, even though A has a spare waiting slot.
When the connection returns, the dispatcher takes that reply and submits it once. The scenario also rejects cross-tenant access, repeats input, changes A's credential revision, and verifies
partial/unknown submission is held. It matches a report only to the same tenant, attempt and accepted mailbox. It also pauses A after an unsuccessful credential check while B still
progresses, then resumes A after a valid replacement. PostgreSQL is the durable backlog; SJM's small bounded queue and local pacing are not fleet-wide allowance.

## Follow a password change

The operator can read `/routes` while a send is draining. Each tenant publishes a single immutable `RouteStatus`, so the revision, pause flag and retirement count describe the same point in the change. The old revision stays paused through cleanup. The replacement becomes active after its registration resumes.

RelayDesk saves the pause in `rd_routes` before retiring credentials. `claimNextReadyJob` locks that route row and
checks the pause and the handler's approved revision in the transaction that claims the reply. If the pause wins,
even an older callback leaves the reply in `READY`. If the claim wins, the transaction releases the lock before preparation.
`TenantRoute.retire` stops new callbacks and waits for active handlers with `closeAsync()`.
The old Mailer then drains admitted sends. The replacement previews the approved sample locally before login.
If its return address or delivery list changed, the route stays paused. Once the authenticated recipient probe
also confirms the approved addresses,
RelayDesk records a new revision, uses `registerPaused()`, publishes the registration and calls `resume()`. The first check
includes replies saved during replacement. At shutdown the application drains storage workers before closing PostgreSQL.

The scenario prints the operator response when the relay refuses the warehouse copy. Look for
`Recipient #2: PERMANENTLY_REJECTED 550 5.7.1` and `Route paused.` The next attempt uses a wrong password
and reports a failed login instead. Only the operator can request a replacement. The response omits addresses,
credentials and the relay's free text. Other exceptions keep the generic HTTP error.

Startup and shutdown take turns. If shutdown wins first, startup cannot reopen a retired route. If the second route fails to start, RelayDesk drains the first one and closes storage before returning the startup error.

## Try the isolation boundary

Check `refusedRecipientBlockedActivation` in the scenario result. The sample login succeeds and the first recipient passes, but the relay refuses the warehouse. `checkRoute` keeps A paused. The scenario verifies that this check never started an upload. Only the local fixtures see these sample addresses.

Look for `independentTenantProgress` and `waitingReplyStayedInDatabase` when A stalls and B keeps sending. Then check `inFlightReplyDrained` and `oldRouteRetired`. While the relay holds the `_active` reply at DATA, another HTTP request changes A’s password. The scenario waits for the route to pause before enqueueing `_during`. Releasing DATA lets the first reply finish on the old revision. The next one uses the replacement. The scenario checks both revisions, the retirement count and a single SMTP copy of each reply.

Inspect A's `/jobs` with the command above. A subsequent failed password replacement leaves that customer's work waiting while B's job reaches `SUBMITTED`. The next approved registration picks up A's pending jobs under the new revision. Uncertain results stay on hold. Use a fresh stack when rerunning the complete credential-rotation experiment.

Each tenant serializes its own credential changes. A task still waiting to start when the registration closes skips the handler,
so it cannot claim a job for an old revision. The demo has a fixed registry and one dispatch process.
An observation ID failure or a failed database write triggers a hold only while that same attempt is still `SENDING`. A lost
commit acknowledgement can hide a successful update. If the database cannot save the hold either, the process reports the job ID
and startup moves interrupted rows into `HELD_AFTER_RESTART`. Reconcile them against the relay. Production services also need
a policy for retiring idle routes and coordinating quotas across instances.

## Restart after changing a password

After the ordinary scenario, keep the same stack running. The first command makes B’s replacement fail and queues a reply.
Restart only the application so PostgreSQL and A’s changed SMTP password stay in place.

```text
docker compose -f tools/integration-patterns/relaydesk/compose.yaml run --rm scenario prepare-restart
docker compose -f tools/integration-patterns/relaydesk/compose.yaml restart app
docker compose -f tools/integration-patterns/relaydesk/compose.yaml run --rm scenario restart
```

The database stores each route’s revision and pause flag. Only the original unpaused revision can use the built-in fixture
password. B stays paused after its failed replacement. A had a successful replacement, but the demo keeps the password only
in memory, so A also needs fresh approval. Both replies must remain `READY` until the scenario supplies the credentials again.
Check for `restartRequiresApproval` and `revisionPreserved`. A volume from an earlier demo with jobs and no saved route
also requires approval for that tenant.

## Clean up

```text
docker compose -f tools/integration-patterns/relaydesk/compose.yaml down --volumes --remove-orphans
```

This removes only the example's synthetic data. See [the shared notes](../README.md) for ports, resources and development certificate renewal.
