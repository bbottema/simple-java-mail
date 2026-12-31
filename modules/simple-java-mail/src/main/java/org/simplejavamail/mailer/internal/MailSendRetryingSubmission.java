package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.function.Consumer;

import static java.util.Objects.requireNonNull;

/** Owns replay content and retry scheduling decisions. Every turn uses the same destination and submission evidence. */
final class MailSendRetryingSubmission implements MailSendOperation.RetryingWork<MailSubmissionReceipt> {

	private static final Logger LOGGER = LoggerFactory.getLogger(MailSendRetryingSubmission.class);
	interface Connection extends AutoCloseable, MailSendOperations.Participants {
		AcquiredMailTransport transport();
		SendingAllowance.Reservation reserve(Address[] recipients) throws MessagingException;
		void reacquire(Address[] recipients);
		default boolean canRetryAfter(final MailSubmissionReceipt receipt) { return true; }
		default RuntimeException retainSubmissionReceipt(final RuntimeException failure, final MailSubmissionReceipt receipt) { return failure; }
		void releaseAttempt() throws MessagingException;
		@Override void close() throws MessagingException;
	}

	private final MailerImpl destination;
	private final MailSendRetryPolicy policy;
	private final MailSendControl control;
	private final MailSendAttempt sendAttempt;
	private final MailSendDiagnosticsRecorder diagnostics;
	private final MailSendReplayBudget budget;
	private final Connection connection;
	@Nullable private Email email;
	@Nullable private MailSendReplaySnapshot replay;
	private final SubmissionEvidence evidence;
	@Nullable private String messageId;
	@Nullable private String subject;
	private boolean closed;

	MailSendRetryingSubmission(final MailerImpl destination, final Email email, final MailSendControl control,
			final MailSendAttempt sendAttempt, final MailSendReplayBudget budget, final Connection connection) {
		this.destination = destination;
		this.email = email;
		this.control = control;
		this.sendAttempt = sendAttempt;
		this.diagnostics = sendAttempt.diagnostics();
		this.evidence = sendAttempt.submissionEvidence();
		this.budget = budget;
		this.connection = connection;
		policy = requireNonNull(destination.getOperationalConfig().getMailSendRetryPolicy(), "selected Mailer retry policy");
		this.diagnostics.enableSubmissionHistory();
	}

	@Override
	public boolean retains(final MailSendOperations participant) {
		return connection.retains(participant);
	}

	@Override
	public void forEachDelegate(final Consumer<MailSendOperations.Scope> action) {
		connection.forEachDelegate(action);
	}

	/** Ordinary turns expose this connection through MailSendOperation.retains. Retained sends stay in their outer scope. */
	@Override
	public MailSendOperation.RetryResult<MailSubmissionReceipt> execute() {
		try {
			control.checkStopped();
			if (replay == null) {
				prepareReplayOnce();
			} else {
				connection.reacquire(replay.prepared().getRecipients());
			}
			return invokeAndReleaseAttempt();
		} catch (MessagingException failure) {
			throw terminal(new MailerException(MailFailureKind.PREPARATION, "Couldn't prepare or finish this email's retry-enabled submission. "
					+ "No automatic retry was started for this failure.", failure));
		} catch (RuntimeException failure) {
			throw terminal(failure);
		}
	}

	private void prepareReplayOnce() throws MessagingException {
		diagnostics.connectionAcquired(connection.transport().getTransport());
		diagnostics.startMimePreparation();
		final PreparedMail prepared = SessionBasedEmailToMimeMessageConverter.convertAndLogPreparedMail(destination.getSession(), email);
		replay = MailSendReplaySnapshot.capture(connection.transport().getTransport(), prepared, budget, control);
		messageId = replay.prepared().getMimeMessage().getMessageID();
		subject = email.getSubject();
		email = null;
		diagnostics.mimePrepared();
	}

	private MailSendOperation.RetryResult<MailSubmissionReceipt> invokeAndReleaseAttempt() throws MessagingException {
		final PreparedMail prepared = replay.prepared();
		final AttemptCleanup cleanup = new AttemptCleanup();
		final SubmissionAttempt attempt;
		final SendingAllowance.Reservation reservation = connection.reserve(prepared.getRecipients());
		try {
			evidence.beginLookup();
			attempt = invokeProvider(prepared, reservation);
			cleanup.rememberSubmissionFailure(attempt.failure());
			recordProviderInvocation(attempt);
		} catch (RuntimeException | Error failure) {
			throw cleanup.recordFailure(failure);
		} finally {
			cleanup.release(reservation);
		}
		return attempt.finish(cleanup.successful);
	}

