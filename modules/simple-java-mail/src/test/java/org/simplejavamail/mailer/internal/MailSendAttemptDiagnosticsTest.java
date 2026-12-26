package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MailSendAttemptDiagnosticsTest {
	@Test
	void aFailedMessageIdReadCannotBlockTheAttemptOrItsProgress() {
		final var email = mock(Email.class);
		when(email.getId()).thenThrow(new IllegalStateException("private message detail"));
		final var notifier = MailSendObserverNotifier.builder()
				.handlers(MailSendHandlers.builder().withProgressObserver(progress -> { }).build())
				.build();
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final var accepted = receipt();
		try {
			final var attempt = notifier.beginSubmission(email, snapshot);
			attempt.preparationStarted();
			attempt.prepared(email);
			attempt.completeSuccessfully(accepted);
			final var send = new MailSubmissionImpl(CompletableFuture.completedFuture(accepted), () -> { }, snapshot);
			final var outcome = send.getOutcome().join();
			assertThat(outcome.getInitialMessageId()).isNull();
			assertThat(outcome.getObservationId()).isNotNull();
			assertThat(outcome.getSubmissionReceipt()).containsSame(accepted);
			assertThat(outcome.isSuccessful()).isTrue();
		} finally {
			notifier.closeProgress();
		}
	}

	@Test
	void aFailurePublishingProgressCannotStopAdmissionOrChangeTheOutcome() {
		final var ticks = new AtomicLong();
		final var notifier = MailSendObserverNotifier.builder()
				.handlers(MailSendHandlers.builder().withProgressObserver(progress -> { }).build())
				.clock(() -> {
					if (ticks.incrementAndGet() > 1) {
						throw new IllegalStateException("unavailable progress clock");
					}
					return ticks.get();
				}).build();
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final MailSubmissionReceipt accepted = receipt();
		try {
			final var attempt = notifier.beginSubmission(mock(Email.class), snapshot);
			attempt.diagnostics().useAsyncScheduling();
			attempt.readyForAdmission();
			attempt.started();
			attempt.completeSuccessfully(accepted);
			final var send = new MailSubmissionImpl(CompletableFuture.completedFuture(accepted), () -> { }, snapshot);
			assertThat(send.getOutcome().join().getSubmissionReceipt()).containsSame(accepted);
		} finally {
			notifier.closeProgress();
		}
	}

	@Test
	void onlyUnexpectedMissingDetailsWarnOncePerKindAndInitiatingMailer() {
		final List<String> messages = new CopyOnWriteArrayList<>();
		final Logger logger = (Logger) LogManager.getLogger(MailSendReportingWarnings.class);
		final var sink = new AbstractAppender("mail-report-issues", null, null, false, Property.EMPTY_ARRAY) {
			@Override public void append(final LogEvent event) {
				assertThat(event.getThrown()).isNull();
				messages.add(event.getMessage().getFormattedMessage());
			}
		};
		sink.start();
		logger.addAppender(sink);
		try {
			final var receipt = mock(MailSubmissionReceipt.class);
			final var endpoint = mock(jakarta.mail.Transport.class);
			final var problem = new IllegalStateException("private provider text");
			final var owner = new MailSendObserverNotifier(outcome -> { }, false);
			final var ordinary = owner.beginAttempt(mock(Email.class));
			ordinary.diagnostics().connectionAcquired(endpoint);
			ordinary.completeSuccessfully(receipt);
			assertThat(messages).isEmpty();

			when(endpoint.getURLName()).thenThrow(problem);
			when(receipt.getEmailId()).thenThrow(problem);
			for (final var notifier : List.of(owner, owner, new MailSendObserverNotifier(outcome -> { }, false))) {
				final var attempt = notifier.beginAttempt(mock(Email.class));
				attempt.diagnostics().connectionAcquired(endpoint);
				attempt.completeSuccessfully(receipt);
			}
			assertThat(messages).hasSize(4);
			assertThat(messages).filteredOn(message -> message.contains("message ID")).hasSize(2);
			assertThat(messages).filteredOn(message -> message.contains("connection details")).hasSize(2);
			assertThat(messages).allSatisfy(message -> assertThat(message)
					.contains("observation").doesNotContain("private provider text", "null"));
		} finally {
			logger.removeAppender(sink);
			sink.stop();
		}
	}

	@Test
	void snapshotEndsBeforeObserverHandoffAndDeferredApplicationWork() {
		final AtomicLong clock = new AtomicLong(100);
		final List<Runnable> pending = new ArrayList<>();
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final AtomicLong beforeHandoff = new AtomicLong();
		final MailSendHandlers handlers = MailSendHandlers.builder().withResultObserver(outcomes::add, notification -> {
			beforeHandoff.set(clock.get());
			clock.addAndGet(1000000); // Even a slow executor is outside the attempt snapshot.
			pending.add(notification);
		}).build();
		final MailSendObserverNotifier notifier = MailSendObserverNotifier.builder()
				.handlers(handlers)
				.clock(clock::incrementAndGet)
				.loggingOnly(true)
				.build();
		final MailSendAttempt attempt = notifier.beginAttempt(mock(Email.class));
		attempt.readyForAdmission();
		attempt.prepared(mock(Email.class));
		attempt.started();
		attempt.diagnostics().startMimePreparation();
		final MailSubmissionReceipt receipt = receipt();
		attempt.preparedReceipt(receipt);
		attempt.completeSuccessfully(receipt);
		assertThat(outcomes).isEmpty();
		clock.addAndGet(1000000);
		pending.get(0).run();
		assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getElapsed())
				.isEqualTo(Duration.ofNanos(beforeHandoff.get() - 101));
		assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipt);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void exceptionReceiptsRequireAnActualProviderInvocation(final boolean invoked) {
		final MailSubmissionReceipt exceptionReceipt = receipt();
		final RuntimeException[] failures = {
				new MailSubmissionException("submission failed", new MessagingException(), exceptionReceipt),
				new MailSendCancelledException(null, exceptionReceipt),
				new MailSendTimeoutException(null, exceptionReceipt)
		};
		for (RuntimeException failure : failures) {
			final List<MailSendOutcome> outcomes = new ArrayList<>();
			final MailSendAttempt attempt = new MailSendObserverNotifier(outcomes::add, false).beginAttempt(mock(Email.class));
			attempt.readyForAdmission();
			attempt.started();
			attempt.prepared(mock(Email.class));
			attempt.diagnostics().startSubmission();
			if (invoked) {
				attempt.submissionInvoked(false);
			}
			attempt.submissionFailed(failure);
			attempt.completeWithFailure(failure);
			assertThat(outcomes.get(0).getFailure()).containsSame(failure);
			if (invoked) {
				assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(exceptionReceipt);
			} else {
				assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
			}
		}
	}

	@Test
	void anUnrelatedFailureDuringAdapterLookupKeepsOnlyTheCurrentAttemptsReceipt() {
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final var attempt = new MailSendObserverNotifier(null, false).beginSubmission(mock(Email.class), snapshot);
		final var events = attempt.diagnostics();
		final var refusal = receipt();
		events.startSubmission();
		attempt.submissionInvoked(false);
		attempt.submissionReturned(refusal, false);
		events.continuingAfterSubmissionRefusal();
		events.startSubmission();
		final var unrelated = new MailSubmissionException("Other email", new MessagingException(), receipt());
		attempt.submissionFailed(unrelated);
		attempt.completeWithFailure(unrelated);
		final var submission = new MailSubmissionImpl(CompletableFuture.failedFuture(unrelated), () -> { }, snapshot);
		final var outcome = submission.getOutcome().join();
		assertThat(outcome.getFailure()).containsSame(unrelated);
		assertThat(outcome.getSubmissionReceipt()).containsSame(refusal);
	}

	@Test
	void unavailableMessageIdCannotLoseTheReceiptOrLeaveTheOutcomePending() throws Exception {
		final IllegalStateException brokenObservation = new IllegalStateException("snapshot failed");
		final MailSubmissionReceipt accepted = mock(MailSubmissionReceipt.class);
		when(accepted.getEmailId()).thenThrow(brokenObservation);
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final var result = new CompletableFuture<MailSubmissionReceipt>();
		final var submission = new MailSubmissionImpl(result, () -> { }, snapshot);
		final var attempted = submission.getOutcome();
		final var attempt = new MailSendObserverNotifier(null, false).beginSubmission(mock(Email.class), snapshot);
		attempt.completeSuccessfully(accepted);
		result.complete(accepted);

		assertThat(submission.getCompletion().get(2, TimeUnit.SECONDS)).isSameAs(accepted);
		final var outcome = attempted.get(2, TimeUnit.SECONDS);
		assertThat(outcome.getEffectiveMessageId()).isNull();
		assertThat(outcome.isSuccessful()).isTrue();
		assertThat(outcome.getSubmissionReceipt()).containsSame(accepted);
		assertThat(outcome.getFailure()).isEmpty();
		assertThat(submission.getOutcome().get(2, TimeUnit.SECONDS)).isSameAs(outcome);
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void anEarlierReceiptSurvivesOnlyUntilTheNextProviderInvocation(final boolean invokedAgain) {
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final var attempt = new MailSendObserverNotifier(null, false).beginSubmission(mock(Email.class), snapshot);
		final var events = attempt.diagnostics();
		final var refusal = receipt();
		events.startSubmission();
		attempt.submissionInvoked(false);
		attempt.submissionReturned(refusal, false);
		events.continuingAfterSubmissionRefusal();
		events.startSubmission();
		if (invokedAgain) {
			attempt.submissionInvoked(false);
		}
		final var failure = new IllegalStateException("no new receipt");
		attempt.completeWithFailure(failure);
		final var submission = new MailSubmissionImpl(CompletableFuture.failedFuture(failure), () -> { }, snapshot);
		final var outcome = submission.getOutcome().join();
		assertThat(outcome.getFailure()).containsSame(failure);
		if (invokedAgain) {
			assertThat(outcome.getSubmissionReceipt()).isEmpty();
		} else {
			assertThat(outcome.getSubmissionReceipt()).containsSame(refusal);
		}
	}

	@Test
	void aHandleKeepsOnlySubmissionFactsWhenDiagnosticsAreDisabled() {
		final var snapshot = new MailSubmissionImpl.Snapshot();
		final var notifier = MailSendObserverNotifier.builder()
				.clock(() -> { throw new AssertionError("Unexpected diagnostics clock"); }).build();
		final var attempt = notifier.beginSubmission(mock(Email.class), snapshot);
		final MailSendDiagnosticsRecorder recorder = attempt.diagnostics();
		assertThat(recorder).isSameAs(MailSendDiagnosticsRecorder.unobserved());
		final var transport = mock(jakarta.mail.Transport.class);
		recorder.connectionAcquired(transport);
		recorder.startSubmission();
		attempt.submissionInvoked(false);
		final MailSubmissionReceipt receipt = receipt();
		attempt.submissionReturned(receipt, true);
		final var failure = new IllegalStateException("failed after submission");
		attempt.completeWithFailure(failure);
		final var submission = new MailSubmissionImpl(CompletableFuture.failedFuture(failure), () -> { }, snapshot);
		final MailSendOutcome outcome = submission.getOutcome().join();
		assertThat(outcome.getSubmissionReceipt()).containsSame(receipt);
		assertThat(outcome.getFailure()).containsSame(failure);
		assertThat(outcome.getDiagnostics()).isEmpty();
		assertThat(recorder.retainsConnectionHistory()).isFalse();
		assertThat(recorder.observesPoolWait()).isFalse();
		assertThat(recorder.finish(false)).isNull();
		org.mockito.Mockito.verifyNoInteractions(transport);
	}

	@Test
	void unobservedAttemptsDoNotCreateARecorderOrReadItsClock() {
		final var notifier = MailSendObserverNotifier.builder()
				.clock(() -> { throw new AssertionError("Unexpected diagnostics clock"); }).build();
		final MailSendAttempt attempt = notifier.beginAttempt(mock(Email.class));
		attempt.prepared(mock(Email.class));
		attempt.started();
		attempt.completeSuccessfully(receipt());
		assertThat(attempt.diagnostics()).isSameAs(MailSendDiagnosticsRecorder.unobserved());
	}

	private static MailSubmissionReceipt receipt() {
		return MailSubmissionReceiptImpl.builder()
			.emailId("test@example.org")
			.smtpResponse(null)
			.submittedAt(Instant.EPOCH)
			.status(MailSubmissionStatus.UNKNOWN)
			.recipientResults(Collections.emptyList())
			.retryDisposition(MailRetryDisposition.CALLER_POLICY_REQUIRED)
			.build();
	}
}
