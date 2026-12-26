package org.simplejavamail.mailer.internal;

import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MailSendDiagnosticsRecorderTest {
	@Test
	void aBrokenConnectionStepCannotPreventTheNextDestinationOrPublishAPartialRoute() {
		final AtomicLong clock = new AtomicLong(100);
		final var recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.skippedConnection("first", "one.example.test", 587, "Recheck pending");
		recorder.beginConnectionStep("second", "two.example.test", 587);
		clock.set(90);
		recorder.failedConnectionStep("Refused");
		clock.set(120);
		recorder.beginConnectionStep("third", "three.example.test", 587);
		recorder.connectionAcquired(transport("three.example.test", 587));

		final var result = recorder.finish(true);
		assertThat(result.getConnectionHistory()).isEmpty();
		assertThat(result.getOmittedConnectionSteps()).isZero();
		assertThat(result.getSmtpHost()).isEqualTo("three.example.test");
	}

	@Test
	void aBrokenSkipExplanationDoesNotPreventTheNextDestination() {
		final var recorder = new MailSendDiagnosticsRecorder(() -> 0);
		recorder.skippedConnection("unavailable", null, null, " ");
		recorder.connectionAcquired(transport("selected.example.test", 587));
		assertThat(recorder.finish(true).getSmtpHost()).isEqualTo("selected.example.test");
	}

	@Test
	void replacementWithoutEndpointMetadataDoesNotRetainEarlierConnectionFacts() {
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(() -> 0);
		recorder.connectionAcquired(transport("first.example.test", 2525));
		recorder.connectionAcquired(mock(Transport.class));
		final MailSendDiagnostics report = recorder.finish(true);
		assertThat(report.getSmtpHost()).isNull();
		assertThat(report.getSmtpPort()).isNull();
	}
	@Test
	void providerSentinelCodesDoNotBecomeDiagnosticFailuresOrFakeReplyFacts() {
		final AtomicLong clock = new AtomicLong();
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.enableSubmissionHistory();
		recorder.startSubmission();
		recorder.submissionInvoked();
		final MailSubmissionReceipt receipt = MailSubmissionReceiptImpl.builder()
			.emailId(null)
			.smtpResponse(new SmtpServerResponse(-1, "EOF"))
			.submittedAt(Instant.EPOCH)
			.status((new SmtpServerResponse(-1, "EOF")).isPositiveCompletionReply() ? MailSubmissionStatus.ACCEPTED : MailSubmissionStatus.REJECTED)
			.recipientResults(Collections.emptyList())
			.retryDisposition((new SmtpServerResponse(-1, "EOF")).isPositiveCompletionReply() ? MailRetryDisposition.DO_NOT_RETRY : MailRetryDisposition.CALLER_POLICY_REQUIRED)
			.build();
		recorder.receiptProduced(receipt);
		recorder.submissionStep(1, receipt, null, false);
		assertThat(recorder.finish(true).getSubmissionHistory().get(0).getSmtpReplyCode()).isNull();
	}
	@Test
	void retryWaitAndActualInvocationHistoryAccumulateWithBoundedRetention() {
		final AtomicLong clock = new AtomicLong();
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.enableSubmissionHistory();
		for (int attempt = 1; attempt <= 80; attempt++) {
			recorder.startSubmission();
			recorder.submissionInvoked();
			clock.addAndGet(5);
			final MailSubmissionReceipt accepted = receipt();
			recorder.receiptProduced(accepted);
			recorder.submissionStep(attempt, accepted, attempt == 80 ? null : Duration.ofNanos(10), false);
			if (attempt != 80) {
				recorder.startRetryWait();
				clock.addAndGet(10);
				recorder.retryWaitCompleted();
			}
		}
		final MailSendDiagnostics report = recorder.finish(true);
		assertThat(report.getSubmission().getElapsed()).isEqualTo(Duration.ofNanos(400));
		assertThat(report.getRetryWait().getElapsed()).isEqualTo(Duration.ofNanos(790));
		assertThat(report.getSubmissionHistory()).hasSize(64);
		assertThat(report.getSubmissionHistory().get(62).getAttemptNumber()).isEqualTo(63);
		assertThat(report.getSubmissionHistory().get(63).getAttemptNumber()).isEqualTo(80);
		assertThat(report.getOmittedSubmissionSteps()).isEqualTo(16);
		assertThat(report.toString()).contains("Intermediate submissions omitted: 16");
	}
	@Test
	void historyRetainsFirst63AndLatestAndPreparationAccumulatesAcrossDestinations() {
		final AtomicLong clock = new AtomicLong();
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		for (int i = 0; i < 80; i++) {
			recorder.startPreparation();
			clock.addAndGet(2);
			recorder.prepared();
			recorder.beginConnectionStep("destination-" + i, null, null);
			clock.addAndGet(3);
			recorder.failedConnectionStep("Connection refused");
			recorder.continuingAfterConnectionFailure();
		}
		final MailSendDiagnostics report = recorder.finish(false);
		assertThat(report.getPreparation().getElapsed()).isEqualTo(Duration.ofNanos(160));
		assertThat(report.getConnectionHistory()).hasSize(64);
		assertThat(report.getConnectionHistory().get(62).getConfiguredName()).isEqualTo("destination-62");
		assertThat(report.getConnectionHistory().get(63).getConfiguredName()).isEqualTo("destination-79");
		assertThat(report.getOmittedConnectionSteps()).isEqualTo(16);
	}

	@Test
	void endpointLookupCannotExtendTheSuccessfulAcquisition() {
		final var clock = new AtomicLong();
		final var recorder = new MailSendDiagnosticsRecorder(clock::get);
		final var transport = mock(Transport.class);
		when(transport.getURLName()).thenAnswer(call -> {
			clock.addAndGet(7);
			return new URLName("smtp", "selected.example.org", 2525, null, null, null);
		});
		recorder.startConnectionAcquisition();
		recorder.beginConnectionStep("relay", "configured.example.org", 587);
		clock.addAndGet(2);
		recorder.connectionAcquired(transport);

		final var report = recorder.finish(true);
		assertThat(report.getElapsed()).isEqualTo(Duration.ofNanos(9));
		assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofNanos(2));
		assertThat(report.getConnectionHistory()).singleElement().satisfies(step -> {
			assertThat(step.getSmtpHost()).isEqualTo("selected.example.org");
			assertThat(step.getElapsed()).isEqualTo(Duration.ofNanos(2));
		});
	}

	@Test
	void failedConnectionHistoryStopsBeforeOrdinaryCleanup() {
		final var clock = new AtomicLong();
		final var recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.startConnectionAcquisition();
		recorder.beginConnectionStep("relay", "relay.example.org", 587);
		clock.set(Duration.ofSeconds(2).toNanos());
		recorder.failed();
		recorder.startCleanup();
		clock.addAndGet(Duration.ofSeconds(7).toNanos());
		recorder.cleanupCompleted();

		final var report = recorder.finish(false);
		assertThat(report.getElapsed()).isEqualTo(Duration.ofSeconds(9));
		assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofSeconds(2));
		assertThat(report.getCleanup().getElapsed()).isEqualTo(Duration.ofSeconds(7));
		assertThat(report.getConnectionHistory()).singleElement().satisfies(step -> {
			assertThat(step.isConnectionAcquired()).isFalse();
			assertThat(step.getExplanation()).isNotBlank();
			assertThat(step.getElapsed()).isEqualTo(Duration.ofSeconds(2));
		});
	}

	@Test
	void failoverKeepsEachStepSeparateFromSelectionAndCleanup() {
		final var clock = new AtomicLong();
		final var recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.waitingForPool();
		clock.addAndGet(3);
		recorder.startPreparation();
		recorder.prepared();
		recorder.startConnectionAcquisition();
		recorder.beginConnectionStep("first", "a.example.org", 587);
		clock.addAndGet(2);
		recorder.failed();
		recorder.startCleanup();
		clock.addAndGet(7);
		recorder.cleanupCompleted();
		// Routing supplies the classified reason only after the previous scope has closed.
		clock.addAndGet(5);
		recorder.failedConnectionStep("Connection unavailable");
		recorder.continuingAfterConnectionFailure();
		recorder.startConnectionAcquisition();
		recorder.beginConnectionStep("second", "b.example.org", 587);
		clock.addAndGet(4);
		recorder.connectionAcquired(transport("b.example.org", 587));

		final var report = recorder.finish(true);
		assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofNanos(9));
		assertThat(report.getConnectionAcquisition().isFailureObservedHere()).isFalse();
		assertThat(report.getConnectionHistory()).hasSize(2);
		assertThat(report.getConnectionHistory().get(0).getExplanation()).isEqualTo("Connection unavailable");
		assertThat(report.getConnectionHistory().get(0).getElapsed()).isEqualTo(Duration.ofNanos(2));
		assertThat(report.getConnectionHistory().get(1).getElapsed()).isEqualTo(Duration.ofNanos(4));
	}

	@Test
	void rateWaitingIsSeparateFromSelectionAndAcquisition() {
		final AtomicLong clock = new AtomicLong();
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.prepared();
		recorder.started();
		recorder.startConnectionAcquisition();
		clock.set(5);
		recorder.startRateLimitWait();
		clock.set(45);
		recorder.rateLimitWaitCompleted();
		clock.set(48);
		recorder.startConnectionAcquisition();
		clock.set(58);
		recorder.connectionAcquired(transport("relay", 25));
		final MailSendDiagnostics report = recorder.finish(true);
		assertThat(report.getRateLimitWait().getElapsed()).isEqualTo(Duration.ofNanos(40));
		assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofNanos(15));
		assertThat(report.getElapsed()).isEqualTo(Duration.ofNanos(58));
	}

	@Test
	void usesMonotonicBoundariesWithOrchestrationGapsAndStopsBeforeNotification() {
		final AtomicLong clock = new AtomicLong(7);
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.useAsyncScheduling();
		recorder.readyForAdmission();
		clock.set(17);
		recorder.started();
		recorder.startPreparation();
		clock.set(37);
		recorder.prepared();
		clock.set(41);
		recorder.startConnectionAcquisition();
		clock.set(81);
		recorder.connectionAcquired(transport("selected.example", 2525));
		clock.set(101);
		recorder.startMimePreparation();
		clock.set(131);
		recorder.startSubmission();
		clock.set(191);
		recorder.receiptProduced(receipt());
		clock.set(201);
		recorder.startCleanup();
		clock.set(221);
		recorder.cleanupCompleted();
		clock.set(241);
		final MailSendDiagnostics report = recorder.finish(true);
		clock.set(1000000); // Application observer work cannot change the frozen report.
		assertThat(report.getElapsed()).isEqualTo(Duration.ofNanos(234));
		assertThat(recorder.telemetryReport(true, false, null, null).getElapsed()).isEqualTo(report.getElapsed());
		assertThat(report.getPreparation().getElapsed()).isEqualTo(Duration.ofNanos(20));
		assertThat(report.getScheduling().getElapsed()).isEqualTo(Duration.ofNanos(10));
		assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofNanos(40));
		assertThat(report.getMimePreparation().getElapsed()).isEqualTo(Duration.ofNanos(30));
		assertThat(report.getSubmission().getElapsed()).isEqualTo(Duration.ofNanos(60));
		assertThat(report.getCleanup().getElapsed()).isEqualTo(Duration.ofNanos(20));
		assertThat(report.getSmtpHost()).isEqualTo("selected.example");
		assertThat(report.getSmtpPort()).isEqualTo(2525);
	}

	@Test
	void elapsedSubtractionWorksAcrossMonotonicCounterWrap() {
		final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 5);
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.startPreparation();
		clock.set(Long.MIN_VALUE + 4);
		assertThat(recorder.finish(false).getPreparation().getElapsed()).isEqualTo(Duration.ofNanos(10));
	}

	@Test
	void cleanupCannotReplaceSubmissionFailureAndDoesNotInventAReceipt() {
		final AtomicLong clock = new AtomicLong();
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(clock::get);
		recorder.prepared();
		recorder.startConnectionAcquisition();
		recorder.connectionAcquired(transport("relay", -1));
		recorder.startSubmission();
		clock.set(10);
		recorder.failed();
		recorder.startCleanup();
		clock.set(25);
		recorder.failed();
		final MailSendDiagnostics report = recorder.finish(false);
		assertThat(report.getSubmission().isFailureObservedHere()).isTrue();
		assertThat(report.getSubmission().getElapsed()).isEqualTo(Duration.ofNanos(10));
		assertThat(report.getCleanup().isFailureObservedHere()).isFalse();
		assertThat(report.getCleanup().getElapsed()).isEqualTo(Duration.ofNanos(15));
		assertThat(report.getSmtpPort()).isNull();
	}

	@Test
	void preparationAndUnstartedSchedulingFailuresHaveDistinctLocations() {
		final MailSendDiagnosticsRecorder preparation = new MailSendDiagnosticsRecorder(() -> 0);
		preparation.useAsyncScheduling();
		preparation.readyForAdmission();
		preparation.started();
		preparation.startPreparation();
		assertThat(preparation.finish(false).getPreparation().isFailureObservedHere()).isTrue();
		final MailSendDiagnosticsRecorder scheduling = new MailSendDiagnosticsRecorder(() -> 0);
		scheduling.useAsyncScheduling();
		scheduling.readyForAdmission();
		final MailSendDiagnostics report = scheduling.finish(false);
		assertThat(report.getScheduling().getElapsed()).isEqualTo(Duration.ZERO);
		assertThat(report.getScheduling().isFailureObservedHere()).isTrue();
		assertThat(report.getSubmission().getElapsed()).isNull();
	}

	@Test
	void sharedScopeCanReportTimingWithoutTakingTransportOwnership() {
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(() -> 0L);
		recorder.useSharedConnection();
		recorder.prepared();
		recorder.started();
		recorder.connectionAcquired(transport("shared", 25));
		recorder.startMimePreparation();
		recorder.startSubmission();
		final MailSubmissionReceipt receipt = receipt();
		recorder.receiptProduced(receipt);
		recorder.startCleanup();
		final MailSendDiagnostics report = recorder.finish(true);
		assertThat(report.getSubmission().getElapsed()).isEqualTo(Duration.ZERO);
		assertThat(report.getConnectionAcquisition().getUnavailableReason()).asString().contains("outside");
		assertThat(report.getCleanup().getElapsed()).isNull();
	}

	@Test
	void endpointIsOptionalAndCannotBreakTheAttempt() {
		final Transport transport = mock(Transport.class);
		when(transport.getURLName()).thenThrow(new IllegalStateException("provider metadata unavailable"));
		final MailSendDiagnosticsRecorder recorder = new MailSendDiagnosticsRecorder(() -> 0);
		recorder.connectionAcquired(transport);
		assertThat(recorder.finish(true).getSmtpHost()).isNull();
	}

	@Test
	void unobservedRecorderRemainsStatelessAndDoesNotReadProviderMetadata() {
		final MailSendDiagnosticsRecorder recorder = MailSendDiagnosticsRecorder.unobserved();
		final Transport transport = mock(Transport.class);
		recorder.useAsyncScheduling();
		recorder.useSharedConnection();
		recorder.readyForAdmission();
		recorder.startPreparation();
		recorder.beginConnectionStep(null, null, null);
		recorder.failedConnectionStep("unobserved");
		recorder.skippedConnection(null, null, null, "unobserved");
		recorder.useLoggingOnly();
		recorder.useCustomMailer();
		recorder.useUnlimitedSending();
		recorder.startRateLimitWait();
		recorder.rateLimitWaitCompleted();
		recorder.prepared();
		recorder.started();
		recorder.startConnectionAcquisition();
		recorder.connectionAcquired(transport);
		recorder.startMimePreparation();
		recorder.startSubmission();
		recorder.receiptProduced(receipt());
		recorder.failed();
		recorder.startCleanup();
		recorder.cleanupCompleted();
		assertThat(recorder.finish(false)).isNull();
		verifyNoInteractions(transport);
	}

	private static Transport transport(final String host, final int port) {
		final Transport transport = mock(Transport.class);
		when(transport.getURLName()).thenReturn(new URLName("smtp", host, port, "/secret-path", "secret-user", "secret-password"));
		return transport;
	}

	private static MailSubmissionReceipt receipt() {
		return MailSubmissionReceiptImpl.builder()
			.emailId("message@example.org")
			.smtpResponse(null)
			.submittedAt(Instant.EPOCH)
			.status(MailSubmissionStatus.UNKNOWN)
			.recipientResults(Collections.emptyList())
			.retryDisposition(MailRetryDisposition.CALLER_POLICY_REQUIRED)
			.build();
	}
}
