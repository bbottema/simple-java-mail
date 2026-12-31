import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.integration.MailJobPreparer;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.examples.support.ExampleHttp;
import org.simplejavamail.examples.support.SqlStore;
import org.simplejavamail.examples.support.ResourceCleanup;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Give each customer an independently operated mail route while keeping unsent jobs in PostgreSQL.
 * Follow {@link TenantRoute#dispatchNext(int, AdmissionGrant)} for one job and {@link TenantRoute#replace(String)} for a credential change.
 * The local tokens and approved hosts are only demonstration security.
 */
public final class RelayDeskApplication implements AutoCloseable {
    private final SqlStore database = new SqlStore();
    private final ExampleHttp http;
    private final ThreadPoolExecutor observers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.AbortPolicy());
    // A dropped timing sample must never decide whether a ticket update gets a worker.
    private final ThreadPoolExecutor storageWorkers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.AbortPolicy());
    private final Map<String, TenantRoute> routes =
            Map.of("a", new TenantRoute("a", "smtp-a"), "b", new TenantRoute("b", "smtp-b"));
    private boolean started;
    private boolean closed;

    public RelayDeskApplication() throws IOException {
        try {
            http = new ExampleHttp();
        } catch (IOException | RuntimeException | Error failure) {
            ResourceCleanup.afterFailure(failure, database);
            throw failure;
        }
    }

    public static void main(String[] args) throws Exception {
        RelayDeskApplication application = new RelayDeskApplication();
        Runtime.getRuntime().addShutdownHook(new Thread(application::close));
        application.start();
    }

    // The shutdown hook may run as soon as it is installed. It must see either no routes or
    // the whole startup result. Neither the dispatchers nor the database workers need this lock.
    synchronized void start() {
        if (closed || started) {
            throw new IllegalStateException("Start RelayDesk once, before closing it.");
        }
        started = true;
        try {
            initializeStorage();
            registerEndpoints();
            for (TenantRoute route : routes.values()) {
                route.start();
            }
            http.start();
        } catch (RuntimeException | Error failure) {
            ResourceCleanup.afterFailure(failure, this);
            throw failure;
        }
    }

    private void initializeStorage() {
        database.update("CREATE TABLE IF NOT EXISTS rd_jobs (id TEXT PRIMARY KEY, tenant TEXT NOT NULL, scenario TEXT NOT NULL, "
                + "state TEXT NOT NULL DEFAULT 'READY', revision INTEGER, message_id TEXT, submission TEXT, observation_id TEXT, "
                + "created_at TIMESTAMPTZ DEFAULT clock_timestamp())");
        database.update("ALTER TABLE rd_jobs ADD COLUMN IF NOT EXISTS accepted TEXT");
        database.update("CREATE TABLE IF NOT EXISTS rd_routes (tenant TEXT PRIMARY KEY, revision INTEGER NOT NULL, paused BOOLEAN NOT NULL)");
        // Restart does not prove an in-flight message was unsent. One process owns this demo registry.
        database.update("UPDATE rd_jobs SET state='HELD_AFTER_RESTART' WHERE state='SENDING'");
    }

    record RouteState(int revision, boolean paused) { }

    static RouteState restoreRoute(SqlStore database, String tenant) {
        // A volume from the older demo can contain jobs but no route records. Require approval in that case.
        database.update("""
                INSERT INTO rd_routes(tenant,revision,paused)
                SELECT ?, COALESCE(MAX(revision),1), COUNT(*)>0 FROM rd_jobs WHERE tenant=?
                ON CONFLICT DO NOTHING
                """, tenant, tenant);
        var saved = database.rows("SELECT revision,paused FROM rd_routes WHERE tenant=?", tenant).getFirst();
        int revision = (int) saved.get("revision");
        // Only revision 1 has a built-in fixture password. Never persist replacement credentials.
        boolean paused = (boolean) saved.get("paused");
        if (!paused && revision > 1) {
            pauseRoute(database, tenant);
            paused = true;
        }
        return new RouteState(revision, paused);
    }

    private static void pauseRoute(SqlStore database, String tenant) {
        if (database.update("UPDATE rd_routes SET paused=true WHERE tenant=?", tenant) != 1) {
            throw new IllegalStateException("Missing route. Check the registry before replacing credentials.");
        }
    }

    private void registerEndpoints() {
        http.route("/jobs", request -> {
            TenantRoute route = authorizedRoute(request);
            if (request.method().equals("POST")) {
                return enqueue(database, route.tenant, request, route::wakeUp);
            }
            return database.rows("SELECT * FROM rd_jobs WHERE tenant=? ORDER BY created_at", route.tenant);
        });
        http.route("/wake", request -> {
            if (!request.method().equals("POST")) {
                throw new ExampleHttp.Rejection(405, "Use POST to ask this tenant's dispatcher to check for work");
            }
            TenantRoute route = authorizedRoute(request);
            route.wakeUp();
            return route.evidence();
        });
        http.route("/routes", request -> {
            requireOperator(request);
            if (request.method().equals("POST")) {
                String tenant = request.parameters().get("tenant");
                TenantRoute route = routes.get(tenant);
                if (route == null) {
                    throw new ExampleHttp.Rejection(400, "Choose configured tenant a or b");
                }
                try {
                    route.replace(String.valueOf(request.json().get("password")));
                } catch (RelayDeskMailExamples.RoutePaused refused) {
                    // This is the operator-only endpoint. Other exceptions keep the HTTP server's generic response.
                    throw new ExampleHttp.Rejection(500, refused.getMessage());
                }
            }
            return routes.values().stream().map(TenantRoute::evidence).toList();
        });
        http.route("/reports", request -> {
            TenantRoute route = authorizedRoute(request);
            Email report = route.mail.converter()
                    .fromEml(new java.io.ByteArrayInputStream(request.body()))
                    .toEmail();
            var facts = report.getDeliveryStatusReport();
            if (facts == null || facts.getEnvelopeId() == null || !facts.getWarnings().isEmpty() || facts.getRecipients().size() != 1) {
                return Map.of("result", "UNCORRELATED");
            }
            var entry = facts.getRecipients().getFirst();
            var destination = entry.getFinalRecipient();
            var original = entry.getOriginalRecipient();
            if (destination == null || destination.getMailbox() == null || (original != null && (original.getMailbox() == null
                    || !original.getMailbox().getAddress().equals(destination.getMailbox().getAddress())))) {
                return Map.of("result", "UNCORRELATED");
            }
            // This local fixture has at most one accepted recipient. Correlation alone never updates a ticket.
            return Map.of("result", database.rows("SELECT id FROM rd_jobs WHERE tenant=? AND message_id=? AND accepted=?", route.tenant,
                    "<" + facts.getEnvelopeId() + "@" + route.tenant + ".example.test>", destination.getMailbox().getAddress())
                    .isEmpty() ? "UNCORRELATED" : "CORRELATED");
        });
    }

    private TenantRoute authorizedRoute(ExampleHttp.Request request) {
        String token = request.header("X-Demo-Tenant-Token");
        TenantRoute route = routes.values().stream().filter(candidate -> token.equals("tenant-" + candidate.tenant + "-local"))
                .findFirst().orElseThrow(() -> new ExampleHttp.Rejection(403, "Supply this local demo's tenant token"));
        String selected = request.parameters().getOrDefault("tenant", route.tenant);
        if (!selected.equals(route.tenant)) {
            throw new ExampleHttp.Rejection(403, "This token cannot select another tenant's route");
        }
        return route;
    }

    private void requireOperator(ExampleHttp.Request request) {
        if (!request.header("X-Demo-Operator").equals("local-operator")) {
            throw new ExampleHttp.Rejection(403, "This local route-management operation needs the demo operator token");
        }
    }

    static Map<String, Object> enqueue(SqlStore database, String tenant, ExampleHttp.Request request, Runnable wake) {
        String id = request.parameters().getOrDefault("id", UUID.randomUUID().toString());
        String scenario = request.parameters().getOrDefault("scenario", "happy");
        if (!id.matches("[A-Za-z0-9_-]{1,100}") || !List.of("happy", "partial", "unknown").contains(scenario)) {
            throw new ExampleHttp.Rejection(400, "Use a short job ID and happy, partial or unknown scenario");
        }
        int inserted = database.update("INSERT INTO rd_jobs(id,tenant,scenario) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                id, tenant, scenario);
        if (inserted == 1) {
            // Wake the route as soon as the insert commits. The relay might already be idle.
            wake.run();
        }
        var rows = database.rows("SELECT * FROM rd_jobs WHERE id=? AND tenant=?", id, tenant);
        if (rows.isEmpty()) {
            throw new ExampleHttp.Rejection(403, "That job does not belong to this tenant");
        }
        var job = rows.getFirst();
        if (inserted == 0 && "READY".equals(job.get("state"))) {
            // The first insert may have committed even though the caller never received its acknowledgement.
            // Only the normal claim query can move a job out of READY.
            wake.run();
        }
        return job;
    }

    static Optional<ClaimedJob> claimNextReadyJob(SqlStore database, String tenant, int approvedRevision) {
        return database.transaction(connection -> {
            // A callback can start just before a credential change. Lock the route through the claim
            // so a pause either wins first or drains a reply that already belongs to this revision.
            var routes = SqlStore.rows(connection, "SELECT revision,paused FROM rd_routes WHERE tenant=? FOR UPDATE", tenant);
            if (routes.isEmpty()) {
                return Optional.empty();
            }
            var route = routes.getFirst();
            if ((boolean) route.get("paused") || approvedRevision != (int) route.get("revision")) {
                return Optional.empty();
            }
            return claimReply(connection, tenant, approvedRevision);
        });
    }

    private static Optional<ClaimedJob> claimReply(Connection connection, String tenant, int approvedRevision) throws SQLException {
        UUID attempt = UUID.randomUUID();
        String messageId = "<" + attempt + "@" + tenant + ".example.test>";
        // Claim and record the attempt together. Only the winning dispatcher gets a row back.
        var claimed = SqlStore.rows(connection, """
                UPDATE rd_jobs SET state='SENDING', revision=?, message_id=?
                WHERE id = (SELECT id FROM rd_jobs WHERE tenant=? AND state='READY'
                            ORDER BY created_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, scenario
                """, approvedRevision, messageId, tenant);
        return claimed.stream().findFirst().map(row -> new ClaimedJob(row.get("id").toString(), tenant,
                row.get("scenario").toString(), attempt, messageId));
    }

    private void holdForReview(ClaimedJob job, MailSubmissionReceipt receipt, UUID observation, Throwable failure) {
        System.err.println("Check reply " + job.id() + " before trying again. Reason: " + failure.getClass().getSimpleName());
        try {
            // A failed commit acknowledgement can hide a successful write. Only hold an unfinished attempt.
            updateAttempt(job, "HELD", receipt, observation);
        } catch (RuntimeException unavailable) {
            // Keep the durable SENDING guard. Startup moves interrupted attempts to HELD_AFTER_RESTART.
            System.err.println("Could not save the hold for reply " + job.id() + ". Reconcile the saved attempt with the relay.");
        }
    }

    private Email composeReply(TenantRoute route, ClaimedJob job) {
        String scenario = job.scenario();
        var builder = route.mail.emailBuilder().startingBlank()
                .to("unknown".equals(scenario) ? "lost@example.test" : "reader@example.test")
                .withSubject("Synthetic tenant " + route.tenant)
                .withPlainText("Prepared by the RelayDesk Docker application")
                .fixingMessageId(job.messageId())
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder()
                        .fixingEnvelopeId(job.attempt().toString()).build());
        if ("partial".equals(scenario)) {
            builder.to("reject@example.test")
                    .withSmtpDeliveryOptions(builder.getSmtpDeliveryOptions().toBuilder()
                            .withSendingToAcceptedRecipients(true).build());
        }
        return builder.buildEmail();
    }

    private void recordOutcome(ClaimedJob job, MailSendOutcome outcome) {
        String state = outcome.isSuccessfulAndFullyAccepted() ? "SUBMITTED" : "HELD";
        if (updateAttempt(job, state, outcome.getSubmissionReceipt().orElse(null), outcome.getObservationId()) != 1) {
            throw new IllegalStateException("The saved attempt changed before the result arrived.");
        }
    }

    private int updateAttempt(ClaimedJob job, String state, MailSubmissionReceipt receipt, UUID observation) {
        String status = receipt == null ? "NO_RECEIPT" : receipt.getStatus().name();
        String accepted = receipt == null ? null : String.join(",", receipt.getAcceptedRecipients());
        return database.update("UPDATE rd_jobs SET state=?,submission=?,observation_id=?,accepted=? "
                        + "WHERE id=? AND tenant=? AND message_id=? AND state='SENDING'",
                state, status, observation == null ? null : observation.toString(), accepted, job.id(), job.tenant(), job.messageId());
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        try {
            ResourceCleanup.closeAll(http, this::closeRoutes, storageWorkers, observers, database);
        } catch (Exception failed) {
            throw new IllegalStateException("Tenant resources did not close cleanly", failed);
        }
    }

    private void closeRoutes() throws Exception {
        ResourceCleanup.closeAll(routes.values().toArray(TenantRoute[]::new));
    }

    record ClaimedJob(String id, String tenant, String scenario, UUID attempt, String messageId) {
    }

    // Publish all fields together. A status request should never have to wait for an SMTP drain.
    record RouteStatus(String tenant, int revision, boolean paused, int retired) {
        RouteStatus pause() { return new RouteStatus(tenant, revision, true, retired); }
        RouteStatus afterDrain() { return new RouteStatus(tenant, revision, true, retired + 1); }
        RouteStatus activate(int approvedRevision) { return new RouteStatus(tenant, approvedRevision, false, retired); }
    }

    private final class TenantRoute implements AutoCloseable {
        final String tenant;
        final String host;
        final SimpleJavaMail mail;
        final UUID cluster = UUID.randomUUID();
        final MailJobPreparer<ClaimedJob> replies;
        private Mailer mailer;
        private volatile CapacityRegistration dispatch;
        private boolean closed;
        private volatile RouteStatus status;

        TenantRoute(String tenant, String host) {
            this.tenant = tenant;
            this.host = host;
            status = new RouteStatus(tenant, 0, true, 0);
            Properties defaults = new Properties();
            defaults.setProperty("simplejavamail.defaults.from.address", "support@" + tenant + ".example.test");
            mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withProperties("approved tenant " + tenant, defaults).load());
            replies = mail.integration().preparer(job -> composeReply(this, job));
        }

        synchronized void start() {
            requireOpen();
            RouteState saved = restoreRoute(database, tenant);
            status = new RouteStatus(tenant, saved.revision(), true, 0);
            if (saved.paused()) {
                return;
            }
            Mailer initial = build("local-demo-only");
            try {
                checkRoute(initial);
                activate(initial, saved.revision());
            } catch (RuntimeException failed) {
                ResourceCleanup.afterFailure(failed, initial);
                throw failed;
            }
        }

        private void activate(Mailer approved, int approvedRevision) {
            CapacityRegistration next = approved.capacity().listener()
                    .onAdmissionGrantedWhenPoolHasRoom(grant -> dispatchNext(approvedRevision, grant))
                    .registerPaused();
            mailer = approved;
            dispatch = next;
            // Producers can now reach this registration. The first check includes jobs saved during replacement.
            next.resume();
            status = status.activate(approvedRevision);
        }

        void wakeUp() {
            CapacityRegistration current = dispatch;
            if (current != null) {
                current.wakeUp();
            }
        }

        private PullResult dispatchNext(int approvedRevision, AdmissionGrant grant) {
            return RelayDeskMailExamples.dispatchNextReply(grant, () -> claimNextReadyJob(database, tenant, approvedRevision),
                    replies, storageWorkers, RelayDeskApplication.this::recordOutcome, RelayDeskApplication.this::holdForReview);
        }

        private Mailer build(String password) {
            int connectionsPerTenant = 1;
            int executingSendsPerTenant = 1;
            int queuedSendsPerTenant = 1;
            int recipientsPerPeriod = 2;
            Duration sendingPeriod = Duration.ofSeconds(1);
            return RelayDeskMailExamples.createMailer(mail, cluster, host, "tenant-" + tenant, password,
                    connectionsPerTenant, executingSendsPerTenant, queuedSendsPerTenant, "tenant-" + tenant, recipientsPerPeriod, sendingPeriod,
                    outcome -> outcome.getDiagnostics().ifPresent(report -> System.out.println("Mail timing " + report.getElapsed())),
                    observers);
        }

        private void checkRoute(Mailer candidate) {
            // Use an approved return address and two local sample mailboxes in a known order.
            Email sample = mail.emailBuilder().startingBlank()
                    .withBounceTo("support@" + tenant + ".example.test")
                    .to("reader@example.test")
                    .cc("warehouse@example.test")
                    .buildEmail();
            RelayDeskMailExamples.checkRecipients(candidate, sample);
        }

        private void requireOpen() {
            if (closed) {
                throw new IllegalStateException("This tenant route has closed.");
            }
        }

        synchronized void replace(String password) throws Exception {
            requireOpen();
            // Commit the pause before retiring the old route. Even a crash during the probe requires approval.
            try {
                pauseRoute(database, tenant);
            } finally {
                // A lost commit acknowledgement must not leave the old listener claiming replies.
                retire();
            }
            Mailer replacement = build(password);
            try {
                checkRoute(replacement);
                var approved = database.rows("UPDATE rd_routes SET revision=revision+1,paused=false "
                        + "WHERE tenant=? AND paused RETURNING revision", tenant).getFirst();
                activate(replacement, (int) approved.get("revision"));
            } catch (Exception failed) {
                ResourceCleanup.afterFailure(failed, replacement);
                throw failed; // The database keeps this tenant's work until an approved replacement starts.
            }
        }

        private void retire() throws Exception {
            if (dispatch != null) {
                CapacityRegistration old = dispatch;
                dispatch = null;
                status = status.pause();
                // Only route changes take the tenant lock. A running claim can finish without it.
                old.closeAsync().join();
            }
            if (mailer != null) {
                // Wait for the accepted sends to hand their results to storage before changing routes.
                mailer.closeAsync().join();
                mailer = null;
                status = status.afterDrain();
            }
        }

        @Override
        public synchronized void close() throws Exception {
            closed = true;
            retire();
        }

        RouteStatus evidence() {
            return status;
        }
    }
}
