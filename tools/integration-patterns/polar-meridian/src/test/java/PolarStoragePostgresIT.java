import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.examples.support.SqlStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Run explicitly against an empty, disposable PostgreSQL database. See the Polar Meridian README. */
class PolarStoragePostgresIT {
    private static final String GROUP = "eu-application-mail";
    private static final PolarMeridianDispatcher.Workload BULK = PolarMeridianDispatcher.Workload.BULK;
    private static SqlStore database;

    @BeforeAll
    static void start() {
        String url = System.getenv("DATABASE_URL");
        assertTrue(url != null && url.startsWith("jdbc:postgresql://127.0.0.1:"),
                "Start a disposable local PostgreSQL database as described in the README");
        database = new SqlStore();
        database.transaction(tx -> {
            assertNull(SqlStore.rows(tx, "SELECT to_regclass('pm_jobs') AS existing").getFirst().get("existing"),
                    "Use a fresh database for this run");
            var sources = Path.of(System.getProperty("case.study.sources", "../../../simplejavamail.org/src/assets/journal/articles"));
            var directory = sources.resolve("polar-meridian");
            var schema = Files.isDirectory(directory.resolve("examples")) ? directory.resolve("examples") : directory;
            try (var script = tx.createStatement()) {
                script.execute(Files.readString(schema.resolve("dispatch-limits.sql")));
            }
            return null;
        });
    }

    @BeforeEach
    void emptyFixture() {
        // This suite owns its disposable database. Keep tests independent of their execution order.
        new PolarStorage(database);
        database.update("TRUNCATE pm_jobs, pm_attempts, mail_dispatch_charge");
        database.update("UPDATE mail_dispatch_limit SET per_second=2, per_24_hours=4");
    }

    @AfterAll
    static void stop() {
        if (database != null) {
            database.close();
        }
    }

    @Test
    void startupAndSettlementCanBothCommit() throws Exception {
        var running = new PolarStorage(database);
        running.enqueue("invoice", "URGENT", "happy");
        var claim = running.claimNextDue(PolarMeridianDispatcher.Workload.URGENT, Instant.now()).orElseThrow();
        passDeadline("invoice");
        database.update("INSERT INTO pm_attempts(id, request_id, envelope) VALUES ('accepted', 'invoice', 'buyer@example.test')");
        var receipt = mock(MailSubmissionReceipt.class);
        when(receipt.getStatus()).thenReturn(MailSubmissionStatus.ACCEPTED);
        when(receipt.getEmailId()).thenReturn("accepted");

        try (var instances = Executors.newFixedThreadPool(2)) {
            var pending = database.transaction(blocker -> {
                // A row lock pauses the real settlement after it locks the jobs table.
                SqlStore.rows(blocker, "SELECT id FROM pm_jobs WHERE id='invoice' FOR UPDATE");
                var settlement = instances.submit(() -> running.markSubmitted(claim, receipt));
                awaitBlockedOperation(blocker, "RowExclusiveLock");

                // Now start another instance. Let settlement check its reference to the archived
                // attempt only when PostgreSQL confirms that startup is waiting for the jobs table.
                var startup = instances.submit(() -> new PolarStorage(database));
                awaitBlockedOperation(blocker, "AccessExclusiveLock");
                return new PendingWrites(settlement, startup);
            });
            pending.settlement().get(5, SECONDS);
            var restarted = pending.startup().get(5, SECONDS);
            assertEquals("SUBMITTED", restarted.job("invoice").get("state"));
            assertEquals("accepted", restarted.job("invoice").get("submitted_attempt_id"));
        }
    }

    private record PendingWrites(Future<?> settlement, Future<PolarStorage> startup) { }

