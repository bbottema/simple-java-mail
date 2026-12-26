import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.examples.support.ArchiveCipher;
import org.simplejavamail.examples.support.SqlStore;

import java.io.ByteArrayInputStream;
import java.io.ObjectInputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class PolarStorageTest {
    @Test
    void aFailedDrainLeavesEveryDependencyOfTheLiveWorkerOpen() {
        for (int stopAt = 0; stopAt < 4; stopAt++) {
            var closed = new java.util.ArrayList<Integer>();
            var stages = new AutoCloseable[4];
            for (int index = 0; index < stages.length; index++) {
                final int current = index;
                final boolean blocked = current == stopAt;
                stages[index] = () -> {
                    closed.add(current);
                    if (blocked) {
                        throw new IllegalStateException("Still in use");
                    }
                };
            }
            assertThrows(IllegalStateException.class, () -> PolarMeridianApplication.drainInOrder(stages));
            assertEquals(List.of(0, 1, 2, 3).subList(0, stopAt + 1), closed);
        }
    }

    @Test
    void interruptedDrainPreservesTheSignalAndTheDatabase() {
        try {
            var closed = new java.util.ArrayList<String>();
            assertThrows(IllegalStateException.class, () -> PolarMeridianApplication.drainInOrder(
                    () -> { throw new InterruptedException(); }, () -> closed.add("database")));
            assertTrue(closed.isEmpty());
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void theRelayLookupUsesTheIdFromTheSameRecordAsTheRetainedBytes() {
        SqlStore database = mock(SqlStore.class);
        PolarStorage storage = new PolarStorage(database);
        ArchiveCipher cipher = new ArchiveCipher();
        byte[] sent = {4, 5, 6};
        when(database.rows(anyString(), eq("invoice"))).thenReturn(List.of(Map.of(
                "id", "second", "protected_eml", cipher.encrypt(sent))));
        var copy = storage.archived("invoice");
        assertEquals("second", copy.attemptId());
        assertArrayEquals(sent, copy.eml());
    }

    @Test
    void onlyTheAttemptThatSettledTheClaimIdentifiesTheArchivedSubmission() {
        SqlStore database = mock(SqlStore.class);
        PolarStorage storage = new PolarStorage(database);
        var job = new PolarMeridianDispatcher.Job("invoice", "new-claim", PolarMeridianDispatcher.Workload.ROUTINE);
        var receipt = mock(MailSubmissionReceipt.class);
        when(receipt.getStatus()).thenReturn(MailSubmissionStatus.ACCEPTED);
        when(receipt.getEmailId()).thenReturn("<accepted@example.test>");
        when(database.update(startsWith("UPDATE pm_jobs"), any(Object[].class))).thenReturn(1);

        storage.markSubmitted(job, receipt);
        verify(database).update(contains("submitted_attempt_id=?"), eq("SUBMITTED"), eq("ACCEPTED"), any(),
                eq("<accepted@example.test>"), isNull(), isNull(), eq(""), eq("invoice"), eq("new-claim"), anyString());
    }

    @Test
    void aHoldRetainsTheAttemptAcceptanceAndFailureEvenWhenTheArchiveObserverFailed() {
        SqlStore database = mock(SqlStore.class);
        PolarStorage storage = new PolarStorage(database);
        var job = new PolarMeridianDispatcher.Job("invoice", "ticket", PolarMeridianDispatcher.Workload.ROUTINE);
        var receipt = mock(MailSubmissionReceipt.class);
        when(receipt.getStatus()).thenReturn(MailSubmissionStatus.ACCEPTED);
        when(receipt.getAcceptedRecipients()).thenReturn(List.of("reader@example.test"));
        when(database.update(startsWith("UPDATE pm_jobs"), any(Object[].class))).thenReturn(1);

        storage.holdForReview(job, "attempt", receipt, new IllegalStateException("Cleanup failed"));

        verify(database).update(contains("held_attempt_id=?"), eq("HELD"), eq("ACCEPTED"), any(),
                isNull(), eq("attempt"), eq("IllegalStateException"), eq("reader@example.test"), eq("invoice"), eq("ticket"), anyString());
    }

    @Test
    void aLateHoldCannotReplaceAnAlreadyCommittedResult() {
        SqlStore database = mock(SqlStore.class);
        PolarStorage storage = new PolarStorage(database);
        var job = new PolarMeridianDispatcher.Job("invoice", "ticket", PolarMeridianDispatcher.Workload.ROUTINE);

        assertThrows(IllegalStateException.class, () -> storage.holdForReview(job, null, null, new RuntimeException("Write failed")));
        verify(database).update(contains("AND state='CLAIMED'"), eq("HELD"), eq("NO_RECEIPT"), any(), isNull(), isNull(),
                eq("RuntimeException"), isNull(), eq("invoice"), eq("ticket"), anyString());
    }

    @Test
    void encryptedEnvelopeKeepsMandatoryInstructionsAlongsideStoredAddresses() throws Exception {
        SqlStore database = mock(SqlStore.class);
        PolarStorage storage = new PolarStorage(database);
        SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.defaults.delivery.status.notification.notify", "FAILURE")).load());
        var invoice = mail.emailBuilder().startingBlank().from("orders@example.test").to("buyer@example.test")
                .withBounceTo("tracking@example.test").withPlainText("Confirmation")
                .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withSendingToAcceptedRecipients(false).build())
                .buildEmail();
        try (Mailer mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            var rehearsal = mailer.rehearse(invoice);
            storage.insertAttempt("attempt", "order", new PolarMeridianDispatcher.AttemptEvidence(rehearsal, null));
        }

        ArgumentCaptor<byte[]> protectedBytes = ArgumentCaptor.forClass(byte[].class);
        verify(database).update(contains("protected_envelope"), eq("attempt"), eq("order"), eq("buyer@example.test"),
                protectedBytes.capture(), isNull(), isNull());
        // Only deserialize the encrypted value produced in this test, never arbitrary external input.
        byte[] bytes = new ArchiveCipher().decrypt(protectedBytes.getValue());
        try (var input = new ObjectInputStream(new ByteArrayInputStream(bytes))) {
            var restored = (SmtpDeliveryEnvelope) input.readObject();
            assertEquals("tracking@example.test", restored.getSender());
            assertEquals("buyer@example.test", restored.getRecipients().getFirst().getAddress());
            assertTrue(restored.isDeliveryStatusNotificationRequired());
            assertFalse(restored.getSmtpDeliveryOptions().getSendingToAcceptedRecipients());
        }
    }

    @Test
    void injectedResultWriteFailureIdentifiesTheCurrentJobAndAttempt() {
        SqlStore database = mock(SqlStore.class);
        when(database.rows("SELECT request_id FROM pm_attempts WHERE id=?", "attempt-123"))
                .thenReturn(List.of(Map.of("request_id", "current_observer")));
        PolarStorage storage = new PolarStorage(database);
        storage.failOutcomeWrites.set(true);

        assertThrows(IllegalStateException.class, () -> storage.recordOutcome("attempt-123", mock(MailSendOutcome.class)));

        verify(database).update("INSERT INTO pm_events(kind,detail) VALUES (?,?)", "RESULT_WRITE_FAILED",
                "requestId=current_observer; attemptId=attempt-123; The injected archive failure needs reconciliation; it must not resend SMTP");
    }
}
