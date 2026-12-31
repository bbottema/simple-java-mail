package org.simplejavamail.mailer.internal;

import jakarta.mail.Transport;
import jakarta.mail.URLName;
import lombok.Builder;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendConnectionStep;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendMeasurement;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.MailSendSubmissionStep;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.internal.telemetry.MailSendTelemetryReport;
import org.simplejavamail.internal.util.SmtpDiagnosticText;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.MailSendReportingWarnings.Detail;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

/**
 * Measures one email's work for terminal results and telemetry, while forwarding stage changes to live progress.
 * Telemetry-only sends collect timings without retaining the public connection or submission histories.
 * The attempt retains submission evidence independently of these optional measurements.
 * Passed explicitly through send helpers; never attached to a Session or shared transport.
 * Admission hands it to execution or terminal completion through the operation's existing boundaries; they do not mutate it concurrently.
 */
public final class MailSendDiagnosticsRecorder {

	private static final MailSendDiagnosticsRecorder UNOBSERVED = new MailSendDiagnosticsRecorder(null);
	private static final String NOT_REACHED = "This part of the send was not reached.";
	private static final String SHARED_CONNECTION = "The shared connection is opened and closed outside this email's attempt.";
	/** Each history independently retains its first 63 steps and latest step; this limits reporting, never routing or retries. */
	private static final int MAX_RETAINED_HISTORY_STEPS = 64;

	@Nullable private final LongSupplier clock;
	@Nullable private final MailSendProgressRecorder progress;
	@Nullable private final MailSendTelemetryRecorder telemetry;
	private final boolean retainHistory;
	@Nullable private EnumSet<Detail> missingDetails;
	private final long requestedAt;
	private long terminalNanos;
	private boolean terminalCaptured;
	private boolean timingUnavailable;
	private final Measurement preparation;
	private final Measurement scheduling;
	private final Measurement rateLimitWait;
	private final Measurement connectionAcquisition;
	private final Measurement mimePreparation;
	private final Measurement submission;
	private final Measurement cleanup;
	private final Measurement retryWait;
	@Nullable private List<MailSendSubmissionStep> submissionHistory;
	private long omittedSubmissionSteps;
	private long submissionStepStarted;
	private long submissionStepElapsed;
	@Nullable private Measurement activeMeasurement;
	@Nullable private Measurement failureMeasurement;
	@Nullable private String smtpHost;
	@Nullable private Integer smtpPort;
	private boolean asynchronous;
	private boolean ownsCleanup;
	private boolean failureObserved;
	@Nullable private List<MailSendConnectionStep> connectionHistory;
	private boolean connectionHistoryUnavailable;
	private long omittedConnectionSteps;
	private long acquisitionAtStepStart;
	private boolean hasActiveConnectionStep;
	@Nullable private String connectionConfigurationName;
	@Nullable private String configuredConnectionHost;
	@Nullable private Integer configuredConnectionPort;

	/** Clock injection is internal and exists to test elapsed boundaries without timing-sensitive sleeps. */
	MailSendDiagnosticsRecorder(@Nullable final LongSupplier clock) {
		this(clock, null);
	}

	/** Existing orchestration boundaries forward progress independently; a progress-only send collects no diagnostic histories or measurements. */
	MailSendDiagnosticsRecorder(@Nullable final LongSupplier clock, @Nullable final MailSendProgressRecorder progress) {
		this(clock, progress, null, clock != null, null);
	}

