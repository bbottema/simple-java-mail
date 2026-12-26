package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import lombok.RequiredArgsConstructor;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

/** A retry borrows the same transport for every attempt. Its enclosing batch or callback owns disposal and cancellation. */
@RequiredArgsConstructor
final class RetainedMailSendRetry implements MailSendRetryingSubmission.Connection {
	private final MailSendOperations.Participants participants;
	private final AcquiredMailTransport transport;
	private final SendingAllowance allowance;
	private final MailSendControl control;
	private final MailSendAttempt attempt;

	static MailSubmissionReceipt send(final Session session, final Transport transport, final Email email,
			final SendingAllowance allowance, final MailSendControl control, final MailSendAttempt attempt) {
		return send(AcquiredMailTransport.borrowedForSending(session, transport), email, allowance, control, attempt);
	}

	static MailSubmissionReceipt send(final AcquiredMailTransport borrowed, final Email email,
			final SendingAllowance allowance, final MailSendControl control, final MailSendAttempt attempt) {
		final MailerImpl owner = MailerImpl.selectedOwner(borrowed.getSession());
		final var retained = new RetainedMailSendRetry(participant -> owner.operations() == participant, borrowed, allowance, control, attempt);
		try (var retry = new MailSendRetryingSubmission(owner, email, control, attempt, owner.replayBudget(), retained)) {
			return retry.completeOnCurrentThread();
		}
	}

	@Override
	public boolean retains(final MailSendOperations participant) {
		return participants.retains(participant);
	}

	@Override
	public AcquiredMailTransport transport() {
		return transport;
	}

	@Override
	public SendingAllowance.Reservation reserve(final Address[] recipients) throws MessagingException {
		return EmailSendingAllowance.reserve(allowance, recipients, control, attempt.diagnostics());
	}

	@Override
	public boolean canRetryAfter(final MailSubmissionReceipt receipt) {
		// SMTP 421 closes the connection. A retained scope cannot substitute another one.
		if (receipt.getSmtpResponse().filter(reply -> reply.getReturnCode() == 421).isPresent()) {
			return false;
		}
		// An adapter may have only the individual RCPT replies when the relay went away.
		return receipt.getRecipientResults().stream()
				.noneMatch(recipient -> recipient.getRcptResponse().filter(reply -> reply.getReturnCode() == 421).isPresent());
	}

	@Override
	public void reacquire(final Address[] recipients) {
		// Leave preflight to the provider. Calling isConnected() here could issue an extra NOOP.
	}

	@Override public void releaseAttempt() { /* Keep the same transport for the next attempt. */ }
	@Override public void close() { /* The enclosing scope still needs its transport. */ }
}
