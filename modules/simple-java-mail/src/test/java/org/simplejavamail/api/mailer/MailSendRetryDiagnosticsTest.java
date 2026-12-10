package org.simplejavamail.api.mailer;

import org.junit.jupiter.api.Test;
import org.simplejavamail.mailer.internal.MailSendSubmissionStepImpl;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailSendRetryDiagnosticsTest {
    @Test
    void invalidSubmissionStepDataRemainsRejected() {
        assertThatThrownBy(() -> MailSendSubmissionStepImpl.builder()
            .attemptNumber(0)
            .submissionStatus(MailSubmissionStatus.ACCEPTED)
            .smtpReplyCode(250)
            .elapsed(Duration.ZERO)
            .retryDelay(null)
            .explanation(null)
            .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MailSendSubmissionStepImpl.builder()
            .attemptNumber(1)
            .submissionStatus(MailSubmissionStatus.ACCEPTED)
            .smtpReplyCode(-1)
            .elapsed(Duration.ZERO)
            .retryDelay(null)
            .explanation(null)
            .build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MailSendSubmissionStepImpl.builder()
            .attemptNumber(1)
            .submissionStatus(MailSubmissionStatus.ACCEPTED)
            .smtpReplyCode(null)
            .elapsed(Duration.ofNanos(-1))
            .retryDelay(null)
            .explanation(null)
            .build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
