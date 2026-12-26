package org.simplejavamail.examples.aws;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CorrespondenceWorkerTest {
    @Test
    void successfulSubmissionRetainsAcceptance() {
        assertFacts(true, MailSubmissionStatus.ACCEPTED, "SUBMITTED", "ACCEPTED");
    }

    @Test
    void completionWithoutFullSmtpAcceptanceNeedsReview() {
        assertFacts(true, MailSubmissionStatus.UNKNOWN, "HELD", "UNKNOWN");
        assertFacts(true, null, "HELD", "NO_RELIABLE_RECEIPT");
    }

    @Test
    void cleanupFailureDoesNotEraseAcceptance() {
        assertFacts(false, MailSubmissionStatus.ACCEPTED, "HELD", "ACCEPTED");
    }

    @Test
    void partialAcceptanceIsHeldRatherThanAutomaticallyReplayed() {
        assertFacts(false, MailSubmissionStatus.PARTIALLY_ACCEPTED, "HELD", "PARTIALLY_ACCEPTED");
    }

    @Test
    void unknownAcceptanceRemainsExplicit() {
        assertFacts(false, MailSubmissionStatus.UNKNOWN, "HELD", "UNKNOWN");
    }

    @Test
    void refusalRemainsExplicit() {
        assertFacts(false, MailSubmissionStatus.REJECTED, "HELD", "REJECTED");
    }

    @Test
    void missingReceiptIsNotAnInventedRejection() {
        assertFacts(false, null, "HELD", "NO_RELIABLE_RECEIPT");
    }

    private static void assertFacts(boolean successful, MailSubmissionStatus submission, String operationStatus, String smtpStatus) {
        MailSendOutcome outcome = mock(MailSendOutcome.class);
        when(outcome.isSuccessfulAndFullyAccepted()).thenReturn(successful && submission == MailSubmissionStatus.ACCEPTED);
        if (submission != null) {
            MailSubmissionReceipt receipt = mock(MailSubmissionReceipt.class);
            when(receipt.getStatus()).thenReturn(submission);
            when(outcome.getSubmissionReceipt()).thenReturn(Optional.of(receipt));
        }
        var facts = CorrespondenceWorker.terminalFacts(outcome);
        assertEquals(operationStatus, facts.get("status").s());
        assertEquals(smtpStatus, facts.get("smtpStatus").s());
    }
}
