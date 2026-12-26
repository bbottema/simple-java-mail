package org.simplejavamail.examples.patterns;

import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Keeps the application's mail jobs and evidence in SQL, separately from the framework's execution history. */
@Repository
public class JobStore {
    private final JdbcTemplate database;

    public JobStore(JdbcTemplate database) {
        this.database = database;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void holdInterruptedSubmissions() {
        // These six small demos run one application instance. Only then does startup mean the previous worker has stopped.
        // A multi-replica application needs worker-owned claims, as the Polar Meridian example demonstrates; do not scale this guard as-is.
        // A process can die after SMTP accepted but before our commit. Hold that uncertainty rather than authorizing another SMTP call.
        database.update("UPDATE mail_jobs SET state='HELD_AFTER_RESTART' WHERE state='SENDING'");
    }

    @Transactional
    public Map<String, Object> create(String id, String scenario) {
        if (!id.matches("[A-Za-z0-9_-]{1,100}")) {
            throw new IllegalArgumentException("Use a job ID of 1 to 100 letters, numbers, underscores or hyphens");
        }
        if (!List.of("happy", "partial", "unknown", "delayed").contains(scenario)) {
            throw new IllegalArgumentException("Choose happy, partial, unknown or delayed");
        }
        database.update("INSERT INTO mail_jobs(id,attempt_id,scenario) VALUES (?,?,?) ON CONFLICT(id) DO NOTHING", id, UUID.randomUUID().toString(), scenario);
        return get(id);
    }

    public Map<String, Object> get(String id) {
        return database.queryForMap("SELECT * FROM mail_jobs WHERE id=?", id);
    }

    public List<Map<String, Object>> all() {
        return database.queryForList("SELECT * FROM mail_jobs ORDER BY id");
    }

    public List<String> ready() {
        return database.queryForList("SELECT id FROM mail_jobs WHERE state='READY' ORDER BY id", String.class);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean beginSubmission(String id) {
        // Commit intent before SMTP even when a batch step has its own transaction. Rollback must not make an accepted mail look unsent.
        return database.update("UPDATE mail_jobs SET state='SENDING',updated_at=CURRENT_TIMESTAMP WHERE id=? AND state='READY'", id) == 1;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordMailOutcome(MailSendOutcome outcome) {
        String id = jobIdFromMessageId(outcome.getInitialMessageId());
        MailSubmissionReceipt receipt = outcome.getSubmissionReceipt().orElse(null);
        String state = outcome.isSuccessfulAndFullyAccepted() ? "SUBMITTED" : "HELD";
        String status = receipt == null ? "NO_RELIABLE_RECEIPT" : receipt.getStatus().name();
        String accepted = receipt == null ? "" : String.join(",", receipt.getAcceptedRecipients());

        // Acceptance and operation success are different facts: cleanup can fail after the server accepted the message.
        // A failed SQL write must leave the earlier SENDING guard intact, not downgrade acceptance in a second catch block.
        database.update("UPDATE mail_jobs SET state=?,submission_status=?,accepted=?,updated_at=CURRENT_TIMESTAMP WHERE id=?",
                state, status, accepted, id);
    }

    private String jobIdFromMessageId(String messageId) {
        if (messageId == null || !messageId.matches("<[A-Za-z0-9_-]{1,100}@patterns\\.example\\.test>")) {
            throw new IllegalArgumentException("This example only records results for the Message-IDs assigned by MailWork");
        }
        return messageId.substring(1, messageId.indexOf('@'));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordPreparationFailure(String id) {
        // Email construction failed before calling the Mailer, so no result-observer callback can record this case.
        database.update("UPDATE mail_jobs SET state='HELD',submission_status='NO_RELIABLE_RECEIPT',updated_at=CURRENT_TIMESTAMP WHERE id=?", id);
        event(id, "PREPARATION_NEEDS_REVIEW", "Email construction failed before submission; inspect the job instead of replaying it blindly");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public FeedbackResult recordFeedback(String contentHash, String envelopeId, String recipient, String action, String status) {
        String id = findJobForAttempt(envelopeId);
        if (!retainNewReport(contentHash, envelopeId, recipient, action, status)) {
            event(id, "DUPLICATE_REPORT", "This report has already been retained");
            return new FeedbackResult("DUPLICATE", id);
        }

        if (id == null) {
            event(null, "UNCORRELATED_REPORT", "No matching attempt; no customer state was changed");
            return new FeedbackResult("UNCORRELATED", null);
        }

        Map<String, Object> current = database.queryForMap("SELECT * FROM mail_jobs WHERE id=? FOR UPDATE", id);
        // These scenarios have at most one accepted recipient, even on a partial send. A report for
        // another address cannot decide this job. Preserve early or uncertain reports for reconciliation.
        if (!("SUBMITTED".equals(current.get("state")) || "HELD".equals(current.get("state")))
                || !("ACCEPTED".equals(current.get("submission_status")) || "PARTIALLY_ACCEPTED".equals(current.get("submission_status")))
                || !recipient.equals(current.get("accepted"))) {
            event(id, "FEEDBACK_NEEDS_REVIEW", "No confirmed acceptance for the reported mailbox");
            return new FeedbackResult("REVIEW", id);
        }
        String previous = (String) current.get("delivery_action");
        if (action.equals(previous)) {
            event(id, "DUPLICATE_REPORT", "The same delivery action was already recorded for this mailbox");
            return new FeedbackResult("DUPLICATE", id);
        }
        if (wouldReplaceFinalDeliveryResult(previous, action)) {
            event(id, "FEEDBACK_NEEDS_REVIEW", "A final delivery state already exists; retained the new report without overwriting it");
            return new FeedbackResult("IGNORED_OUT_OF_ORDER", id);
        }

        // A different wrapper or a later relay report can separate two copies of the same delay.
        // Keep both pieces of evidence but hand each action to the application only once per accepted address.
        if (!claimAction(envelopeId, recipient, action)) {
            event(id, "DUPLICATE_REPORT", "Already processed this action for the same attempt and mailbox");
            return new FeedbackResult("DUPLICATE", id);
        }

        database.update("UPDATE mail_jobs SET delivery_action=?,delivery_status=?,updated_at=CURRENT_TIMESTAMP WHERE id=?", action, status, id);
        return new FeedbackResult("RECORDED", id);
    }

    private boolean claimAction(String envelopeId, String recipient, String action) {
        return database.update("INSERT INTO projected_actions(envelope_id,recipient,action) VALUES (?,?,?) ON CONFLICT DO NOTHING",
                envelopeId, recipient, action) == 1;
    }

    private boolean retainNewReport(String contentHash, String envelopeId, String recipient, String action, String status) {
        return database.update("INSERT INTO received_reports(content_hash,envelope_id,recipient,action,status) VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING",
                contentHash, envelopeId, recipient, action, status) == 1;
    }

    private String findJobForAttempt(String envelopeId) {
        List<String> ids = database.queryForList("SELECT id FROM mail_jobs WHERE attempt_id=?", String.class, envelopeId);
        return ids.isEmpty() ? null : ids.getFirst();
    }

    private boolean wouldReplaceFinalDeliveryResult(String previous, String incoming) {
        boolean alreadyFinal = "FAILED".equals(previous) || "DELIVERED".equals(previous);
        return alreadyFinal && !incoming.equals(previous);
    }

    public void event(String id, String kind, String detail) {
        database.update("INSERT INTO application_events(job_id,kind,detail) VALUES (?,?,?)", id, kind, detail);
    }

    public List<Map<String, Object>> events() {
        return database.queryForList("SELECT * FROM application_events ORDER BY id");
    }

    /** A matched attempt identifies a job. Only a new, verified action may trigger a business update. */
    public record FeedbackResult(String result, String jobId) {
        public boolean needsHandoff() {
            return "RECORDED".equals(result);
        }
    }
}
