package org.simplejavamail.api.mailer;

/**
 * Use try-with-resources to hold a place while you prepare one email. If you find the outbox empty
 * or cannot generate the attachment, leaving the block gives another sender a turn.
 *
 * @see Mailer.Async#sendReservation()
 */
public interface SendReservation extends AdmissionGrant, AutoCloseable {
	/** Return an unused place. You can close it again safely, even after the email has started sending. */
	@Override
	void close();
}