	@Builder
	private MailSendDiagnosticsRecorder(@Nullable final LongSupplier clock, @Nullable final MailSendProgressRecorder progress,
			@Nullable final MailSendTelemetryRecorder telemetry, final boolean retainHistory, @Nullable final Long requestedAtNanos) {
		this.clock = clock;
		this.progress = progress;
		this.telemetry = telemetry;
		this.retainHistory = retainHistory;
		requestedAt = clock == null ? 0 : requestedAtNanos == null ? clock.getAsLong() : requestedAtNanos;
		preparation = measurement("preparation", NOT_REACHED);
		scheduling = measurement("scheduling", "This email has no separate asynchronous scheduling step.");
		rateLimitWait = measurement("rate_limit_wait", NOT_REACHED);
		connectionAcquisition = measurement("connection_acquisition", NOT_REACHED);
		mimePreparation = measurement("mime_preparation", NOT_REACHED);
		submission = measurement("submission", NOT_REACHED);
		cleanup = measurement("cleanup", NOT_REACHED);
		retryWait = measurement("retry_wait", "Automatic retries are not enabled for this send.");
	}

	/** An async handle can retain submission facts without starting timers or keeping histories. */
	@Nullable
	private Measurement measurement(final String phase, final String unavailableReason) {
		return clock == null ? null : new Measurement(phase, unavailableReason);
	}

	boolean retainsConnectionHistory() {
		return retainHistory && !connectionHistoryUnavailable;
	}

	private void unavailable(final Detail detail) {
		if (this == UNOBSERVED) {
			return;
		}
		if (missingDetails == null) {
			missingDetails = EnumSet.noneOf(Detail.class);
		}
		missingDetails.add(detail);
	}

	/** Keep application log appenders out of acquisition, submission and retry decisions. */
	void reportMissingDetails(final MailSendReportingWarnings warnings, final UUID observationId) {
		if (missingDetails != null) {
			missingDetails.forEach(detail -> warnings.unavailable(detail, observationId));
		}
	}

	@Nullable
	static Integer knownPort(@Nullable final Integer port) {
		return port != null && port >= 1 && port <= 65535 ? port : null;
	}

	/** Shared stateless fast path: every mutating method returns before reading the clock or writing fields. */
	@NotNull
	public static MailSendDiagnosticsRecorder unobserved() {
		return UNOBSERVED;
	}

	void useAsyncScheduling() {
		progressStage(MailSendProgressStage.WAITING_FOR_EXECUTION);
		if (clock != null) {
			asynchronous = true;
			scheduling.unavailableReason = NOT_REACHED;
		}
	}

	void readyForAdmission() {
		if (asynchronous) {
			start(scheduling);
		} else {
			finishActive();
		}
	}

	boolean observesPoolWait() {
		return clock != null || progress != null;
	}

	/** Count the wait as acquisition. The send only takes responsibility for cleanup once it starts acquiring a transport. */
	void waitingForPool() {
		progressStage(MailSendProgressStage.ACQUIRING_CONNECTION);
		start(connectionAcquisition);
	}

	void startPreparation() {
		progressStage(MailSendProgressStage.PREPARING);
		start(preparation);
	}

	void prepared() {
		finishActive();
	}

	void started() {
		finishActive();
	}

	void useSharedConnection() {
		if (clock != null) {
			connectionAcquisition.unavailableReason = SHARED_CONNECTION;
			cleanup.unavailableReason = SHARED_CONNECTION;
		}
	}

	void useLoggingOnly() {
		if (clock != null) {
			rateLimitWait.unavailableReason = "Logging-only mode consumes no sending allowance.";
			connectionAcquisition.unavailableReason = "Logging-only mode does not acquire an SMTP connection.";
			submission.unavailableReason = "Logging-only mode does not submit the email.";
			cleanup.unavailableReason = "Logging-only mode has no sending connection to release.";
			retryWait.unavailableReason = "Logging-only mode makes no SMTP attempts to retry.";
		}
	}

	void useCustomMailer() {
		if (clock != null) {
			connectionAcquisition.unavailableReason = "CustomMailer owns its connection setup inside its submission callback.";
			cleanup.unavailableReason = "CustomMailer owns its connection cleanup inside its submission callback.";
			retryWait.unavailableReason = "CustomMailer owns any retry decisions inside its callback.";
		}
	}