	/** The provider has already decided. An unavailable history cannot veto a retry or replace the receipt. */
	private void recordProviderInvocation(final SubmissionAttempt attempt) {
		if (evidence.enteredProvider()) {
			try {
				diagnostics.submissionStep(evidence.invocationCount(), evidence.receipt(), null, attempt.failure() != null);
			} catch (RuntimeException unavailableHistory) {
				diagnostics.discardSubmissionHistory();
			}
		}
	}

	private SubmissionAttempt invokeProvider(final PreparedMail prepared, final SendingAllowance.Reservation reservation) {
		try {
			return new Accepted(connection.transport().sendPrepared(prepared, messageId, subject, control, sendAttempt, reservation));
		} catch (MessagingException failure) {
			return new Failed(translateFailure(new MailerException(MailFailureKind.SUBMISSION, "The provider could not finish this submission. "
					+ "Check the cause; no automatic replay was started.", failure)));
		} catch (MailSubmissionException failure) {
			return classifyRefusal(failure);
		} catch (RuntimeException failure) {
			return new Failed(translateFailure(failure));
		} catch (Error failure) {
			return new Failed(failure);
		}
	}

	private SubmissionAttempt classifyRefusal(final MailSubmissionException failure) {
		// Adapter lookup may propagate a different email's refusal. Never retry on that evidence.
		if (!evidence.enteredProvider()) {
			return new Failed(translateFailure(failure));
		}
		evidence.refused(failure);
		try {
			if (canRetry(failure)) {
				// Select the delay now, but authorize replay only after both releases succeed.
				return new TemporaryRefusal(failure, MailSendRetryDelay.afterAttempt(policy, evidence.invocationCount()));
			}
		} catch (RuntimeException | Error classificationFailure) {
			if (classificationFailure != failure) {
				failure.addSuppressed(classificationFailure);
			}
		}
		return new Failed(translateFailure(failure));
	}

	private interface SubmissionAttempt {
		@Nullable Throwable failure();
		MailSendOperation.RetryResult<MailSubmissionReceipt> finish(boolean released);
	}

	private final class Accepted implements SubmissionAttempt {
		private final MailSubmissionReceipt receipt;

		private Accepted(final MailSubmissionReceipt receipt) {
			this.receipt = receipt;
		}

		@Override public Throwable failure() { return null; }

		@Override public MailSendOperation.RetryResult<MailSubmissionReceipt> finish(final boolean released) {
			if (evidence.invocationCount() > 1) {
				try {
					LOGGER.info("Automatic mail-send retry recovered after {} submission attempts.", evidence.invocationCount());
				} catch (RuntimeException ignored) {
					// The provider accepted this submission and cleanup finished.
				}
			}
			return MailSendOperation.RetryResult.completed(receipt);
		}
	}

	private class Failed implements SubmissionAttempt {
		private final Throwable failure;

		private Failed(final Throwable failure) {
			this.failure = failure;
		}

		@Override public Throwable failure() { return failure; }

		@Override public MailSendOperation.RetryResult<MailSubmissionReceipt> finish(final boolean released) {
			if (failure instanceof Error) { throw (Error) failure; }
			throw translateFailure((RuntimeException) failure);
		}
	}

	private final class TemporaryRefusal extends Failed {
		private final Duration delay;

		private TemporaryRefusal(final MailSubmissionException refusal, final Duration delay) {
			super(refusal);
			this.delay = delay;
		}

		@Override public MailSendOperation.RetryResult<MailSubmissionReceipt> finish(final boolean released) {
			if (!released) {
				return super.finish(false);
			}
			diagnostics.continuingAfterSubmissionRefusal();
			return MailSendOperation.RetryResult.retry(delay);
		}
	}

	/** Cleanup can fail independently of an earlier refusal. Both releases must still run. */
	private final class AttemptCleanup {
		@Nullable private Throwable primary;
		private boolean successful = true;

		private void rememberSubmissionFailure(@Nullable final Throwable failure) {
			primary = failure;
		}

		private RuntimeException recordFailure(final Throwable failure) {
			preserve(failure);
			if (primary instanceof Error) { throw (Error) primary; }
			return (RuntimeException) primary;
		}

