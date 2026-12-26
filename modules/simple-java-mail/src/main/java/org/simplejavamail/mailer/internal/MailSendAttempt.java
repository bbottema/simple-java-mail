package org.simplejavamail.mailer.internal;

import lombok.AccessLevel;
import lombok.Builder;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;
import org.simplejavamail.internal.telemetry.MailSendTelemetryReport;
import org.simplejavamail.mailer.internal.MailSendReportingWarnings.Detail;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.Objects.requireNonNull;

/**
 * Tracks the observable state of one logical email send attempt without exposing the email or transport lifecycle publicly.
 */
@ApiStatus.Internal
public final class MailSendAttempt {

	@Nullable private final MailSendObserverNotifier notifier;
	@Nullable private final UUID observationId;
	@Nullable private MailSendHandlers generatedHandlers;
	private final boolean observesResults;
	@Nullable private final MailSubmissionImpl.Snapshot submissionOutcome;
	@Nullable private final MailSendProgressRecorder progress;
	@Nullable private final MailSendTelemetryRecorder telemetry;
	@Nullable private final String initialMessageId;
	@Nullable private final Instant requestedAt;
	private boolean loggingOnly;
	@Nullable private SubmissionEvidence evidence;
	@NotNull private final MailSendDiagnosticsRecorder diagnostics;
	@Nullable private Instant readyAt;
	@Nullable private Instant startedAt;
	@Nullable private AsyncQueueRejectionReason admissionRejectionReason;
	@Nullable private Email effectiveEmail;
	private final AtomicBoolean completed = new AtomicBoolean();
	@Nullable private MailSendControl control;

	@Builder(access = AccessLevel.PACKAGE)
	private MailSendAttempt(@Nullable final MailSendObserverNotifier notifier, @Nullable final UUID observationId,
			@Nullable final MailSendHandlers generatedHandlers,
			@Nullable final String initialMessageId,
			@Nullable final Instant requestedAt,
			@Nullable final Long requestedAtNanos,
			final boolean loggingOnly, @Nullable final MailSendControl control, @Nullable final MailSubmissionImpl.Snapshot submissionOutcome) {
		this.notifier = notifier;
		this.submissionOutcome = submissionOutcome;
		this.initialMessageId = initialMessageId;
		this.requestedAt = requestedAt;
		this.loggingOnly = loggingOnly;
		this.control = control;
		this.observationId = observationId;
		this.generatedHandlers = generatedHandlers;
		this.observesResults = notifier != null && notifier.observesResults(generatedHandlers);
		this.progress = notifier == null || requestedAtNanos == null ? null
				: notifier.progressRecorder(observationId, initialMessageId, generatedHandlers, requestedAtNanos);
		this.telemetry = notifier == null ? null : MailSendTelemetryRecorder.begin(notifier.captureTelemetryContext(), observationId,
				requireNonNull(requestedAt, "requestedAt"));
		this.diagnostics = notifier == null ? MailSendDiagnosticsRecorder.unobserved()
				: notifier.diagnosticsRecorder(observesResults, progress, telemetry, requestedAtNanos);
		if (loggingOnly) {
			diagnostics.useLoggingOnly();
		}
	}

	@NotNull
	static MailSendAttempt unobserved() {
		return builder().build();
	}

	void prepared(@NotNull final Email email) {
		if (notifier == null) {
			return;
		}
		effectiveEmail = email;
		diagnostics.updateProgressMessageId(email);
		diagnostics.prepared();
	}

	void readyForAdmission() {
		if (notifier != null) {
			readyAt = Instant.now();
			diagnostics.readyForAdmission();
		}
	}

	void admissionRejected(@NotNull final AsyncQueueRejectionReason reason) {
		admissionRejectionReason = reason;
	}

	void preparationStarted() {
		leavingDestination();
		diagnostics.startPreparation();
	}

	void leavingDestination() {
		// A failed destination's template may have supplied an ID the next destination never sees.
		effectiveEmail = null;
		diagnostics.effectiveMessageId(null);
	}

	/** Record the destination-specific operational mode that determines what this attempt actually does. */
	void selectedSendingMode(final boolean loggingOnly) {
		this.loggingOnly = loggingOnly;
	}

	@NotNull
	public MailSendDiagnosticsRecorder diagnostics() {
		return diagnostics;
	}

	/** Unobserved sends still need the current receipt for a stop or a retry. */
	SubmissionEvidence submissionEvidence() {
		if (evidence == null) {
			evidence = new SubmissionEvidence();
		}
		return evidence;
	}

	@Nullable
	public MailSubmissionReceipt previousRefusalReceipt() {
		return evidence == null || evidence.lastRefusal() == null ? null : evidence.receipt();
	}

	/** Enter once, after adapter selection, compatibility checks, cancellation and allowance commitment. */
	public void submissionInvoked(final boolean customMailer) {
		// A CustomMailer is an opaque callback. Its exception can describe a nested send.
		if (!customMailer) {
			submissionEvidence().providerInvoked();
		}
		diagnostics.submissionInvoked(customMailer);
	}

	public void submissionReturned(final MailSubmissionReceipt receipt, final boolean successful) {
		submissionEvidence().capture(receipt);
		diagnostics.submissionReturned(receipt, successful);
	}

	public void submissionFailed(final Throwable failure) {
		final MailSubmissionReceipt invocationReceipt = evidence == null ? null : evidence.providerFailed(failure);
		diagnostics.submissionFailed(failure, invocationReceipt);
	}

