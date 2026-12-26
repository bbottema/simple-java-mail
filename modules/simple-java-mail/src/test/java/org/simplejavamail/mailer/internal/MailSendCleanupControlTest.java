package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.Transport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSendException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class MailSendCleanupControlTest {

	@ParameterizedTest
	@CsvSource({
			"false, false, false, false", "true, false, false, false",
			"false, true, false, false", "true, true, false, false",
			"false, false, true, false", "false, false, false, true",
			"false, true, true, true", "true, true, false, true"
	})
	void recordingFailureStillRetiresTheAttempt(final boolean retained, final boolean refused,
			final boolean closeFails, final boolean allowanceFails) throws Exception {
		final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final var state = new RetryProviderTransport.State();
		state.temporaryRefusals = refused ? 1 : 0;
		state.failCleanup = closeFails;
		final var session = RetryProviderTransport.session(state);
		final var message = mail.emailBuilder().startingBlank().fixingMessageId("<attempt@example.org>")
				.from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
		final var reservation = mock(SendingAllowance.Reservation.class);
		final var allowance = mock(SendingAllowance.class);
		when(allowance.reserve(anyInt(), any())).thenReturn(reservation);
		final var release = new IllegalStateException("allowance failed");
		if (allowanceFails) {
			doThrow(release).when(reservation).close();
		}
		final var history = new IllegalStateException("submission history failed");
		final var diagnostics = spy(new MailSendDiagnosticsRecorder(System::nanoTime));
		doThrow(history).when(diagnostics).submissionStep(anyInt(), any(), isNull(), anyBoolean());
		final var attempt = spy(MailSendAttempt.unobserved());
		doReturn(diagnostics).when(attempt).diagnostics();
		try (var sender = mail.mailerBuilder(session).withMailSendRetryPolicy(MailSendRetryPolicy.builder()
					 .withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build()).buildMailer();
			 var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			final var owner = (MailerImpl) sender;
			final Throwable failure = catchThrowable(() -> {
				if (retained) {
					sendOnRetainedConnection(owner, message, allowance, control, attempt);
				} else {
					sendOnOrdinaryConnection(owner, message, allowance, control, attempt);
				}
			});
			final boolean retry = refused && !closeFails && !allowanceFails;
			final int calls = retry ? 2 : 1;
			assertThat(state.invocations).as("failure %s", failure).hasValue(calls);
			assertThat(state.captures).hasValue(1);
			verify(reservation, times(calls)).commit(control);
			verify(reservation, times(calls)).close();
			final var receipt = attempt.submissionEvidence().receipt();
			assertThat(receipt.getStatus()).isEqualTo(refused && !retry ? MailSubmissionStatus.REJECTED : MailSubmissionStatus.ACCEPTED);
			if (!closeFails && !allowanceFails) {
				assertThat(failure).isNull();
			} else if (refused) {
				assertThat(failure).isSameAs(attempt.submissionEvidence().lastRefusal());
				assertThat(((MailSubmissionException) failure).getSubmissionReceipt()).containsSame(receipt);
				assertThat(failure.getSuppressed()).doesNotContain(history);
			} else if (closeFails) {
				assertThat(failure).isInstanceOf(MailSendCleanupException.class).cause().hasMessage("fixture cleanup failed");
			} else {
				assertThat(failure).isInstanceOf(MailSendCleanupException.class).hasCause(release);
			}
			if (closeFails && refused) {
				assertThat(failure.getSuppressed()).anySatisfy(cause -> assertThat(cause).hasMessage("fixture cleanup failed"));
			}
			if (allowanceFails && refused) {
				assertThat(failure.getSuppressed()).contains(release);
			}
		}
	}

	@Test
	void aFailedHistoryUpdateCannotCancelARetainedRetry() throws Exception {
		final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final var state = new RetryProviderTransport.State();
		final var message = mail.emailBuilder().startingBlank().fixingMessageId("<wait@example.org>")
				.from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
		final var diagnostics = spy(new MailSendDiagnosticsRecorder(System::nanoTime));
		doThrow(new MailerException("cannot start wait")).when(diagnostics).retryScheduled(any());
		final var attempt = spy(MailSendAttempt.unobserved());
		doReturn(diagnostics).when(attempt).diagnostics();
		try (var sender = mail.mailerBuilder(RetryProviderTransport.session(state)).withMailSendRetryPolicy(MailSendRetryPolicy.builder()
				.withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build()).buildMailer();
			 var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
			final var owner = (MailerImpl) sender;
			final Throwable failure = catchThrowable(() -> sendOnRetainedConnection(owner, message, owner.sendingAllowance(), control, attempt));
			assertThat(failure).isNull();
			assertThat(state.invocations).hasValue(2);
			assertThat(attempt.submissionEvidence().receipt().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
		}
	}

	private static void sendOnOrdinaryConnection(final MailerImpl owner, final Email message, final SendingAllowance allowance,
			final MailSendControl control, final MailSendAttempt attempt) throws Exception {
		final var destination = spy(owner);
		doReturn(allowance).when(destination).sendingAllowance();
		try (var ready = ReadyMailSend.prepare(destination, destination, null, List.of(destination), message, attempt, control)) {
			ready.acquireConnection(null, control, destination.connectionObserver());
			try (var retry = ready.retryingSubmission(owner.replayBudget())) {
				retry.completeOnCurrentThread();
			}
		}
	}

	private static void sendOnRetainedConnection(final MailerImpl owner, final Email message, final SendingAllowance allowance,
			final MailSendControl control, final MailSendAttempt attempt) throws Exception {
		try (Transport transport = owner.getSession().getTransport("retry-test")) {
			transport.connect();
			try {
				final Email prepared = owner.prepareSelectedEmail(message, owner, List.of(owner));
				RetainedMailSendRetry.send(owner.getSession(), transport, prepared, allowance, control, attempt);
			} finally {
				assertThat(transport.isConnected()).as("the outer scope still owns this connection").isTrue();
			}
		}
	}

	@Test
	void aFailureRecordingRetryDiagnosticsCannotSkipClosingTheRetainedRoute() {
		final var config = mock(OperationalConfig.class);
		when(config.getMailSendTimeout()).thenReturn(null);
		final var operations = new MailSendOperations(config);
		final var send = operations.<String>begin(unused -> { }, failure -> { });
		@SuppressWarnings("unchecked")
		final MailSendOperation.RetryingWork<String> retry = mock(MailSendOperation.RetryingWork.class);
		final var refusal = new MailerException("refused");
		final var recording = new IllegalStateException("recording failed");
		final var cleanup = new IllegalStateException("cleanup failed");
		when(retry.execute()).thenThrow(refusal);
		doThrow(recording).when(retry).failed();
		doThrow(cleanup).when(retry).close();
		try {
			assertThat(catchThrowable(() -> send.executeSync(() -> send.executeRetrying(retry)))).isSameAs(refusal);
			verify(retry).close();
			assertThat(refusal.getSuppressed()).containsExactly(recording, cleanup);
		} finally {
			operations.shutdown().join();
		}
	}

	@Test
	void cancellationDuringCleanupKeepsTheLatestAcceptanceInsteadOfAnEarlierRetryRefusal() {
		final MailSubmissionReceipt earlierRefusal = mock(MailSubmissionReceipt.class);
		final MailSubmissionReceipt accepted = mock(MailSubmissionReceipt.class);
		final MailSubmissionException refusal = new MailSubmissionException("temporary refusal", new MessagingException("451"), earlierRefusal);
		final MailSendCleanupException cleanup = new MailSendCleanupException("cleanup failed", new IllegalStateException("release"), accepted);
		final OperationalConfig config = mock(OperationalConfig.class);
		when(config.getMailSendTimeout()).thenReturn(null);
		final MailSendOperations operations = new MailSendOperations(config);
		final AtomicReference<Throwable> outcomeFailure = new AtomicReference<>();
		final MailSendOperation<MailSubmissionReceipt> operation = operations.begin(unused -> { }, outcomeFailure::set);
		final MailSendAttempt attempt = MailSendAttempt.unobserved();
		@SuppressWarnings("unchecked")
		final MailSendOperation.RetryingWork<MailSubmissionReceipt> retrying = mock(MailSendOperation.RetryingWork.class);
		when(retrying.lastFailure()).thenReturn(refusal);
		when(retrying.execute()).thenAnswer(invocation -> {
			// Follow the same receipt boundary as a retry that succeeds before its connection fails to close.
			attempt.submissionInvoked(false);
			attempt.submissionReturned(earlierRefusal, false);
			attempt.submissionInvoked(false);
			attempt.submissionReturned(accepted, true);
			operation.control().requestCancellation();
			throw attempt.translateSubmissionFailure(operation.control(), cleanup);
		});
		try {
			final Throwable failure = catchThrowable(() -> operation.executeSync(() -> operation.executeRetrying(retrying)));
			assertThat(failure).isInstanceOf(MailSendCancelledException.class).hasCause(cleanup);
			assertThat(((MailSendException) failure).getSubmissionReceipt()).containsSame(accepted);
			assertThat(outcomeFailure).hasValue(failure);
		} finally {
			operations.shutdown().join();
		}
	}
}