		private void release(final SendingAllowance.Reservation reservation) {
			final boolean hadFailure = primary != null;
			try {
				connection.releaseAttempt();
			} catch (MessagingException | RuntimeException | Error failure) {
				successful = false;
				preserve(RoutedConnectionScope.cleanupCause(failure));
			} finally {
				try {
					reservation.close();
				} catch (RuntimeException | Error failure) {
					successful = false;
					preserve(failure);
				}
			}
			if (!hadFailure && !successful) {
				if (primary instanceof Error) { throw (Error) primary; }
				throw new MailSendCleanupException("The SMTP attempt finished, but its connection or sending-allowance cleanup failed. "
						+ "Check the submission receipt before deciding whether to retry; it was not submitted again.", primary,
						evidence.receipt());
			}
		}

		private void preserve(final Throwable failure) {
			if (primary == null) {
				primary = failure;
			} else if (primary != failure) {
				primary.addSuppressed(failure);
			}
		}
	}

	private boolean canRetry(final MailSubmissionException failure) {
		return hasAnotherInvocationAvailable()
				&& !isExecutionStopped()
				&& canReplayRefusal(failure);
	}

	private boolean hasAnotherInvocationAvailable() {
		return evidence.invocationCount() < policy.getMaximumAttempts();
	}

	private boolean isExecutionStopped() {
		return control.isStopRequested() || Thread.currentThread().isInterrupted();
	}

	private boolean canReplayRefusal(final MailSubmissionException failure) {
		return connection.canRetryAfter(failure.getSubmissionReceipt().orElseThrow()) && MailSendRetryEligibility.isTemporaryWholeMessageRefusal(failure);
	}

	private RuntimeException translateFailure(final RuntimeException failure) {
		return sendAttempt.translateSubmissionFailure(control, failure);
	}

	private RuntimeException terminal(final RuntimeException failure) {
		diagnostics.failed();
		final RuntimeException terminal = translateFailure(retainSubmissionReceipt(failure));
		return SubmissionEvidence.retainRefusalOnStop(terminal, evidence.lastRefusal(), control);
	}

	private void logRetry(final Duration delay) {
		try {
			if (evidence.invocationCount() == 1) {
				LOGGER.warn("Temporary SMTP refusal; retrying the same email after {} (at most {} attempts).", delay, policy.getMaximumAttempts());
			} else {
				LOGGER.debug("Temporary SMTP refusal on attempt {}; next retry after {}.", evidence.invocationCount(), delay);
			}
		} catch (RuntimeException ignored) {
			// A logging failure cannot veto an authorized retry.
		}
	}

	@Override @Nullable public RuntimeException lastFailure() { return evidence.lastRefusal(); }
	@Override public RuntimeException retainSubmissionReceipt(final RuntimeException failure) {
		final MailSubmissionReceipt latestReceipt = evidence.receipt();
		if (latestReceipt == null) { return failure; }
		if (failure instanceof ConnectionSetupFailure) { return ((ConnectionSetupFailure) failure).withSubmissionReceipt(latestReceipt); }
		if (failure instanceof MailerException) { return MailerException.withSubmissionReceipt(failure, latestReceipt); }
		return connection.retainSubmissionReceipt(failure, latestReceipt);
	}

	/** Retained scopes intentionally wait on their existing thread; ordinary asynchronous sends use the operation's parking boundary instead. */
	MailSubmissionReceipt completeOnCurrentThread() {
		MailSendOperation.RetryResult<MailSubmissionReceipt> result = execute();
		while (result.nextDelay != null) {
			waiting();
			awaitRetry(result.nextDelay, control);
			result = execute();
		}
		return result.value;
	}

	@Override public void waiting() { diagnostics.startRetryWait(); }
	@Override public void resumed() { diagnostics.retryWaitCompleted(); }
	@Override
	public void retryScheduled(final Duration delay) {
		try {
			diagnostics.retryScheduled(delay);
		} catch (RuntimeException unavailableHistory) {
			diagnostics.discardSubmissionHistory();
		}
		logRetry(delay);
	}
	@Override public void failed() { diagnostics.failed(); }

	@Override
	public void close() {
		if (closed) { return; }
		closed = true;
		try {
			connection.close();
		} catch (MessagingException | RuntimeException failure) {
			throw new MailSendCleanupException("Couldn't finish the retry-enabled send's connection cleanup. "
					+ "Check the retained submission facts before retrying.", RoutedConnectionScope.cleanupCause(failure), evidence.receipt());
		} finally {
			if (replay != null) { replay.close(); replay = null; }
			email = null;
		}
	}
}
