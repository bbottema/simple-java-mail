package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.Email;

/**
 * A place for one asynchronous email. For example, a billing service can hold a place while it signs
 * an invoice, leaving SMTP connections and sending allowance available to other senders.
 * <p>
 * Use a callback's grant on the callback thread before returning. To hold a place independently
 * of a callback, request a {@link SendReservation} through {@link Mailer.Async#sendReservation()}.
 *
 * @see CapacityListenerBuilder#onAdmissionGranted(java.util.function.Function)
 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
 */
public interface AdmissionGrant {
	/**
	 * Submit the email using the place you already have. The Mailer first generates the observation ID
	 * and creates any per-send handlers on your thread. Keep those hooks quick. The place can still
	 * expire during setup, even though the send deadline has yet to start.
	 * <p>
	 * The usual send deadline begins after setup, before admission. If your place expired or the
	 * Mailer closed admission, the returned handle reports a {@link MailSendRejectedException} with the reason.
	 *
	 * @param email the prepared email
	 * @return the same handle as {@link Mailer.Async#sendMail(Email)}, including the {@link MailSubmission#getOutcome() outcome} for this job
	 * @throws IllegalArgumentException if the email is null. The grant remains unused.
	 * @throws IllegalStateException if you already used or released the place, or use a callback grant
	 *         on another thread or after the callback returns
	 * @see AsyncQueueRejectionReason#RESERVATION_EXPIRED
	 * @see AsyncQueueRejectionReason#EXECUTOR_SHUT_DOWN
	 */
	@NotNull MailSubmission sendMail(@NotNull Email email);
}
