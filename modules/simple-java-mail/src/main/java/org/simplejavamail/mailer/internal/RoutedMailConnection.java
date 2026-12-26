package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.spi.MailTransportResult;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.TransportRunner;

import java.util.List;
import java.util.concurrent.CompletionException;

/**
 * A deliberately retained batch/open connection and all participating Mailer lifetimes. No per-email observer owns this setup cost.
 * Sending and cleanup stay on the owning execution thread; ScopedMailSender guards access from application callbacks.
 */
final class RoutedMailConnection extends RoutedConnectionScope {

	private final SendingAllowance allowance;
	private final MailSendControl openingControl;

	RoutedMailConnection(final MailerImpl initiator, final MailerImpl destination, @Nullable final SelectedPoolTransport selected,
			final List<MailerImpl> stages, final MailSendControl control) {
		super(initiator, destination, stages, MailSendDiagnosticsRecorder.unobserved());
		openingControl = control;
		this.allowance = selected == null ? destination.sendingAllowance() : selected.getSendingAllowance();
		try {
			destination.validateSelectedDestination(control.isDeadlineEnabled());
		} catch (RuntimeException | Error failure) {
			closeAfterFailure(failure);
			throw failure;
		}
	}

	/** The batch iteration or pinned callback already protects every owner, including during provider calls. */
	MailSubmissionReceipt send(final Email original, final MailSendAttempt attempt, final MailSendControl control) {
		requireOpenScope();
		attempt.started();
		attempt.selectedSendingMode(selectedDestination.getOperationalConfig().isTransportModeLoggingOnly());
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		diagnostics.useSharedConnection();
		try {
			if (control != openingControl && selectedDestination.usesSmtpConnection()) {
				transport().requireUsableForNextEmail();
			}
			final Email prepared = prepareEmailForSelectedDestination(original, attempt, control);
			if (selectedDestination.getOperationalConfig().isTransportModeLoggingOnly()) {
				return sendLoggingOnly(prepared, control, attempt);
			}
			return sendWithSendingAllowance(prepared, control, attempt);
		} catch (MessagingException failure) {
			throw control.translateFailure(new MailerException(MailFailureKind.PREPARATION,
					"Couldn't send the email through the selected shared connection. Check the cause.", failure));
		} catch (RuntimeException failure) {
			throw attempt.translateSubmissionFailure(control, failure);
		}
	}

	private Email prepareEmailForSelectedDestination(final Email original, final MailSendAttempt attempt, final MailSendControl control) {
		attempt.preparationStarted();
		final Email prepared = initiator.prepareSelectedEmail(original, selectedDestination, routeStages);
		attempt.prepared(prepared);
		control.checkStopped();
		return prepared;
	}

	private MailSubmissionReceipt sendLoggingOnly(final Email prepared, final MailSendControl control, final MailSendAttempt attempt)
			throws MessagingException {
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		diagnostics.useLoggingOnly();
		diagnostics.startMimePreparation();
		final MimeMessage message = SessionBasedEmailToMimeMessageConverter.convertAndLogMimeMessage(selectedDestination.getSession(), prepared);
		control.checkStopped();
		final MailSubmissionReceipt result = TransportRunner.buildPreparedReceipt(prepared, TransportRunner.capturePreparedRecipients(prepared, message));
		attempt.preparedReceipt(result);
		return result;
	}

	private MailSubmissionReceipt sendWithSendingAllowance(final Email prepared, final MailSendControl control,
			final MailSendAttempt attempt) throws MessagingException {
		if (selectedDestination.usesSmtpConnection() && selectedDestination.getOperationalConfig().getMailSendRetryPolicy().isRetryEnabled()) {
			return sendWithRetries(prepared, control, attempt);
		}
		MailSubmissionReceipt receipt = null;
		try (SendingAllowance.Reservation reservation = EmailSendingAllowance.reserve(allowance, selectedDestination.getSession(), prepared, control, attempt.diagnostics())) {
			if (selectedDestination.getOperationalConfig().getCustomMailer() != null) {
				receipt = sendUsingCustomMailer(prepared, control, attempt, reservation);
				return receipt;
			}
			try (MailSendControl.Registration ignored = registerEmailAbort(control)) {
				receipt = transport().send(prepared, attempt, reservation, control);
				return receipt;
			}
		} catch (MessagingException | RuntimeException failure) {
			if (receipt != null) { throw new MailSendCleanupException("Individual send cleanup failed on the selected shared connection", failure, receipt); }
			throw failure;
		}
	}

	/**
	 * A batch already has a stop registration on its direct transport or pooled lease.
	 * A pinned callback finishes opening first, so each send needs its own registration.
	 */
	@Nullable
	private MailSendControl.Registration registerEmailAbort(final MailSendControl control) {
		return control == openingControl ? null : transport().registerEmailAbort(control);
	}

	private MailSubmissionReceipt sendWithRetries(final Email prepared, final MailSendControl control,
			final MailSendAttempt attempt) {
		final var retained = new RetainedMailSendRetry(this, transport(), allowance, control, attempt);
		try (MailSendRetryingSubmission retry = new MailSendRetryingSubmission(selectedDestination, prepared, control, attempt,
				initiator.replayBudget(), retained);
				MailSendControl.Registration ignored = registerEmailAbort(control)) {
			return retry.completeOnCurrentThread();
		}
	}

	private MailSubmissionReceipt sendUsingCustomMailer(final Email prepared, final MailSendControl control, final MailSendAttempt attempt,
			final SendingAllowance.Reservation reservation) throws MessagingException {
		final MailSendDiagnosticsRecorder diagnostics = attempt.diagnostics();
		diagnostics.useCustomMailer();
		diagnostics.startMimePreparation();
		final MimeMessage message = SessionBasedEmailToMimeMessageConverter.convertAndLogMimeMessage(selectedDestination.getSession(), prepared);
		diagnostics.updateProgressMessageId(prepared);
		control.checkStopped();
		final MailTransportResult recipients = TransportRunner.capturePreparedRecipients(prepared, message);
		TransportRunner.invokeCustomMailer(selectedDestination.getOperationalConfig(), selectedDestination.getSession(),
				prepared, message, attempt, reservation, control);
		final MailSubmissionReceipt result = TransportRunner.buildPreparedReceipt(prepared, recipients);
		attempt.preparedReceipt(result);
		return result;
	}

	@Override
	public void close() {
		try {
			super.close();
		} catch (MessagingException | CompletionException failure) {
			// Only the shared scope owns this disposal join. A callback failure stays primary, and
			// the already completed emails keep their individual receipts.
			throw new MailerException(MailFailureKind.CLEANUP,
					"Couldn't close the selected shared SMTP connection. Already submitted emails were not retried.", failure);
		}
	}
}
