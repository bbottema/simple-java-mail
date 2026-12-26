package org.simplejavamail.mailer.internal;

import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.SendReservationBuilder;

import java.time.Duration;
import java.util.Optional;

import static java.util.Objects.requireNonNull;
import static org.simplejavamail.internal.util.Preconditions.verifyNonnull;

/** One acquisition per terminal call. A builder never holds a place on its own. */
final class SendReservationBuilderImpl implements SendReservationBuilder {
    private final MailerImpl mailer;
    private final MailSendAdmission admission;
    @Nullable private Duration expiry;

    SendReservationBuilderImpl(final MailerImpl mailer) {
        this.mailer = mailer;
        this.admission = mailer.requireAdmission();
    }

    /** @see SendReservationBuilder#withExpiry(Duration) */
    @Override
    public SendReservationBuilder withExpiry(final Duration expiry) {
        MailSendAdmission.positiveNanos(expiry, "Reservation expiry");
        this.expiry = expiry;
        return this;
    }

    /** @see SendReservationBuilder#resetExpiry() */
    @Override
    public SendReservationBuilder resetExpiry() {
        expiry = null;
        return this;
    }

    /** @see SendReservationBuilder#getExpiry() */
    @Override
    @Nullable
    public Duration getExpiry() {
        return expiry;
    }

    /** @see SendReservationBuilder#reserveIfAvailable() */
    @Override
    public Optional<SendReservation> reserveIfAvailable() {
        return reservationFor(tryToAcquirePlace());
    }

    /** @see SendReservationBuilder#reserveIfPoolHasRoom() */
    @Override
    public Optional<SendReservation> reserveIfPoolHasRoom() {
        if (!mailer.supportsPoolCapacity()) {
            throw new IllegalStateException("This Mailer has no SMTP pool. Use reserveIfAvailable() to reserve a place "
                    + "on the Mailer alone, or use pooled SMTP with the batch module.");
        }
        // Avoid taking and returning a place on every poll of a full pool. A return can wake other dispatchers.
        if (!mailer.capacity().hasPoolCapacity()) {
            admission.requireOpen();
            return Optional.empty();
        }
        final MailSendAdmission.Place place = tryToAcquirePlace();
        if (place == null) {
            return Optional.empty();
        }
        return transferIfStillAvailable(place);
    }

    // The pool can fill during admission, and the place can expire while checking the pool.
    private Optional<SendReservation> transferIfStillAvailable(final MailSendAdmission.Place place) {
        boolean keepPlace = false;
        try {
            keepPlace = mailer.capacity().hasPoolCapacity() && place.isHeld();
            if (keepPlace) {
                return Optional.of(new Reservation(mailer, place));
            }
            admission.requireOpen();
            return Optional.empty();
        } finally {
            if (!keepPlace) {
                place.close();
            }
        }
    }

    @Nullable
    private MailSendAdmission.Place tryToAcquirePlace() {
        try {
            return acquirePlace(0);
        } catch (InterruptedException impossible) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("An immediate reservation cannot enter a timed wait", impossible);
        }
    }

    /** @see SendReservationBuilder#waitUpTo(Duration) */
    @Override
    public Optional<SendReservation> waitUpTo(final Duration wait) throws InterruptedException {
        return reservationFor(acquirePlace(MailSendAdmission.positiveNanos(wait, "Reservation wait")));
    }

    @Nullable
    private MailSendAdmission.Place acquirePlace(final long waitNanos) throws InterruptedException {
        final long expiryNanos = expiry == null ? 0 : expiry.toNanos();
        return admission.reserve(waitNanos, expiryNanos, mailer.operations().timers(), () -> true);
    }

    private Optional<SendReservation> reservationFor(@Nullable final MailSendAdmission.Place place) {
        return Optional.ofNullable(place).map(token -> new Reservation(mailer, token));
    }

    @RequiredArgsConstructor
    private static final class HeldReservation {
        private final MailerImpl mailer;
        private final MailSendAdmission.Place place;
    }

    private static final class Reservation implements SendReservation {
        @Nullable private HeldReservation unused;

        private Reservation(final MailerImpl mailer, final MailSendAdmission.Place place) {
            unused = new HeldReservation(mailer, place);
        }

        /** @see AdmissionGrant#sendMail(Email) */
        @Override
        @NotNull
        public MailSubmission sendMail(final Email email) {
            verifyNonnull(email);
            final HeldReservation claimed = take();
            if (claimed == null) {
                throw new IllegalStateException("This place has already been used or released. Reserve a new place for another email.");
            }
            try (MailSendAdmission.Place place = claimed.place) {
                return claimed.mailer.sendMailAsynchronously(email, place);
            }
        }

        /** @see SendReservation#close() */
        @Override
        public void close() {
            final HeldReservation claimed = take();
            if (claimed != null) {
                claimed.place.close();
            }
        }

        /** Transfer ownership before submitting work or returning its place to the gate. */
        @Nullable
        private synchronized HeldReservation take() {
            final HeldReservation claimed = unused;
            unused = null;
            return claimed;
        }
    }

    /** The handler sees only the grant. An escaped callback must not keep the Mailer or its place alive. */
    static final class CallbackGrant implements AdmissionGrant {
        @Nullable private volatile Thread thread = Thread.currentThread();
        @Nullable private Reservation reservation;

        CallbackGrant(final MailerImpl mailer, final MailSendAdmission.Place place) {
            reservation = new Reservation(mailer, place);
        }

        /** @see AdmissionGrant#sendMail(Email) */
        @Override
        @NotNull
        public MailSubmission sendMail(final Email email) {
            if (thread != Thread.currentThread()) {
                throw new IllegalStateException("Use this grant on the callback thread before the callback returns.");
            }
            return requireNonNull(reservation).sendMail(email);
        }

        // The invocation owns the actual place until the handler's result has been recorded.
        void retire() {
            thread = null;
            reservation = null;
        }
    }
}