	/** A stop wrapper belongs to this send even when application code propagated another send's exception. */
	public RuntimeException translateSubmissionFailure(final MailSendControl control, final RuntimeException failure) {
		return control.translateFailure(failure, evidence == null ? null : evidence.receipt());
	}

	/** Logging and custom delivery can produce a receipt without an SMTP response. */
	void preparedReceipt(final MailSubmissionReceipt receipt) {
		submissionEvidence().capture(receipt);
		diagnostics.receiptProduced(receipt);
	}

	boolean observesTelemetry() {
		return telemetry != null;
	}

	@Nullable
	MailSendTelemetryBridge.Scope attachTelemetry() {
		return telemetry == null ? null : telemetry.attach();
	}

	void attachControl(@NotNull final MailSendControl control) {
		this.control = control;
	}

	void started() {
		if (notifier != null) {
			startedAt = Instant.now();
			diagnostics.started();
		}
	}

	void completeSuccessfully(@NotNull final MailSubmissionReceipt submissionReceipt) {
		complete(true, submissionReceipt, null);
	}

	void completeWithFailure(@NotNull final Throwable failure) {
		complete(false, evidence == null ? null : evidence.receipt(), failure);
	}

	private void complete(final boolean successful,
			@Nullable final MailSubmissionReceipt submissionReceipt,
			@Nullable final Throwable failure) {
		if (!completed.compareAndSet(false, true)) {
			return;
		}
		final MailSendHandlers completedHandlers = generatedHandlers;
		generatedHandlers = null;
		final MailSendOutcome outcome;
		try {
			if (notifier == null) {
				return;
			}
			outcome = finishReporting(successful, submissionReceipt, failure);
		} finally {
			effectiveEmail = null;
			if (evidence != null) {
				evidence.clear();
			}
		}
		if (outcome == null) {
			return;
		}
		if (submissionOutcome != null) {
			submissionOutcome.record(outcome);
		}
		if (observesResults) {
			try (MailSendControl.DeadlinePause ignored = control == null ? null : control.pauseDeadline()) {
				notifier.notifyCompletion(outcome, completedHandlers);
			}
		}
	}

	@Nullable
	private MailSendOutcome finishReporting(final boolean successful,
			@Nullable final MailSubmissionReceipt submissionReceipt, @Nullable final Throwable failure) {
		// Freeze the operation's own facts before consulting any optional detail. Never reconstruct
		// the receipt from a thrown exception, which may have come from an unrelated send.
		final var outcome = observesResults || submissionOutcome != null ? MailSendOutcomeImpl.builder() : null;
		if (outcome != null) {
			outcome.observationId(observationId)
					.initialMessageId(initialMessageId)
					.requestedAt(requireNonNull(requestedAt, "requestedAt"))
					.readyAt(readyAt)
					.startedAt(startedAt)
					.admissionRejectionReason(admissionRejectionReason)
					.successful(successful)
					.loggingOnly(loggingOnly)
					.submissionReceipt(submissionReceipt)
					.failure(failure);
		}
		final String effectiveId = effectiveMessageId(submissionReceipt);
		finishProgress(effectiveId);
		final MailSendDiagnostics report = observesResults ? finishDiagnostics(successful) : null;
		final Instant completedAt = Instant.now();
		if (telemetry != null) {
			telemetry.complete(telemetryReport(successful, submissionReceipt, failure));
		}
		diagnostics.reportMissingDetails(notifier.warnings, observationId);
		if (outcome == null) {
			return null;
		}
		return outcome.effectiveMessageId(effectiveId)
				.completedAt(completedAt)
				.diagnostics(report)
				.build();
	}

	@Nullable
	private String effectiveMessageId(@Nullable final MailSubmissionReceipt submissionReceipt) {
		try {
			final String submittedId = submissionReceipt == null ? null : submissionReceipt.getEmailId();
			return submittedId != null || effectiveEmail == null ? submittedId : effectiveEmail.getId();
		} catch (RuntimeException unavailableId) {
			notifier.warnings.unavailable(Detail.MESSAGE_ID, observationId);
			return null;
		}
	}

	private void finishProgress(@Nullable final String effectiveId) {
		if (progress != null) {
			progress.finish(effectiveId);
			if (progress.publicationFailed()) {
				notifier.warnings.unavailable(Detail.PROGRESS, observationId);
			}
		}
	}

	@Nullable
	private MailSendDiagnostics finishDiagnostics(final boolean successful) {
		try {
			return diagnostics.finish(successful);
		} catch (RuntimeException unavailableTimings) {
			notifier.warnings.unavailable(Detail.DIAGNOSTICS, observationId);
			return null;
		}
	}

	private MailSendTelemetryReport telemetryReport(final boolean successful,
			@Nullable final MailSubmissionReceipt receipt, @Nullable final Throwable failure) {
		try {
			return diagnostics.telemetryReport(successful, loggingOnly, receipt, failure);
		} catch (RuntimeException unavailableDetails) {
			// The integration still owns a live span and must finish its active-send count.
			notifier.warnings.unavailable(Detail.TELEMETRY, observationId);
			return MailSendTelemetryReport.builder()
					.successful(successful)
					.loggingOnly(loggingOnly)
					.submissionStatus(diagnostics.reportedStatus(receipt))
					.failure(failure)
					.build();
		}
	}
}