	/** Begins before proxy startup; TransportRunner can call it again without restarting the same measurement. */
	public void startConnectionAcquisition() {
		progressStage(MailSendProgressStage.ACQUIRING_CONNECTION);
		if (clock != null || progress != null) {
			ownsCleanup = true;
			start(connectionAcquisition);
		}
	}

	/** Reads the selected transport only. URLName's user/password/path are deliberately never copied or rendered. */
	public void connectionAcquired(@NotNull final Transport transport) {
		if (clock == null) {
			return;
		}
		finishActive();
		// A replacement provider can omit endpoint metadata. Do not carry the previous connection's facts into this invocation.
		smtpHost = null;
		smtpPort = null;
		try {
			final URLName endpoint = transport.getURLName();
			if (endpoint != null) {
				final String host = endpoint.getHost();
				smtpHost = host == null || host.isBlank() ? null : host;
				smtpPort = knownPort(endpoint.getPort());
			}
		} catch (Error failure) {
			throw failure;
		} catch (Throwable unavailableEndpoint) {
			// Optional provider metadata must not turn a successful acquisition into a failed send.
			smtpHost = null;
			smtpPort = null;
			unavailable(Detail.CONNECTION);
		}
		finishConnectionStep(true, null);
	}

	void beginConnectionStep(@Nullable final String configurationName, @Nullable final String host, @Nullable final Integer port) {
		if (retainsConnectionHistory()) {
			start(connectionAcquisition);
			acquisitionAtStepStart = acquisitionElapsedNanos();
			hasActiveConnectionStep = true;
			connectionConfigurationName = configurationName;
			configuredConnectionHost = host;
			configuredConnectionPort = knownPort(port);
		}
	}

	void failedConnectionStep(final String explanation) {
		finishConnectionStep(false, explanation);
	}

	private void finishConnectionStep(final boolean acquired, @Nullable final String explanation) {
		if (retainHistory && hasActiveConnectionStep) {
			final String host = acquired && smtpHost != null ? smtpHost : configuredConnectionHost;
			final Integer port = acquired && smtpPort != null ? smtpPort : configuredConnectionPort;
			final String name = connectionConfigurationName;
			final long elapsed = acquisitionElapsedNanos() - acquisitionAtStepStart;
			hasActiveConnectionStep = false;
			connectionConfigurationName = null;
			configuredConnectionHost = null;
			configuredConnectionPort = null;
			if (timingUnavailable) {
				return;
			}
			addConnectionStep(name, host, port, Duration.ofNanos(elapsed), acquired, explanation);
		}
	}

	/**
	 * Count just the acquisition intervals for this destination. A rate wait pauses the measurement.
	 * By the time we know the endpoint or failure reason, cleanup or reporting may already have taken time.
	 */
	private long acquisitionElapsedNanos() {
		final long current = activeMeasurement == connectionAcquisition ? readClock() - connectionAcquisition.startedAt : 0;
		return connectionAcquisition.elapsed + current;
	}

	void skippedConnection(final String configurationName, final String host, final Integer port, final String explanation) {
		if (retainsConnectionHistory()) {
			addConnectionStep(configurationName, host, knownPort(port), null, false, explanation);
		}
	}

	/** A remedied acquisition is history, not the failure location of a later terminal error. */
	void continuingAfterConnectionFailure() {
		clearFailureAttribution();
	}

	private void clearFailureAttribution() {
		if (clock != null) {
			failureMeasurement = null;
			failureObserved = false;
		}
	}

