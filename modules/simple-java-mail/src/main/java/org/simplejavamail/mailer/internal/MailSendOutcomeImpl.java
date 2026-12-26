package org.simplejavamail.mailer.internal;

import lombok.Builder;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static java.util.Objects.requireNonNull;

/** Library-owned immutable implementation of {@link MailSendOutcome}. */
@ApiStatus.Internal
public final class MailSendOutcomeImpl implements MailSendOutcome {

	private static final long serialVersionUID = 1L;
	@Nullable private final UUID observationId;

	@Nullable private final String initialMessageId;
	@Nullable private final String effectiveMessageId;
	@NotNull private final Instant requestedAt;
	@Nullable private final Instant readyAt;
	@Nullable private final Instant startedAt;
	@Nullable private final AsyncQueueRejectionReason admissionRejectionReason;
	@NotNull private final Instant completedAt;
	private final boolean successful;
	private final boolean loggingOnly;
	@Nullable private final MailSubmissionReceipt submissionReceipt;
	@Nullable private final Throwable failure;
	@Nullable private final MailSendDiagnostics diagnostics;

	/** Copies and validates the supplied observations; it performs no send work. */
	@Builder
	private MailSendOutcomeImpl(@Nullable final UUID observationId, @Nullable final String initialMessageId, @Nullable final String effectiveMessageId,
			@NotNull final Instant requestedAt, @Nullable final Instant readyAt, @Nullable final Instant startedAt, @NotNull final Instant completedAt,
			final boolean successful, final boolean loggingOnly, @Nullable final MailSubmissionReceipt submissionReceipt,
			@Nullable final AsyncQueueRejectionReason admissionRejectionReason, @Nullable final Throwable failure,
			@Nullable final MailSendDiagnostics diagnostics) {
		this.observationId = observationId;
		this.initialMessageId = initialMessageId;
		this.effectiveMessageId = effectiveMessageId;
		this.requestedAt = requireNonNull(requestedAt, "requestedAt");
		this.readyAt = readyAt;
		this.startedAt = startedAt;
		this.admissionRejectionReason = admissionRejectionReason;
		this.completedAt = requireNonNull(completedAt, "completedAt");
		this.successful = successful;
		this.loggingOnly = loggingOnly;
		this.submissionReceipt = submissionReceipt;
		this.failure = failure;
		this.diagnostics = diagnostics;
		validateTerminalState();
	}

	private void validateTerminalState() {
		if (successful && submissionReceipt == null) {
			throw new IllegalArgumentException("A successful mail send outcome requires a submission receipt");
		}
		if (successful && failure != null) {
			throw new IllegalArgumentException("A successful mail send outcome cannot contain a failure");
		}
		if (!successful && failure == null) {
			throw new IllegalArgumentException("An unsuccessful mail send outcome requires a failure");
		}
		if (startedAt != null && readyAt == null) {
			throw new IllegalArgumentException("A started mail send outcome requires a ready timestamp");
		}
		if (admissionRejectionReason != null) {
			if (startedAt != null || submissionReceipt != null) {
				throw new IllegalArgumentException("A send rejected at admission cannot have started or produced a receipt");
			}
			if (!(failure instanceof MailSendRejectedException) || ((MailSendRejectedException) failure).getReason() != admissionRejectionReason) {
				throw new IllegalArgumentException("The admission rejection reason must match the send's failure");
			}
		}
	}

	/** @see MailSendOutcome#getAdmissionRejectionReason() */
	@Override
	@Nullable
	public AsyncQueueRejectionReason getAdmissionRejectionReason() {
		return admissionRejectionReason;
	}

	/** @see MailSendOutcome#getObservationId() */
	@Override
	@Nullable
	public UUID getObservationId() {
		return observationId;
	}

	/** @see MailSendOutcome#getInitialMessageId() */
	@Override
	@Nullable
	public String getInitialMessageId() {
		return initialMessageId;
	}

	/** @see MailSendOutcome#getEffectiveMessageId() */
	@Override
	@Nullable
	public String getEffectiveMessageId() {
		return effectiveMessageId;
	}

	/** @see MailSendOutcome#getRequestedAt() */
	@Override
	@NotNull
	public Instant getRequestedAt() {
		return requestedAt;
	}

	/** @see MailSendOutcome#getReadyAt() */
	@Override
	@Nullable
	public Instant getReadyAt() {
		return readyAt;
	}

	/** @see MailSendOutcome#getStartedAt() */
	@Override
	@Nullable
	public Instant getStartedAt() {
		return startedAt;
	}

	/** @see MailSendOutcome#getCompletedAt() */
	@Override
	@NotNull
	public Instant getCompletedAt() {
		return completedAt;
	}

	/** @see MailSendOutcome#isSuccessful() */
	@Override
	public boolean isSuccessful() {
		return successful;
	}

	/** @see MailSendOutcome#isSuccessfulAndFullyAccepted() */
	@Override
	public boolean isSuccessfulAndFullyAccepted() {
		return successful && submissionReceipt != null && submissionReceipt.isFullyAcceptedForSubmission();
	}

	/** @see MailSendOutcome#isLoggingOnly() */
	@Override
	public boolean isLoggingOnly() {
		return loggingOnly;
	}

	/** @see MailSendOutcome#getSubmissionReceipt() */
	@Override
	@NotNull
	public Optional<MailSubmissionReceipt> getSubmissionReceipt() {
		return Optional.ofNullable(submissionReceipt);
	}

	/** @see MailSendOutcome#getFailure() */
	@Override
	@NotNull
	public Optional<Throwable> getFailure() {
		return Optional.ofNullable(failure);
	}

	/** @see MailSendOutcome#getDiagnostics() */
	@Override
	@NotNull
	public Optional<MailSendDiagnostics> getDiagnostics() {
		return Optional.ofNullable(diagnostics);
	}
}