    private static void awaitBlockedOperation(Connection blocker, String lockMode) throws Exception {
        long start = System.nanoTime();
        while (SqlStore.rows(blocker, """
                SELECT pid FROM pg_locks WHERE relation='pm_jobs'::regclass AND mode=?
                AND pg_backend_pid()=ANY(pg_blocking_pids(pid))
                """, lockMode).isEmpty()) {
            assertTrue(System.nanoTime() - start < SECONDS.toNanos(2), "No blocked operation with " + lockMode);
            Thread.sleep(5);
        }
    }

    @Test
    void aDeferredRequestExpiresEvenWhenItsNextPollIsLaterAndAProducerResubmitsIt() {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var workload = PolarMeridianDispatcher.Workload.ROUTINE;
        first.enqueue("deferred", workload.name(), "happy");
        var job = first.claimNextDue(workload, Instant.now()).orElseThrow();
        var deadline = first.job("deferred").get("expires_at");
        first.defer(job, Instant.now().plusSeconds(120));
        assertEquals(deadline, first.job("deferred").get("expires_at"));

        passDeadline("deferred");
        second.enqueue("next", workload.name(), "happy");
        assertEquals("next", second.claimNextDue(workload, Instant.now()).orElseThrow().requestId);
        assertEquals("EXPIRED", first.job("deferred").get("state"));
        second.enqueue("deferred", workload.name(), "happy");
        assertEquals("EXPIRED", second.job("deferred").get("state"));
        assertTrue(second.claimNextDue(workload, Instant.now()).isEmpty());
        assertThrows(IllegalStateException.class, () -> first.defer(job, Instant.now()));
    }

    @Test
    void anExpiredClaimStaysProtectedUntilItsOwnerKnowsItWasNotSent() {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var workload = PolarMeridianDispatcher.Workload.ROUTINE;
        first.enqueue("claimed", workload.name(), "happy");
        var job = first.claimNextDue(workload, Instant.now()).orElseThrow();
        passDeadline("claimed");
        assertTrue(second.claimNextDue(workload, Instant.now()).isEmpty());
        assertEquals("CLAIMED", second.job("claimed").get("state"));
        assertThrows(IllegalStateException.class, () -> second.defer(job, Instant.now()));
        assertEquals("CLAIMED", first.job("claimed").get("state"));

        first.defer(job, Instant.now().plusSeconds(5));
        assertEquals("EXPIRED", second.job("claimed").get("state"));
    }

    @Test
    void aLockedExpiredRequestDoesNotBlockAnotherDueRequestOrLoseALateResult() {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var workload = PolarMeridianDispatcher.Workload.ROUTINE;
        first.enqueue("locked", workload.name(), "happy");
        passDeadline("locked");
        second.enqueue("available", workload.name(), "happy");
        var active = database.transaction(writer -> {
            SqlStore.rows(writer, "SELECT id FROM pm_jobs WHERE id='locked' FOR UPDATE");
            // Another database connection must be able to make progress before this transaction ends.
            var taken = second.claimNextDue(workload, Instant.now()).orElseThrow();
            assertEquals("available", taken.requestId);
            assertEquals("READY", first.job("locked").get("state"));
            return taken;
        });

        passDeadline(active.requestId);
        assertTrue(first.claimNextDue(workload, Instant.now()).isEmpty());
        assertEquals("EXPIRED", first.job("locked").get("state"));
        assertEquals("CLAIMED", first.job(active.requestId).get("state"));
        second.holdForReview(active, null, null, new IllegalStateException("No final reply"));
        assertEquals("HELD", first.job(active.requestId).get("state"));
    }

    @Test
    void anotherDispatcherCannotSpendTheOlderJobsTurnDuringDeferralOrPreparation() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = claim(first, "statement");
        var invoice = claim(second, "invoice");
        seedCharge("prior", BULK, 1);
        assertFalse(charge(first, statement, 2));
        postponeNextPoll(statement);
        assertEquals("READY", first.job("statement").get("state"));
        assertEquals(2, first.job("statement").get("waiting_recipients"));
        assertFalse(charge(second, invoice, 1), "Another job spent the last place during the statement's delay");
        postponeNextPoll(invoice);
        finishSecond();