	private void addConnectionStep(@Nullable final String name, @Nullable final String host, @Nullable final Integer port,
			@Nullable final Duration elapsed, final boolean acquired, @Nullable final String explanation) {
		final MailSendConnectionStep step;
		try {
			step = MailSendConnectionStepImpl.builder()
					.configuredName(name)
					.smtpHost(host)
					.smtpPort(port)
					.connectionAttempted(elapsed != null)
					.connectionAcquired(acquired)
					.elapsed(elapsed)
					.explanation(explanation)
					.build();
		} catch (RuntimeException invalidStep) {
			// A gap would suggest that the route went straight from one destination to another.
			connectionHistoryUnavailable = true;
			connectionHistory = null;
			omittedConnectionSteps = 0;
			unavailable(Detail.CONNECTION);
			return;
		}
		if (connectionHistory == null) {
			connectionHistory = new ArrayList<>();
		}
		if (connectionHistory.size() < MAX_RETAINED_HISTORY_STEPS) {
			connectionHistory.add(step);
		} else {
			connectionHistory.set(MAX_RETAINED_HISTORY_STEPS - 1, step);
			omittedConnectionSteps++;
		}
	}

	public void startMimePreparation() {
		progressStage(MailSendProgressStage.PREPARING_MIME);
		start(mimePreparation);
	}

	void mimePrepared() {
		if (activeMeasurement == mimePreparation) {
			finishActive();
		}
	}

	void useUnlimitedSending() {
		if (clock != null) {
			rateLimitWait.unavailableReason = "No sending limit is configured for this destination.";
		}
	}

	void startRateLimitWait() {
		progressStage(MailSendProgressStage.WAITING_FOR_RATE_LIMIT);
		start(rateLimitWait);
	}

	/**
	 * Sample the attempt clock while the limiter records its decision. Its clock and the pool timeout
	 * can have different origins. Progress, reporting and any warning about a failed read happen later.
	 */
	long samplePoolTransition() {
		return clock == null ? 0 : readClock();
	}

	void startRateLimitWaitAt(final long rejoinedAt) {
		startAt(rateLimitWait, rejoinedAt);
		progressStage(MailSendProgressStage.WAITING_FOR_RATE_LIMIT);
	}

	void resumeConnectionAcquisitionAt(final long grantedAt) {
		startAt(connectionAcquisition, grantedAt);
		progressStage(MailSendProgressStage.ACQUIRING_CONNECTION);
	}

	void rateLimitWaitCompleted() {
		finishActive();
	}

	public void startSubmission() {
		if (this == UNOBSERVED) {
			return;
		}
		progressStage(MailSendProgressStage.SUBMITTING);
		start(submission);
	}

	/** History measures the invocation itself; resolver checks and rate commitment still belong to the broader submission measurement. */
	public void submissionInvoked() {
		submissionInvoked(false);
	}

	public void submissionInvoked(final boolean customMailer) {
		if (this == UNOBSERVED) {
			return;
		}
		if (progress != null) {
			progress.submissionInvoked();
		}
		if (clock != null && submissionHistory != null) {
			submissionStepStarted = readClock();
		}
		if (telemetry != null) {
			telemetry.submissionInvoked(customMailer);
		}
	}

	void enableSubmissionHistory() {
		if (retainHistory) {
			submissionHistory = new ArrayList<>();
			retryWait.unavailableReason = "This email did not need to wait for a retry.";
		}
	}

	/** A missing step would make a later retry delay appear to belong to the wrong invocation. */
	void discardSubmissionHistory() {
		if (this != UNOBSERVED) {
			submissionHistory = null;
			omittedSubmissionSteps = 0;
			unavailable(Detail.HISTORY);
		}
	}

	void submissionStep(final int attemptNumber, @Nullable final MailSubmissionReceipt receipt, @Nullable final Duration delay, final boolean failed) {
		if (clock == null || timingUnavailable || submissionHistory == null) { return; }
		appendSubmissionStep(createSubmissionStep(attemptNumber, receipt, delay));
		if (failed) {
			failureObserved = true;
			failureMeasurement = submission;
		}
	}

