import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.examples.support.ArchiveCipher;
import org.simplejavamail.examples.support.ExampleHttp;
import org.simplejavamail.examples.support.ProtectedContent;
import org.simplejavamail.examples.support.SqlStore;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Let two dispatcher processes share jobs without both submitting the same email.
 * Follow {@link #claimNextDue} to see how a job gets an owner and a fresh token; later updates must match both.
 * Unresolved claims stay held for review rather than expiring into an automatic resend.
 */
final class PolarStorage implements PolarMeridianDispatcher.MailOutbox, PolarMeridianDispatcher.AttemptArchive {
    // Older volumes gained columns in a different order. Keep the result shape stable on reused connections.
    private static final String SELECT_JOBS = """
            SELECT id, workload, scenario, state, claim_token, owner, not_before, expires_at, created_at,
                   submission, submitted_attempt_id, held_attempt_id, failure_type, accepted,
                   waiting_group, waiting_recipients, priority_until, quota_attempt
            FROM pm_jobs
            """;

    final SqlStore database;
    final AtomicBoolean failOutcomeWrites = new AtomicBoolean();
    private final ArchiveCipher cipher = new ArchiveCipher();
    private final String instance = UUID.randomUUID().toString();

    PolarStorage(SqlStore database) {
        this.database = database;
        initializeSchema();
    }

    JdbcDispatchLimits dispatchLimits() {
        return new JdbcDispatchLimits(database.dataSource(), instance);
    }

    private void initializeSchema() {
        database.transaction(connection -> {
            // Both instances can start together; serialize schema creation, not dispatch or network IO.
            SqlStore.rows(connection, "SELECT pg_advisory_xact_lock(764)");
            createOutboxAndLimits(connection);
            // Settlement takes the jobs lock before checking its reference to an archived attempt.
            // Use the same order if a second instance starts while the first is still sending.
            SqlStore.update(connection, "LOCK TABLE pm_jobs IN ACCESS EXCLUSIVE MODE");
            ensureArchiveTables(connection);
            upgradeExistingJobs(connection);
            return null;
        });
    }

    private static void createOutboxAndLimits(Connection connection) throws SQLException, IOException {
        if (SqlStore.rows(connection, "SELECT to_regclass('mail_dispatch_limit') AS existing").getFirst().get("existing") == null) {
            try (var statement = connection.createStatement()) {
                statement.execute(Files.readString(Path.of("/opt/demo/dispatch-limits.sql")));
            }
        }
    }

    private static void ensureArchiveTables(Connection connection) throws SQLException {
        SqlStore.update(connection, "CREATE TABLE IF NOT EXISTS pm_attempts (id TEXT PRIMARY KEY, request_id TEXT NOT NULL, envelope TEXT NOT NULL, "
                + "protected_eml BYTEA, sha256 TEXT, submission TEXT, observation TEXT, diagnostics TEXT)");
        // Older volumes kept only the address summary on the attempts page.
        SqlStore.update(connection, "ALTER TABLE pm_attempts ADD COLUMN IF NOT EXISTS protected_envelope BYTEA");
        SqlStore.update(connection, "CREATE TABLE IF NOT EXISTS pm_events (id BIGSERIAL PRIMARY KEY, kind TEXT NOT NULL, detail TEXT NOT NULL)");
    }

    private static void upgradeExistingJobs(Connection connection) throws SQLException {
        SqlStore.update(connection, "ALTER TABLE pm_jobs ADD COLUMN IF NOT EXISTS submitted_attempt_id TEXT REFERENCES pm_attempts(id)");
        SqlStore.update(connection, "ALTER TABLE pm_jobs ADD COLUMN IF NOT EXISTS held_attempt_id TEXT REFERENCES pm_attempts(id)");
        SqlStore.update(connection, "ALTER TABLE pm_jobs ADD COLUMN IF NOT EXISTS failure_type TEXT");
        SqlStore.update(connection, "ALTER TABLE pm_jobs ADD COLUMN IF NOT EXISTS accepted TEXT");
        SqlStore.update(connection, """
                ALTER TABLE pm_jobs
                    ADD COLUMN IF NOT EXISTS waiting_group TEXT,
                    ADD COLUMN IF NOT EXISTS waiting_recipients INTEGER,
                    ADD COLUMN IF NOT EXISTS priority_until TIMESTAMPTZ,
                    ADD COLUMN IF NOT EXISTS quota_attempt TEXT
                """);
        SqlStore.update(connection, """
                CREATE INDEX IF NOT EXISTS pm_jobs_quota_order ON pm_jobs(waiting_group, workload, created_at, id)
                WHERE waiting_recipients IS NOT NULL
                """);
    }

    @Override
    public Optional<PolarMeridianDispatcher.Job> claimNextDue(PolarMeridianDispatcher.Workload workload, Instant now) {
        return database.transaction(connection -> {
            expireWaitingJobs(connection, workload);
            var rows = SqlStore.rows(connection, "SELECT id FROM pm_jobs WHERE workload=? AND state='READY' "
                    + "AND not_before<=clock_timestamp() AND expires_at>clock_timestamp() ORDER BY created_at, id FOR UPDATE SKIP LOCKED LIMIT 1", workload.name());
            if (rows.isEmpty()) {
                return Optional.empty();
            }
            String id = rows.getFirst().get("id").toString();
            String token = UUID.randomUUID().toString();
            // While another instance prepares an older job, newer jobs can still see its turn.
            // A lost worker can hold up the workload for at most 30 seconds. Its claim remains private.
            SqlStore.update(connection, """
                    UPDATE pm_jobs SET state='CLAIMED', claim_token=?, owner=?,
                        priority_until=CASE WHEN waiting_recipients IS NOT NULL THEN clock_timestamp()+INTERVAL '30 seconds' END
                    WHERE id=?
                    """, token, instance, id);
            return Optional.of(new PolarMeridianDispatcher.Job(id, token, workload));
        });
    }

    private static void expireWaitingJobs(Connection connection, PolarMeridianDispatcher.Workload workload) throws SQLException {
        // Process a bounded batch per poll, including jobs whose next attempt is still in the future.
        // Another instance can pick up locked rows later. Only READY jobs are known to be unsent.
        SqlStore.update(connection, """
                WITH expired AS (
                    SELECT id FROM pm_jobs
                    WHERE workload=? AND state='READY' AND expires_at<=statement_timestamp()
                    ORDER BY expires_at, id LIMIT 100 FOR UPDATE SKIP LOCKED
                )
                UPDATE pm_jobs SET state='EXPIRED', waiting_group=NULL, waiting_recipients=NULL, priority_until=NULL
                FROM expired WHERE pm_jobs.id=expired.id
                """, workload.name());
    }

    @Override
    public void defer(PolarMeridianDispatcher.Job job, Instant notBefore) {
        // The owner knows this attempt never reached SMTP. Preserve the request's original deadline.
        int updated = database.update("""
                UPDATE pm_jobs SET state=CASE WHEN expires_at<=clock_timestamp() THEN 'EXPIRED' ELSE 'READY' END,
                    not_before=?, claim_token=NULL, owner=NULL, quota_attempt=NULL,
                    waiting_group=NULL, waiting_recipients=NULL, priority_until=NULL
                WHERE id=? AND claim_token=? AND owner=? AND state='CLAIMED'
                """, java.sql.Timestamp.from(notBefore), job.requestId, job.claimToken, instance);
        requireCurrentClaim(updated);
    }

    @Override
    public void markSubmitted(PolarMeridianDispatcher.Job job, MailSubmissionReceipt receipt) {
        // The dispatcher fixes a fresh Message-ID before archiving each attempt. Save it with the
        // claim result so a delayed or missing observer write cannot change which copy we compare.
        String attemptId = receipt.getEmailId();
        if (attemptId == null) {
            throw new IllegalStateException("The accepted message has no attempt ID. Reconcile this claim before sending again.");
        }
        updateClaim(job, "SUBMITTED", receipt, Instant.now(), attemptId, null, null);
    }

    @Override
    public void holdForReview(PolarMeridianDispatcher.Job job, String attemptId, MailSubmissionReceipt receipt, Throwable reason) {
        updateClaim(job, "HELD", receipt, Instant.now(), null, attemptId, reason.getClass().getSimpleName());
    }

    private void updateClaim(PolarMeridianDispatcher.Job job, String state, MailSubmissionReceipt receipt, Instant notBefore,
                             String submittedAttemptId, String heldAttemptId, String failureType) {
        String result = receipt != null ? receipt.getStatus().name() : failureType == null ? null : "NO_RECEIPT";
        String accepted = receipt == null ? null : String.join(",", receipt.getAcceptedRecipients());
        int updated = database.update("""
                UPDATE pm_jobs SET state=?,submission=?,not_before=?,submitted_attempt_id=?,held_attempt_id=?,failure_type=?,accepted=?,
                    waiting_group=NULL, waiting_recipients=NULL, priority_until=NULL
                WHERE id=? AND claim_token=? AND owner=? AND state='CLAIMED'
                """, state, result, java.sql.Timestamp.from(notBefore), submittedAttemptId, heldAttemptId, failureType, accepted,
                job.requestId, job.claimToken, instance);
        requireCurrentClaim(updated);
    }

    private static void requireCurrentClaim(int updated) {
        if (updated != 1) {
            throw new IllegalStateException("This dispatcher no longer owns the claim; do not submit it again");
        }
    }

    @Override
    public void insertAttempt(String attemptId, String requestId, PolarMeridianDispatcher.AttemptEvidence evidence) {
        byte[] eml = evidence.getEmlBytes().orElse(null);
        String addresses = evidence.envelope.getRecipients().stream()
                .map(recipient -> recipient.getAddress()).collect(Collectors.joining(","));
        database.update("INSERT INTO pm_attempts(id,request_id,envelope,protected_envelope,protected_eml,sha256) VALUES (?,?,?,?,?,?)",
                attemptId, requestId, addresses, protectEnvelope(evidence.envelope),
                eml == null ? null : cipher.encrypt(eml), eml == null ? null : ProtectedContent.sha256(eml));
    }

    // Both workers run the same application build. The address column is only a display summary.
    private byte[] protectEnvelope(SmtpDeliveryEnvelope envelope) {
        var bytes = new ByteArrayOutputStream();
        try (var output = new ObjectOutputStream(bytes)) {
            output.writeObject(envelope);
        } catch (IOException failure) {
            throw new UncheckedIOException("The approved delivery instructions could not be archived", failure);
        }
        return cipher.encrypt(bytes.toByteArray());
    }

    @Override
    public void recordOutcome(String attemptId, MailSendOutcome outcome) {
        if (failOutcomeWrites.get()) {
            recordInjectedResultFailure(attemptId);
            throw new IllegalStateException("Synthetic archive outcome write failure");
        }
        UUID observation = outcome.getObservationId();
        database.update("UPDATE pm_attempts SET submission=?,observation=?,diagnostics=? WHERE id=?",
                outcome.getSubmissionReceipt().map(receipt -> receipt.getStatus().name()).orElse("NO_RECEIPT"),
                observation == null ? null : observation.toString(),
                outcome.getDiagnostics().map(Object::toString).orElse("unavailable"), attemptId);
    }

    private void recordInjectedResultFailure(String attemptId) {
        var saved = database.rows("SELECT request_id FROM pm_attempts WHERE id=?", attemptId);
        String requestId = saved.isEmpty() ? "UNKNOWN" : saved.getFirst().get("request_id").toString();
        event("RESULT_WRITE_FAILED", "requestId=" + requestId + "; attemptId=" + attemptId
                + "; The injected archive failure needs reconciliation; it must not resend SMTP");
    }

    void enqueue(String id, String workload, String scenario) {
        database.update("INSERT INTO pm_jobs(id,workload,scenario) VALUES (?,?,?) ON CONFLICT DO NOTHING", id, workload, scenario);
    }

    List<Map<String, Object>> jobs() {
        return database.rows(SELECT_JOBS + "ORDER BY created_at, id");
    }

    Map<String, Object> job(String id) {
        return database.rows(SELECT_JOBS + "WHERE id=?", id).getFirst();
    }

    record ArchivedSubmission(String attemptId, byte[] eml) { }

    ArchivedSubmission archived(String requestId) {
        var copies = database.rows("""
                SELECT a.id, a.protected_eml FROM pm_jobs j
                JOIN pm_attempts a ON a.id = j.submitted_attempt_id AND a.request_id = j.id
                WHERE j.id = ? AND j.state = 'SUBMITTED' AND a.protected_eml IS NOT NULL
                """, requestId);
        if (copies.isEmpty()) {
            throw new ExampleHttp.Rejection(404, "Choose a submitted job with a recorded attempt ID and a retained copy.");
        }
        var copy = copies.getFirst();
        return new ArchivedSubmission((String) copy.get("id"), cipher.decrypt((byte[]) copy.get("protected_eml")));
    }

    List<Map<String, Object>> attempts() {
        return database.rows("SELECT id,request_id,envelope,sha256,submission,observation,diagnostics,protected_eml IS NOT NULL AS retained FROM pm_attempts");
    }

    void event(String kind, String detail) {
        database.update("INSERT INTO pm_events(kind,detail) VALUES (?,?)", kind, detail);
    }
}
