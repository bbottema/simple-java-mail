package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Force the pool to change while a scheduled caller is between the two capacity checks. */
class PoolReservationHandoffTest {
    @Test
    void keepingAClosedOrSpentReservationDoesNotRetainTheMailer() throws Exception {
        final MailerImpl mailer = mock(MailerImpl.class);
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final var operations = new MailSendOperations(mock(OperationalConfig.class));
        when(mailer.operations()).thenReturn(operations);
        when(mailer.requireAdmission()).thenReturn(admission);
        final var request = new SendReservationBuilderImpl(mailer);
        try {
            final SendReservation unused = request.reserveIfAvailable().orElseThrow();
            unused.close();
            assertThat(unused).hasAllNullFieldsOrProperties();

            final SendReservation used = request.reserveIfAvailable().orElseThrow();
            final var email = mock(Email.class);
            final var failure = new IllegalStateException("Unable to start submission");
            when(mailer.sendMailAsynchronously(same(email), any(MailSendAdmission.Place.class))).thenThrow(failure);
            assertThatThrownBy(() -> used.sendMail(email)).isSameAs(failure);
            assertThat(used).hasAllNullFieldsOrProperties();
            assertThat(admission.hasCapacity()).isTrue();
        } finally {
            operations.shutdown().get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void everyUnsuccessfulRecheckGivesThePlaceBack() throws Exception {
        final MailerImpl mailer = mock(MailerImpl.class);
        final Mailer.Capacity capacity = mock(Mailer.Capacity.class);
        final MailSendAdmission admission = new MailSendAdmission(1, 0, MailSendRejectedException::new);
        final MailSendOperations operations = new MailSendOperations(mock(OperationalConfig.class));
        when(mailer.operations()).thenReturn(operations);
        when(mailer.requireAdmission()).thenReturn(admission);
        when(mailer.capacity()).thenReturn(capacity);
        when(mailer.supportsPoolCapacity()).thenReturn(true);
        final var request = new SendReservationBuilderImpl(mailer).withExpiry(Duration.ofSeconds(30));
        final RuntimeException inspectionFailure = new IllegalStateException("Pool closed during inspection");
        when(capacity.hasPoolCapacity())
                .thenReturn(true)
                .thenAnswer(call -> {
                    assertThat(admission.reservedCount()).isOne();
                    return false;
                })
                .thenReturn(true)
                .thenThrow(inspectionFailure)
                .thenReturn(true);
        try {
            assertThat(request.reserveIfPoolHasRoom()).isEmpty();
            assertThat(admission.hasCapacity()).isTrue();
            assertThatThrownBy(request::reserveIfPoolHasRoom).isSameAs(inspectionFailure);
            assertThat(admission.hasCapacity()).isTrue();
            assertThat(operations.timers().getQueue()).isEmpty();
            assertThat(request.withExpiry(Duration.ofNanos(1)).reserveIfPoolHasRoom()).isEmpty();
            assertThat(admission.hasCapacity()).isTrue();
        } finally {
            operations.shutdown().get(3, TimeUnit.SECONDS);
        }
    }
}