	private MailSendSubmissionStep createSubmissionStep(final int attemptNumber, @Nullable final MailSubmissionReceipt receipt,
			@Nullable final Duration delay) {
		final MailSubmissionStatus status = receipt == null ? MailSubmissionStatus.UNKNOWN : receipt.getStatus();
		final Integer code = receipt == null ? null : receipt.getSmtpResponse().map(response -> response.getReturnCode())
				.filter(value -> value >= 100 && value <= 599).orElse(null);
		return MailSendSubmissionStepImpl.builder()
			.attemptNumber(attemptNumber)
			.submissionStatus(status)
			.smtpReplyCode(code)
			.elapsed(Duration.ofNanos(submissionStepElapsed))
			.retryDelay(delay)
			.explanation(delay == null ? null : "Temporary refusal; the entire email can be submitted again safely.")
			.build();
	}

	private void appendSubmissionStep(final MailSendSubmissionStep step) {
		if (submissionHistory.size() < MAX_RETAINED_HISTORY_STEPS) { submissionHistory.add(step); }
		else { submissionHistory.set(MAX_RETAINED_HISTORY_STEPS - 1, step); omittedSubmissionSteps++; }
	}

	/** Keep intermediate receipt/history facts, but clear terminal failure attribution so a recovered send has no stale failure marker. */
	void continuingAfterSubmissionRefusal() {
		clearFailureAttribution();
	}

	/** Record a delay only after cleanup and bounded retry admission allow it, not merely because the SMTP refusal looked eligible. */
	void retryScheduled(final Duration delay) {
		if (clock == null || submissionHistory == null || submissionHistory.isEmpty()) { return; }
		final int latestIndex = submissionHistory.size() - 1;
		final MailSendSubmissionStep latest = submissionHistory.get(latestIndex);
		submissionHistory.set(latestIndex, MailSendSubmissionStepImpl.builder()
			.attemptNumber(latest.getAttemptNumber())
			.submissionStatus(latest.getSubmissionStatus())
			.smtpReplyCode(latest.getSmtpReplyCode())
			.elapsed(latest.getElapsed())
			.retryDelay(delay)
			.explanation("Temporary refusal; the entire email can be submitted again safely.")
			.build());
	}

	void startRetryWait() {
		progressStage(MailSendProgressStage.WAITING_TO_RETRY);
		start(retryWait);
	}
	void retryWaitCompleted() {
		if (activeMeasurement == retryWait) { finishActive(); }
	}

	/** End the active measurement and publish any effective ID before cleanup starts. */
	public void receiptProduced(@NotNull final MailSubmissionReceipt receipt) {
		if (this == UNOBSERVED) {
			return;
		}
		if (progress != null) {
			try {
				effectiveMessageId(receipt.getEmailId());
			} catch (RuntimeException unavailableId) {
				unavailable(Detail.MESSAGE_ID);
			}
		}
		finishSubmissionMeasurement();
	}

	private void finishSubmissionMeasurement() {
		if (clock != null && activeMeasurement != null) {
			final long endedAt = readClock();
			if (submissionHistory != null && activeMeasurement == submission) {
				submissionStepElapsed = endedAt - submissionStepStarted;
			}
			finishActive(endedAt);
		}
	}

	/** Invocation success and SMTP acceptance are distinct: an unsuccessful invocation can carry an UNKNOWN acceptance receipt. */
	public void submissionReturned(final MailSubmissionReceipt receipt, final boolean successful) {
		// Save the location before receipt capture finishes the active measurement. Ending telemetry must still retain the receipt's actual status.
		if (!successful) {
			recordFailureLocation();
		}
		receiptProduced(receipt);
		if (telemetry != null) {
			telemetry.submissionCompleted(successful, reportedStatus(receipt), null, safeSmtpHost(), smtpPort);
		}
	}

	/** Freeze the first observed failure before switching to cleanup, which can fail independently. */
	public void failed() {
		recordFailureLocation();
		if (telemetry != null) {
			telemetry.submissionCompleted(false, null, null, safeSmtpHost(), smtpPort);
		}
	}

	private void recordFailureLocation() {
		if (clock != null && !failureObserved) {
			failureObserved = true;
			failureMeasurement = activeMeasurement;
		}
	}

