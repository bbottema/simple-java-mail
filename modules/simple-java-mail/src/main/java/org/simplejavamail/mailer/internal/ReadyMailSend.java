package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

import java.util.List;

/** One governed email and its reserved destination resources. Submission happens only after the connection route has returned this owner. */
final class ReadyMailSend extends RoutedConnectionScope implements MailSendRetryingSubmission.Connection {

	private final MailSendAttempt attempt;
	private final MailSendControl control;
	private Email email;
	@Nullable private SendingAllowance.Reservation reservation;
	@Nullable private SelectedPoolTransport selected;

	private ReadyMailSend(final MailerImpl initiator, final MailerImpl destination, final List<MailerImpl> stages,
			final MailSendAttempt attempt, final MailSendControl control) {
		super(initiator, destination, stages, attempt.diagnostics());
		this.attempt = attempt;
		this.control = control;
	}

	static ReadyMailSend prepare(final MailerImpl initiator, final MailerImpl destination, @Nullable final SelectedPoolTransport selected,
			final List<MailerImpl> stages, final Email original, final MailSendAttempt attempt, final MailSendControl control) {
		attempt.preparationStarted();
		attempt.selectedSendingMode(destination.getOperationalConfig().isTransportModeLoggingOnly());
		final ReadyMailSend ready = new ReadyMailSend(initiator, destination, stages, attempt, control);
		ready.selected = selected;
		try {
			destination.validateSelectedDestination(control.isDeadlineEnabled());
			ready.email = initiator.prepareSelectedEmail(original, destination, stages);
			control.checkStopped();
			attempt.prepared(ready.email);
			ready.reserveAllowance(selected);
			return ready;
		} catch (RuntimeException | Error failure) {
			ready.closeAfterFailure(failure);
			throw failure;
		}
	}

	private void reserveAllowance(@Nullable final SelectedPoolTransport selected) {
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		if (selectedDestination.getOperationalConfig().isTransportModeLoggingOnly()) {
			diagnostics.useLoggingOnly();
			return;
		}
		try {
			reservation = EmailSendingAllowance.reserve(selected == null ? selectedDestination.sendingAllowance() : selected.getSendingAllowance(),
					selectedDestination.getSession(), email, control, diagnostics);
			if (selectedDestination.getOperationalConfig().getCustomMailer() != null) {
				diagnostics.useCustomMailer();
			}
		} catch (MessagingException failure) {
			throw new MailerException(MailFailureKind.PREPARATION, "Unable to resolve the delivery recipients before waiting for sending allowance. "
					+ "Check the email's recipient addresses and any custom To, Cc or Bcc headers; no message was submitted.", failure);
		}
	}

	@Override
	AcquiredMailTransport borrow(@Nullable final SelectedPoolTransport selected, final MailSendControl control,
			final PoolConnectionObserver observer) throws MessagingException {
		if (selected == null || !selected.getSendingAllowance().isEnabled()) {
			return super.borrow(selected, control, observer);
		}
		return new PoolAllowanceHandoff(selected, control, attempt.diagnostics(), System::nanoTime)
				.borrow(observer, java.util.Objects.requireNonNull(reservation));
	}

	MailSubmissionReceipt sendAndClose() {
		final MailSubmissionReceipt receipt;
		try {
			receipt = send();
		} catch (RuntimeException | Error failure) {
			// Suppress the original cleanup failure, without replacing the exception that actually ended the send.
			closeAfterFailure(failure);
			throw failure;
		}
		try {
			close();
		} catch (MessagingException | RuntimeException failure) {
			throw new MailSendCleanupException("The email was submitted, but finishing its connection cleanup failed. "
					+ "Check the cause and submission receipt before deciding whether to retry.", cleanupCause(failure), receipt);
		}
		return receipt;
	}

	boolean supportsAutomaticRetry() {
		return selectedDestination.usesSmtpConnection() && selectedDestination.getOperationalConfig().getMailSendRetryPolicy().isRetryEnabled();
	}

	MailSendRetryingSubmission retryingSubmission(final MailSendReplayBudget budget) {
		return new MailSendRetryingSubmission(selectedDestination, email, control, attempt, budget, this);
	}

	@Override
	public SendingAllowance.Reservation reserve(final Address[] recipients) throws MessagingException {
		if (reservation == null) {
			return EmailSendingAllowance.reserve(selected == null ? selectedDestination.sendingAllowance() : selected.getSendingAllowance(),
					recipients, control, attempt.diagnostics());
		}
		final SendingAllowance.Reservation initial = reservation;
		reservation = null;
		return initial;
	}

	@Override
	public void reacquire(final Address[] recipients) {
		// Waiting for allowance must never occupy an ordinary pooled connection.
		try {
			reservation = reserve(recipients);
		} catch (MessagingException failure) {
			throw new MailerException(MailFailureKind.CAPACITY, "Couldn't reserve sending allowance for this email's retry.", failure);
		}
		acquireConnection(selected, control, selectedDestination.connectionObserver());
		attempt.diagnostics().connectionAcquired(transport().getTransport());
	}

	@Override
	public RuntimeException retainSubmissionReceipt(final RuntimeException failure, final MailSubmissionReceipt receipt) {
		return selected == null ? failure : selected.retainSubmissionReceipt(failure, receipt);
	}

	@Override
	public void releaseAttempt() throws MessagingException {
		closeAttemptResources();
	}

	private MailSubmissionReceipt send() {
		requireOpenScope();
		return executeWithinOwners(() -> {
			try {
				final SendMailClosure closure = new SendMailClosure(selectedDestination.getOperationalConfig(), selectedDestination.getSession(), email,
						control, attempt, selectedDestination.usesSmtpConnection() ? transport() : null, reservation);
				closure.run();
				return closure.getReceipt();
			} catch (RuntimeException | Error failure) {
				attempt.diagnostics().failed();
				throw failure;
			}
		});
	}

	@Override
	void releaseReservation() {
		if (reservation != null) {
			final SendingAllowance.Reservation released = reservation;
			reservation = null;
			released.close();
		}
	}
}