        var preparing = retry(second, statement);
        assertNotEquals(statement.claimToken, preparing.claimToken);
        assertThrows(IllegalStateException.class, () -> charge(first, statement, 1));
        assertThrows(IllegalStateException.class, () -> charge(first, preparing, 1));
        assertFalse(charge(first, retry(first, invoice), 1), "The statement is still in preparation");
        assertTrue(charge(second, preparing, 2));
        assertNull(second.job("statement").get("waiting_recipients"));
        assertEquals(2, database.rows("SELECT * FROM mail_dispatch_charge").size());
        assertEquals(2, database.rows("SELECT recipients FROM mail_dispatch_charge WHERE request_id='statement'")
                .getFirst().get("recipients"));
    }

    @Test
    void aSmallerInvoiceCanUseTheLastDailyPlaceButMustYieldWhenTwoAreFree() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = claim(first, "statement");
        var invoice = claim(second, "invoice");
        seedCharge("prior", BULK, 3);
        finishSecond();
        assertFalse(charge(first, statement, 2));
        postponeNextPoll(statement);
        assertTrue(charge(second, invoice, 1));
        database.update("UPDATE mail_dispatch_charge SET finished_at=clock_timestamp()-INTERVAL '25 hours', "
                + "granted_at=clock_timestamp()-INTERVAL '26 hours' WHERE attempt_id='prior'");
        finishSecond();
        var later = claim(second, "later");
        assertFalse(charge(second, later, 1), "The older request fits the rolling daily allowance again");
        postponeNextPoll(later);
        assertTrue(charge(second, retry(second, statement), 2));
    }

    @Test
    void abandonedPreparationLosesPriorityWithoutReleasingTheClaim() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = waitingStatement(first);
        var paused = retry(first, statement);
        assertEquals(1, database.rows("""
                SELECT id FROM pm_jobs WHERE id='statement'
                AND priority_until BETWEEN clock_timestamp() AND clock_timestamp()+INTERVAL '30 seconds'
                """).size());
        var early = claim(second, "early");
        assertFalse(charge(second, early, 1));
        database.update("UPDATE pm_jobs SET priority_until=clock_timestamp()-INTERVAL '1 second' WHERE id='statement'");
        assertTrue(charge(second, retry(second, early), 1));
        assertEquals("CLAIMED", second.job("statement").get("state"));
        assertTrue(second.claimNextDue(BULK, Instant.now()).isEmpty());
        finishSecond();
        assertTrue(charge(first, paused, 2), "The original owner can still submit after the priority period");
    }

    @Test
    void expiredOrWithdrawnWorkCannotKeepTheNextInvoiceWaiting() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = waitingStatement(first);
        var expired = retry(first, statement);
        passDeadline("statement");
        assertTrue(charge(second, claim(second, "first-invoice"), 1));
        assertFalse(charge(first, expired, 2));
        assertEquals("EXPIRED", first.job("statement").get("state"));
        assertTrue(database.rows("SELECT * FROM mail_dispatch_charge WHERE request_id='statement'").isEmpty());

        var invalid = claim(first, "invalid");
        seedCharge("remaining", BULK, 1);
        assertFalse(charge(first, invalid, 2));
        var retry = retry(first, invalid);
        first.holdForReview(retry, null, null, new IllegalArgumentException("Invalid address"));
        finishSecond();
        assertTrue(charge(second, claim(second, "second-invoice"), 1));
    }

    @Test
    void onlyQuotaDeferralProtectsATurnAndItUsesTheCurrentEnvelope() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = waitingStatement(first);
        var busy = retry(first, statement);
        first.defer(busy, Instant.now().plusSeconds(120));
        assertTrue(charge(second, claim(second, "invoice"), 1), "Local congestion cannot hold a shared turn");
        finishSecond();
        assertTrue(charge(first, retry(first, busy), 1));
        assertEquals(1, database.rows("SELECT recipients FROM mail_dispatch_charge WHERE request_id='statement'")
                .getFirst().get("recipients"));
    }

    @Test
    void eachWorkloadAndGroupHasItsOwnTurnAndOversizedJobsCannotBlock() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = waitingStatement(first);
        second.enqueue("login", "URGENT", "happy");
        var login = second.claimNextDue(PolarMeridianDispatcher.Workload.URGENT, Instant.now()).orElseThrow();
        assertTrue(charge(second, login, 1));
        database.update("INSERT INTO mail_dispatch_limit VALUES ('another-group', 'BULK', 2, 4) ON CONFLICT DO NOTHING");
        assertTrue(second.dispatchLimits().tryAcquireOrDefer("other", claim(second, "other-account"), "another-group", 1));
        database.update("UPDATE mail_dispatch_limit SET per_second=1 WHERE workload='BULK'");
        assertTrue(charge(second, claim(second, "smaller"), 1));
        assertThrows(IllegalArgumentException.class, () -> charge(first, retry(first, statement), 2));
    }

    @Test
    void failureBetweenChargeAndJobUpdateRollsBackBoth() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = retry(first, waitingStatement(first));
        database.update("ALTER TABLE pm_jobs ADD CONSTRAINT refuse_charge CHECK (quota_attempt <> 'refused')");
        try {
            var failure = assertThrows(SQLException.class,
                    () -> first.dispatchLimits().tryAcquireOrDefer("refused", statement, GROUP, 2));
            assertEquals("23514", failure.getSQLState());
        } finally {
            database.update("ALTER TABLE pm_jobs DROP CONSTRAINT refuse_charge");
        }

        assertTrue(database.rows("SELECT * FROM mail_dispatch_charge WHERE attempt_id='refused'").isEmpty());
        assertEquals(2, first.job("statement").get("waiting_recipients"));
        assertFalse(charge(second, claim(second, "younger"), 1));
        assertTrue(charge(first, statement, 2));
    }

    @Test
    void simultaneousAttemptsCannotChargeTheSameClaimTwice() throws Exception {
        var owner = new PolarStorage(database);
        var job = claim(owner, "shared");
        var gate = new CyclicBarrier(2);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var a = workers.submit(() -> competeForClaim(owner, job, "a", gate));
            var b = workers.submit(() -> competeForClaim(owner, job, "b", gate));
            assertNotEquals(a.get(5, SECONDS), b.get(5, SECONDS));
        }
        var charges = database.rows("SELECT attempt_id FROM mail_dispatch_charge");
        assertEquals(1, charges.size());
        assertEquals(charges.getFirst().get("attempt_id"), owner.job("shared").get("quota_attempt"));
    }

    private static boolean competeForClaim(PolarStorage owner, PolarMeridianDispatcher.Job job, String attemptId,
                                           CyclicBarrier gate) throws Exception {
        gate.await(5, SECONDS);
        try {
            return owner.dispatchLimits().tryAcquireOrDefer(attemptId, job, GROUP, 1);
        } catch (IllegalStateException alreadyCharged) {
            assertTrue(alreadyCharged.getMessage().contains("uncharged claim"));
            return false;
        }
    }

    @Test
    void aJobStaysEligibleForExpiryWhileTheDailyRemainderGoesToAnInvoice() throws Exception {
        var first = new PolarStorage(database);
        var second = new PolarStorage(database);
        var statement = claim(first, "old");
        var invoice = claim(second, "new");
        seedCharge("prior", BULK, 3);
        finishSecond();
        assertFalse(charge(first, statement, 2));
        postponeNextPoll(statement);
        assertTrue(charge(second, invoice, 1));
        passDeadline(statement.requestId);

        assertTrue(second.claimNextDue(BULK, Instant.now()).isEmpty());
        assertEquals("EXPIRED", first.job("old").get("state"));
        assertNull(first.job("old").get("waiting_recipients"));
        assertTrue(database.rows("SELECT * FROM mail_dispatch_charge WHERE request_id='old'").isEmpty());
    }

    @Test
    void upgradingAnExistingVolumeKeepsTheOriginalRequestAndAllowance() {
        var running = new PolarStorage(database);
        running.enqueue("existing", "BULK", "happy");
        // Exercise both cached queries before the columns move to the end of the upgraded table.
        for (int lookup = 0; lookup < 6; lookup++) {
            assertEquals("READY", running.job("existing").get("state"));
            assertEquals(1, running.jobs().size());
        }
        database.update("""
                ALTER TABLE pm_jobs DROP COLUMN waiting_group, DROP COLUMN waiting_recipients,
                    DROP COLUMN priority_until, DROP COLUMN quota_attempt
                """);
        seedCharge("original", BULK, 1);
        var upgraded = new PolarStorage(database);
        assertNull(upgraded.job("existing").get("waiting_recipients"));
        assertEquals("existing", running.jobs().getFirst().get("id"));
        assertEquals("existing", upgraded.claimNextDue(BULK, Instant.now()).orElseThrow().requestId);
        assertEquals(1, database.rows("SELECT * FROM mail_dispatch_charge WHERE attempt_id='original'").size());
    }

    private static PolarMeridianDispatcher.Job waitingStatement(PolarStorage first) throws Exception {
        var statement = claim(first, "statement");
        seedCharge("prior", BULK, 1);
        assertFalse(charge(first, statement, 2));
        postponeNextPoll(statement);
        finishSecond();
        return statement;
    }

    private static PolarMeridianDispatcher.Job claim(PolarStorage owner, String id) {
        owner.enqueue(id, BULK.name(), "happy");
        var job = owner.claimNextDue(BULK, Instant.now()).orElseThrow();
        assertEquals(id, job.requestId);
        return job;
    }

    private static void postponeNextPoll(PolarMeridianDispatcher.Job job) {
        // Keep the worker's next poll under test control, even on a slow machine.
        database.update("UPDATE pm_jobs SET not_before=clock_timestamp()+INTERVAL '1 hour' WHERE id=?", job.requestId);
    }

    private static PolarMeridianDispatcher.Job retry(PolarStorage owner, PolarMeridianDispatcher.Job prior) {
        String id = prior.requestId;
        database.update("UPDATE pm_jobs SET not_before=clock_timestamp() WHERE id=?", id);
        var next = owner.claimNextDue(BULK, Instant.now()).orElseThrow();
        assertEquals(id, next.requestId);
        return next;
    }

    private static boolean charge(PolarStorage owner, PolarMeridianDispatcher.Job job, int recipients) throws Exception {
        return owner.dispatchLimits().tryAcquireOrDefer("attempt-" + job.claimToken, job, GROUP, recipients);
    }

    private static void seedCharge(String id, PolarMeridianDispatcher.Workload workload, int recipients) {
        // Keep the synthetic charge in the one-second window until finishSecond, regardless of machine speed.
        database.update("""
                INSERT INTO mail_dispatch_charge(attempt_id, request_id, sending_quota_group, workload, recipients, granted_at)
                VALUES (?, ?, 'eu-application-mail', ?, ?, clock_timestamp()+INTERVAL '1 hour')
                """, id, id, workload.name(), recipients);
    }

    private static void finishSecond() {
        database.update("UPDATE mail_dispatch_charge SET granted_at=clock_timestamp()-INTERVAL '2 seconds' WHERE finished_at IS NULL");
    }

    private static void passDeadline(String id) {
        assertEquals(1, database.update("UPDATE pm_jobs SET expires_at=clock_timestamp()-INTERVAL '1 second' WHERE id=?", id));
    }
}