	/** Retains the actual operation failure only long enough to classify the active provider child; no exception text is exported. */
	void submissionFailed(final Throwable failure, @Nullable final MailSubmissionReceipt invocationReceipt) {
		// A translated negative result has already finished this measurement. An exception thrown
		// directly by the provider ends it here, before cleanup or a retry decision.
		if (clock != null && activeMeasurement == submission) {
			recordFailureLocation();
			finishSubmissionMeasurement();
		}
		if (telemetry != null) {
			telemetry.submissionCompleted(false, reportedStatus(invocationReceipt), failure, safeSmtpHost(), smtpPort);
		}
	}

	public void customSubmissionReturned() {
		if (telemetry != null) {
			telemetry.submissionCompleted(true, MailSubmissionStatus.UNKNOWN, null, null, null);
		}
	}

	@Nullable
	private String safeSmtpHost() {
		return smtpHost == null ? null : SmtpDiagnosticText.display(smtpHost);
	}

	/** Includes ordinary transport cleanup and subsequent proxy teardown; shared-scope cleanup is deliberately not measured here. */
	public void startCleanup() {
		if (ownsCleanup) {
			progressStage(MailSendProgressStage.CLEANING_UP);
			start(cleanup);
		}
	}

	void cleanupCompleted() {
		if (activeMeasurement == cleanup) {
			finishActive();
		}
	}

	/** Opens reporting authority for one provider operation; no scope or cancellation registration exists on the disabled path. */
	@Nullable
	public MailSendProgressScope openProgressScope(final boolean connectionSetup, final MailSendControl control) {
		if (progress == null) {
			return null;
		}
		final MailSendProgressScope scope = progress.openScope(connectionSetup);
		scope.observeCancellation(control);
		return scope;
	}

	void updateProgressMessageId(final Email email) {
		if (progress != null) {
			try {
				progress.effectiveMessageId(email.getId());
			} catch (RuntimeException unavailableId) {
				progress.effectiveMessageId(null);
				unavailable(Detail.MESSAGE_ID);
			}
		}
	}

	public void effectiveMessageId(@Nullable final String messageId) {
		if (progress != null) {
			progress.effectiveMessageId(messageId);
		}
	}

	private void progressStage(final MailSendProgressStage stage) {
		if (progress != null) {
			progress.stage(stage);
		}
	}

	@Nullable
	MailSendDiagnostics finish(final boolean successful) {
		if (!successful) {
			failedConnectionStep("Connection acquisition did not complete; see the outcome's failure for details.");
		}
		if (clock == null) {
			return null;
		}
		if (!successful) {
			failed();
		}
		final long completedAt = finishMeasurements();
		if (timingUnavailable) {
			return null;
		}
		final Measurement failurePoint = successful ? null : failureMeasurement;
		return MailSendDiagnosticsImpl.builder()
			.elapsed(Duration.ofNanos(completedAt - requestedAt))
			.preparation(preparation.snapshot(failurePoint))
			.scheduling(scheduling.snapshot(failurePoint))
			.connectionAcquisition(connectionAcquisition.snapshot(failurePoint))
			.mimePreparation(mimePreparation.snapshot(failurePoint))
			.submission(submission.snapshot(failurePoint))
			.cleanup(cleanup.snapshot(failurePoint))
			.smtpHost(smtpHost)
			.smtpPort(smtpPort)
			.rateLimitWait(rateLimitWait.snapshot(failurePoint))
			.connectionHistory(connectionHistory == null ? Collections.emptyList() : connectionHistory)
			.omittedConnectionSteps(omittedConnectionSteps)
			.retryWait(retryWait.snapshot(failurePoint))
			.submissionHistory(submissionHistory == null ? Collections.emptyList() : submissionHistory)
			.omittedSubmissionSteps(omittedSubmissionSteps)
			.build();
	}

	/** A lightweight supplied-data report, not a public diagnostics snapshot or a copy of its bounded histories. */
	MailSendTelemetryReport telemetryReport(final boolean successful, final boolean loggingOnly,
			@Nullable final MailSubmissionReceipt submissionReceipt, @Nullable final Throwable failure) {
		if (!successful) {
			// Telemetry-only sends do not build the public report, which normally captures unstarted or late terminal failures.
			recordFailureLocation();
		}
		final var report = MailSendTelemetryReport.builder()
			.successful(successful)
			.loggingOnly(loggingOnly)
			.submissionStatus(reportedStatus(submissionReceipt))
			.failure(failure);
		if (clock == null) {
			return report.build();
		}
		final long completedAt = finishMeasurements();
		if (timingUnavailable) {
			return report.build();
		}
		return report.failurePhase(successful || failureMeasurement == null ? null : failureMeasurement.phase)
			.elapsed(Duration.ofNanos(completedAt - requestedAt))
			.preparation(preparation.elapsedOrAbsent())
			.scheduling(scheduling.elapsedOrAbsent())
			.rateLimitWait(rateLimitWait.elapsedOrAbsent())
			.connectionAcquisition(connectionAcquisition.elapsedOrAbsent())
			.mimePreparation(mimePreparation.elapsedOrAbsent())
			.submission(submission.elapsedOrAbsent())
			.retryWait(retryWait.elapsedOrAbsent())
			.cleanup(cleanup.elapsedOrAbsent())
			.build();
	}

	@Nullable
	MailSubmissionStatus reportedStatus(@Nullable final MailSubmissionReceipt receipt) {
		try {
			return receipt == null ? null : receipt.getStatus();
		} catch (RuntimeException unavailableStatus) {
			unavailable(Detail.TELEMETRY);
			return null;
		}
	}

	// Once a time reading is missing, no further duration from this recorder is trustworthy.
	// Continue the send and suppress the incomplete timings at publication.
	private long readClock() {
		if (!timingUnavailable) {
			try {
				return clock.getAsLong();
			} catch (RuntimeException failedRead) {
				timingUnavailable = true;
			}
		}
		return requestedAt;
	}

	private long finishMeasurements() {
		if (!terminalCaptured) {
			terminalNanos = readClock();
			finishActive(terminalNanos);
			terminalCaptured = true;
			if (timingUnavailable) {
				unavailable(Detail.DIAGNOSTICS);
			}
		}
		return terminalNanos;
	}

	private void start(@Nullable final Measurement measurement) {
		if (clock != null && activeMeasurement != measurement) {
			startAt(measurement, readClock());
		}
	}

	private void startAt(@Nullable final Measurement measurement, final long now) {
		if (measurement == null) {
			return;
		}
		finishActive(now);
		measurement.start(now);
		activeMeasurement = measurement;
	}

	private void finishActive() {
		if (clock != null && activeMeasurement != null) {
			finishActive(readClock());
		}
	}

	private void finishActive(final long now) {
		if (activeMeasurement != null) {
			activeMeasurement.elapsed += now - activeMeasurement.startedAt;
			activeMeasurement = null;
		}
	}

	/** A fixed recorder field, not a configurable step or a second operation state machine. */
	private static final class Measurement {
		private final String phase;
		private String unavailableReason;
		private boolean reached;
		private long startedAt;
		private long elapsed;

		private Measurement(final String phase, final String unavailableReason) {
			this.phase = phase;
			this.unavailableReason = unavailableReason;
		}

		private void start(final long now) {
			reached = true;
			startedAt = now;
		}

		private MailSendMeasurement snapshot(@Nullable final Measurement failurePoint) {
			return MailSendMeasurementImpl.builder()
				.elapsed(reached ? Duration.ofNanos(elapsed) : null)
				.unavailableReason(reached ? null : unavailableReason)
				.failureObservedHere(this == failurePoint)
				.build();
		}

		@Nullable
		private Duration elapsedOrAbsent() {
			return reached ? Duration.ofNanos(elapsed) : null;
		}
	}
}
