package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.ByteArrayDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSendDiagnostics;
import org.simplejavamail.api.mailer.MailSendException;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendProgress;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;


class MailSendDiagnosticsTransportTest {
	@Test
	void failoverKeepsTheInitiatorsIdentityAndHandlersAcrossEverySendingSurface() throws Exception {
		final TransportState primary = new TransportState();
		primary.connectFailure = new MessagingException("synthetic connection refusal", new ConnectException());
		final TransportState secondary = new TransportState();
		final AtomicInteger identities = new AtomicInteger();
		final AtomicInteger factories = new AtomicInteger();
		final List<UUID> generatedIds = new ArrayList<>();
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer destination = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(secondary))
						.withSendIdGenerator(() -> { throw new AssertionError("destination must not initialize send identity"); })
						.withSendHandlersFactory(id -> { throw new AssertionError("destination must not initialize handlers"); }).buildMailer();
				Mailer initiator = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(primary))
						.withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inlineExecutor()).build()).withFailoverMailer(destination, FailoverPolicy.builder().build())
						.withSendIdGenerator(() -> { identities.incrementAndGet(); return UUID.randomUUID(); })
						.withSendHandlersFactory(id -> {
							factories.incrementAndGet(); generatedIds.add(id);
							return MailSendHandlers.builder().withResultObserver(outcomes::add).build();
						}).buildMailer()) {
			final Email email = email("one email reused");
			initiator.sync().sendMail(email);
			initiator.async().sendMail(email).getCompletion().join();
			initiator.sync().sendMailsInSimpleBatch(Arrays.asList(email, email));
			initiator.withOpenConnection(sender -> { sender.sendMail(email); sender.sendMail(email); });
			assertThat(identities).hasValue(6);
			assertThat(factories).hasValue(6);
			assertThat(generatedIds).hasSize(6).doesNotHaveDuplicates();
			assertThat(outcomes).extracting(MailSendOutcome::getObservationId).containsExactlyElementsOf(generatedIds);
			assertThat(outcomes).allMatch(MailSendOutcome::isSuccessful);
			assertThat(primary.sent).isZero();
			assertThat(secondary.sent).isEqualTo(6);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"acquisition", "submission", "cleanup"})
	void progressCannotChangeTheFailureOrReceiptOfAnUnsupportedProvider(final String failureStage) throws Exception {
		final TransportState state = new TransportState();
		final MessagingException injected = new MessagingException("failure during " + failureStage);
		if (failureStage.equals("acquisition")) { state.connectFailure = injected; }
		if (failureStage.equals("submission")) { state.sendFailure = injected; }
		if (failureStage.equals("cleanup")) { state.closeFailure = injected; }
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final BlockingQueue<MailSendProgress> progress = new LinkedBlockingQueue<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(state))
						.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).withProgressObserver(progress::add).build()).buildMailer()) {
			final Throwable callerFailure = sendFailure(mailer, email(failureStage), false);
			assertThat(callerFailure).isNotNull();
			assertThat(outcomes.get(0).getFailure()).containsSame(callerFailure);
			assertThat(outcomes.get(0).isSuccessful()).isFalse();
			MailSendProgress terminal;
			do {
				terminal = MailSendProgressDispatcherTest.take(progress);
				assertThat(terminal.getBytesWritten()).isNull();
				assertThat(terminal.getTotalBytes()).isNull();
			} while (terminal.getStage() != MailSendProgressStage.FINISHED);
			assertThat(terminal.getObservationId()).isEqualTo(outcomes.get(0).getObservationId());
			assertThat(terminal.getSubmissionAttempt()).isEqualTo(failureStage.equals("acquisition") ? 0 : 1);
			if (failureStage.equals("cleanup")) {
				assertThat(outcomes.get(0).getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			} else if (failureStage.equals("acquisition")) {
				assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
			}
		}
	}

	@Test
	void directCloseFailureRetainsAcceptanceAndTheCallerFacingFailure() throws Exception {
		final TransportState state = new TransportState();
		state.closeFailure = new MessagingException("close failed after acceptance");
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool(); Mailer mailer = mailer(session(state), outcomes)) {
			final Throwable callerFailure = sendFailure(mailer, email("accepted"), false);
			final MailSendOutcome outcome = outcomes.get(0);
			assertThat(outcome.getFailure()).containsSame(callerFailure);
			assertThat(outcome.isSuccessful()).isFalse();
			assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(callerFailure).isInstanceOf(MailSendException.class).hasCause(state.closeFailure);
			assertThat(((MailSendException) callerFailure).getSubmissionReceipt())
					.containsSame(outcome.getSubmissionReceipt().orElseThrow());
			assertThat(outcome.getDiagnostics().orElseThrow().getCleanup().isFailureObservedHere()).isTrue();
			assertThat(outcome.getDiagnostics().orElseThrow().getSubmission().isFailureObservedHere()).isFalse();
			assertThat(state.sent).isEqualTo(1);
		}
	}

	@Test
	void directCloseFailureRetainsAcceptanceWithoutAnObserver() throws Exception {
		final TransportState state = new TransportState();
		state.closeFailure = new MessagingException("close failed after acceptance");
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(state))
						.withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inlineExecutor()).build()).buildMailer()) {
			final var submission = mailer.async().sendMail(email("unobserved acceptance"));
			final Throwable failure = submission.getCompletion().handle((receipt, cause) -> cause).join();
			final var outcome = submission.getOutcome().join();
			assertThat(outcome.getFailure()).containsSame(failure);
			assertThat(outcome.getDiagnostics()).isEmpty();
			assertThat(failure).isInstanceOf(MailSendException.class).hasCause(state.closeFailure);
			assertThat(outcome.getSubmissionReceipt()).containsSame(((MailSendException) failure).getSubmissionReceipt().orElseThrow());
			assertThat(((MailSendException) failure).getSubmissionReceipt().orElseThrow().getStatus())
					.isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(state.sent).isEqualTo(1);
		}
	}

	@Test
	void laterAllowanceCleanupIsSuppressedOnTheOriginalTransportCleanup() throws Exception {
		final TransportState state = new TransportState();
		state.closeFailure = new MessagingException("original transport cleanup failed");
		final SendingAllowance.Reservation reservation = mock(SendingAllowance.Reservation.class);
		final IllegalStateException allowanceFailure = new IllegalStateException("secondary allowance cleanup failed");
		doThrow(allowanceFailure).when(reservation).close();
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				MockedStatic<EmailSendingAllowance> allowances = mockStatic(EmailSendingAllowance.class, CALLS_REAL_METHODS);
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(state))
						.withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inlineExecutor()).build()).buildMailer()) {
			allowances.when(() -> EmailSendingAllowance.reserve(any(), any(), any(), any(), any())).thenReturn(reservation);
			final Throwable failure = sendFailure(mailer, email("two cleanup failures"), false);
			assertThat(failure).isInstanceOf(MailSendCleanupException.class).hasCause(state.closeFailure);
			assertThat(state.closeFailure.getSuppressed()).containsExactly(allowanceFailure);
			assertThat(((MailSendException) failure).getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(state.sent).isEqualTo(1);
		}
	}

	@Test
	void retryEnabledCloseFailureRetainsAcceptanceWithoutAnObserver() throws Exception {
		final RetryProviderTransport.State state = new RetryProviderTransport.State();
		state.temporaryRefusals = 0;
		state.failCleanup = true;
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(RetryProviderTransport.session(state))
						.withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inlineExecutor()).build())
						.withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofMillis(1)).build())
						.buildMailer()) {
			final Throwable failure = sendFailure(mailer, email("retry cleanup acceptance"), true);
			assertThat(failure).isInstanceOf(MailSendCleanupException.class).hasCauseInstanceOf(MessagingException.class);
			assertThat(failure.getCause()).hasMessage("fixture cleanup failed");
			assertThat(((MailSendException) failure).getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(state.invocations).hasValue(1);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void sharedSenderCleanupRetainsAcceptanceWithoutAnObserver(final boolean retryEnabled) throws Exception {
		final RetryProviderTransport.State state = new RetryProviderTransport.State();
		state.temporaryRefusals = 0;
		final SendingAllowance.Reservation reservation = mock(SendingAllowance.Reservation.class);
		final IllegalStateException cleanupFailure = new IllegalStateException("per-email allowance cleanup failed");
		doThrow(cleanupFailure).when(reservation).close();
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				MockedStatic<EmailSendingAllowance> allowances = mockStatic(EmailSendingAllowance.class, CALLS_REAL_METHODS);
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(RetryProviderTransport.session(state))
						.withMailSendRetryPolicy(retryEnabled
								? MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofMillis(1)).build()
								: MailSendRetryPolicy.builder().build()).buildMailer()) {
			allowances.when(() -> EmailSendingAllowance.reserve(any(), any(), any(), any(), any())).thenReturn(reservation);
			allowances.when(() -> EmailSendingAllowance.reserve(any(), any(), any(), any())).thenReturn(reservation);
			final Throwable failure = catchThrowable(() -> mailer.withOpenConnection(sender -> sender.sendMail(email("shared acceptance"))));
			assertThat(failure).isInstanceOf(MailSendCleanupException.class).hasCause(cleanupFailure);
			assertThat(((MailSendException) failure).getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(state.invocations).hasValue(1);
		}
	}

	@Test
	void sharedScopeCloseFailureDoesNotClaimOneEmailsReceipt() throws Exception {
		final TransportState state = new TransportState();
		state.closeFailure = new MessagingException("whole scope cleanup failed");
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(state)).buildMailer()) {
			final Throwable failure = catchThrowable(() -> mailer.withOpenConnection(sender -> {
				sender.sendMail(email("first acceptance"));
				sender.sendMail(email("second acceptance"));
			}));
			assertThat(failure).isNotInstanceOf(MailSendException.class).hasCause(state.closeFailure);
			assertThat(state.sent).isEqualTo(2);
		}
	}

	@Test
	void sharedScopeCleanupIsSuppressedOnTheOriginalFactoryFailure() throws Exception {
		final TransportState state = new TransportState();
		state.closeFailure = new MessagingException("secondary scope cleanup failed");
		final IllegalStateException factoryFailure = new IllegalStateException("cannot initialize this send");
		try (MockedStatic<ModuleLoader> modules = withoutPool();
				Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(state))
						.withSendHandlersFactory(id -> { throw factoryFailure; }).buildMailer()) {
			final Throwable failure = catchThrowable(() -> mailer.withOpenConnection(sender -> sender.sendMail(email("factory failure"))));
			assertThat(failure).isSameAs(factoryFailure);
			assertThat(failure.getSuppressed()).containsExactly(state.closeFailure);
			assertThat(state.sent).isZero();
		}
	}

	@Test
	void primarySubmissionFailureSurvivesSuppressedCloseFailure() throws Exception {
		final TransportState state = new TransportState();
		state.sendFailure = new MessagingException("submission lost");
		state.closeFailure = new MessagingException("secondary close failure");
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool(); Mailer mailer = mailer(session(state), outcomes)) {
			final Throwable failure = sendFailure(mailer, email("failed"), true);
			assertThat(outcomes.get(0).getFailure()).containsSame(failure);
			assertThat(failure.getSuppressed()).contains(state.closeFailure);
			final MailSendDiagnostics report = outcomes.get(0).getDiagnostics().orElseThrow();
			assertThat(report.getSubmission().isFailureObservedHere()).isTrue();
			assertThat(report.getCleanup().isFailureObservedHere()).isFalse();
		}
	}

	@Test
	void poolReleaseFailureRetainsTheSelectedSessionsAcceptance() throws Exception {
		final TransportState selectedState = new TransportState();
		selectedState.host = "selected-relay.example";
		selectedState.port = 2525;
		final Session selectedSession = session(selectedState);
		final Transport transport = selectedSession.getTransport();
		final BatchModule batch = mock(BatchModule.class);
		when(batch.prepareRegistration(any(), any(), any(), any(), any(), any())).thenReturn(() -> { });
		final LifecycleDelegatingTransport lease = mock(LifecycleDelegatingTransport.class);
		when(lease.getSessionUsedToObtainTransport()).thenReturn(selectedSession);
		when(lease.getTransport()).thenReturn(transport);
		final SelectedPoolTransport selection = mock(SelectedPoolTransport.class);
		when(selection.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
		when(selection.isCurrent()).thenReturn(true);
		when(selection.getSession()).thenReturn(selectedSession);
		when(selection.getSendingAllowance()).thenReturn(new MailSendRateLimiter(null, null, true));
		when(selection.acquireTransport(any(), any(), any())).thenReturn(lease);
		when(batch.selectAvailableTransport(any(), any(), any(), any())).thenReturn(selection);
		when(batch.shutdownConnectionPools(any())).thenReturn(CompletableFuture.completedFuture(null));
		final RuntimeException releaseFailure = new IllegalStateException("lease release failed");
		doThrow(releaseFailure).when(lease).signalTransportUsed();
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			modules.when(ModuleLoader::batchModuleAvailable).thenReturn(true);
			modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
			try (Mailer selectedOwner = mailer(selectedSession, new ArrayList<>());
				 Mailer mailer = mailer(session(new TransportState()), outcomes)) {
				when(selection.getConnectionObserver()).thenReturn(((MailerImpl) selectedOwner).connectionObserver());
				final Throwable callerFailure = sendFailure(mailer, email("release failure"), false);
				final MailSendOutcome outcome = outcomes.get(0);
				assertThat(outcome.getFailure()).containsSame(callerFailure);
				assertThat(callerFailure).hasCause(releaseFailure);
				assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
				final MailSendDiagnostics report = outcome.getDiagnostics().orElseThrow();
				assertThat(report.getSmtpHost()).isEqualTo("selected-relay.example");
				assertThat(report.getSmtpPort()).isEqualTo(2525);
				assertThat(report.getCleanup().isFailureObservedHere()).isTrue();
				assertThat(selectedState.sent).isEqualTo(1);
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void failedStepIncludesTransportDisposalButExcludesLaterAllowanceCleanup(final boolean asynchronous) throws Exception {
		final AtomicLong clock = new AtomicLong();
		final TransportState state = new TransportState();
		state.connectFailure = new MessagingException("connection failed", new ConnectException());
		state.onConnect = () -> clock.addAndGet(Duration.ofSeconds(1).toNanos());
		state.onClose = () -> clock.addAndGet(Duration.ofSeconds(1).toNanos());
		final var reservation = mock(SendingAllowance.Reservation.class);
		doAnswer(call -> {
			clock.addAndGet(Duration.ofSeconds(7).toNanos());
			return null;
		}).when(reservation).close();

		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final var timed = MailSendObserverNotifier.builder().clock(clock::get);
		try (var modules = withoutPool();
			 var observers = mockStatic(MailSendObserverNotifier.class, CALLS_REAL_METHODS);
			 var allowances = mockStatic(EmailSendingAllowance.class, CALLS_REAL_METHODS)) {
			observers.when(MailSendObserverNotifier::builder).thenReturn(timed);
			allowances.when(() -> EmailSendingAllowance.reserve(any(), any(), any(), any(), any())).thenReturn(reservation);
			try (Mailer mailer = mailer(session(state), outcomes)) {
				final Throwable failure = sendFailure(mailer, email("failed acquisition"), asynchronous);
				assertThat(failure).hasCause(state.connectFailure);
				assertThat(outcomes).singleElement().satisfies(outcome -> {
					assertThat(outcome.getFailure()).containsSame(failure);
					assertThat(outcome.getSubmissionReceipt()).isEmpty();
					final var report = outcome.getDiagnostics().orElseThrow();
					assertThat(report.getElapsed()).isEqualTo(Duration.ofSeconds(9));
					assertThat(report.getCleanup().getElapsed()).isEqualTo(Duration.ofSeconds(7));
					assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofSeconds(2));
					assertThat(report.getConnectionHistory()).singleElement().satisfies(step -> {
						assertThat(step.isConnectionAcquired()).isFalse();
						assertThat(step.getExplanation()).isEqualTo("Connection unavailable");
						assertThat(step.getElapsed()).isEqualTo(Duration.ofSeconds(2));
					});
				});
				assertThat(state.connected).isOne();
				assertThat(state.closed).isOne();
				assertThat(state.sent).isZero();
			}
		}
	}

	@Test
	void acquisitionAndMimeFailuresDoNotPretendToReachSubmission() throws Exception {
		final TransportState state = new TransportState();
		state.connectFailure = new MessagingException("connection unavailable");
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool(); Mailer mailer = mailer(session(state), outcomes)) {
			assertThat(sendFailure(mailer, email("connection failure"), true)).isNotNull();
			assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getConnectionAcquisition().isFailureObservedHere()).isTrue();
			assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getSubmission().getElapsed()).isNull();
			state.connectFailure = null;
			try (MockedStatic<SessionBasedEmailToMimeMessageConverter> conversion = mockStatic(SessionBasedEmailToMimeMessageConverter.class)) {
				conversion.when(() -> SessionBasedEmailToMimeMessageConverter.convertAndLogPreparedMail(any(), any()))
						.thenThrow(new MessagingException("cannot prepare MIME"));
				assertThat(sendFailure(mailer, email("MIME failure"), true)).isNotNull();
			}
			final MailSendDiagnostics report = outcomes.get(1).getDiagnostics().orElseThrow();
			assertThat(report.getMimePreparation().isFailureObservedHere()).isTrue();
			assertThat(report.getSubmission().getElapsed()).isNull();
			assertThat(state.sent).isZero();
		}
	}

	@Test
	void simpleBatchAndOpenConnectionReportOnlyPerEmailWork() throws Exception {
		final TransportState state = new TransportState();
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		try (MockedStatic<ModuleLoader> modules = withoutPool(); Mailer mailer = mailer(session(state), outcomes)) {
			mailer.sync().sendMailsInSimpleBatch(Arrays.asList(email("batch one"), email("batch two")));
			mailer.withOpenConnection(sender -> {
				sender.sendMail(email("scope one"));
				assertThat(state.closed).isEqualTo(1); // Only the earlier batch has closed; observer already ran.
				sender.sendMail(email("scope two"));
			});
			assertThat(outcomes).hasSize(4).allSatisfy(outcome -> {
				final MailSendDiagnostics report = outcome.getDiagnostics().orElseThrow();
				assertThat(report.getScheduling().getElapsed()).isNull();
				assertThat(report.getConnectionAcquisition().getUnavailableReason()).asString().contains("outside");
				assertThat(report.getCleanup().getElapsed()).isNull();
				assertThat(report.getSubmission().getElapsed()).isNotNull();
				assertThat(report.getSmtpHost()).isEqualTo(state.host);
			});
			assertThat(state.connected).isEqualTo(2);
			assertThat(state.closed).isEqualTo(2);
		}
	}

	@Test
	void observationDoesNotAddSerializationConnectionsOrSubmissions() throws Exception {
		final TransportState plain = new TransportState();
		final TransportState observed = new TransportState();
		final AtomicInteger reads = new AtomicInteger();
		final ByteArrayDataSource attachment = new ByteArrayDataSource(new byte[4096], "application/octet-stream") {
			@Override
			public InputStream getInputStream() throws IOException {
				reads.incrementAndGet();
				return super.getInputStream();
			}
		};
		final Email email = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().copying(email("work counts"))
				.withAttachment(AttachmentResource.builder().withName("attachment.bin").withDataSource(attachment)
						.withContentId("stable-attachment@example.org").build()).buildEmail();
		try (MockedStatic<ModuleLoader> modules = withoutPool();
			 Mailer unobservedMailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session(plain)).buildMailer();
			 Mailer observedMailer = mailer(session(observed), new ArrayList<>())) {
			reads.set(0);
			unobservedMailer.sync().sendMail(email);
			final int unobservedReads = reads.getAndSet(0);
			observedMailer.sync().sendMail(email);
			assertThat(reads.get()).isEqualTo(unobservedReads).isPositive();
			assertThat(observed.connected).isEqualTo(plain.connected).isEqualTo(1);
			assertThat(observed.sent).isEqualTo(plain.sent).isEqualTo(1);
			assertThat(observed.serializations).isEqualTo(plain.serializations).isEqualTo(1);
			assertThat(serializedWithStableBoundary(observed.bytes)).isEqualTo(serializedWithStableBoundary(plain.bytes));
		}
	}

	private static String serializedWithStableBoundary(final byte[] bytes) throws MessagingException {
		final MimeMessage message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(bytes));
		final String boundary = new ContentType(message.getContentType()).getParameter("boundary");
		assertThat(boundary).isNotBlank();
		return new String(bytes, ISO_8859_1).replace(boundary, "fixture-boundary");
	}

	private static MockedStatic<ModuleLoader> withoutPool() {
		final MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS);
		modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
		return modules;
	}

	private static Mailer mailer(final Session session, final List<MailSendOutcome> outcomes) {
		return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session)
				.withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(inlineExecutor()).build()).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer();
	}

	private static ExecutorService inlineExecutor() {
		// Inline execution keeps fault injection deterministic while exercising the async completion contract as well as throwing sync calls.
		final ExecutorService executor = mock(ExecutorService.class);
		doAnswer(invocation -> {
			invocation.<Runnable>getArgument(0).run();
			return null;
		}).when(executor).execute(any());
		return executor;
	}

	private static Throwable sendFailure(final Mailer mailer, final Email email, final boolean asynchronous) {
		return asynchronous ? mailer.async().sendMail(email).getCompletion().handle((receipt, failure) -> failure).join()
				: catchThrowable(() -> mailer.sync().sendMail(email));
	}

	private static Email email(final String subject) {
		return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank().fixingMessageId("diagnostics@example.org")
				.fixingSentDate(Instant.EPOCH)
				.from("sender@example.org").withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("recipient@example.org").withType(RecipientType.TO).build()).withSubject(subject).withPlainText("diagnostic test").buildEmail();
	}

	private static Session session(final TransportState state) throws Exception {
		final Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "configured-but-not-selected.example");
		properties.setProperty("mail.smtp.port", "25");
		properties.setProperty("mail.from", "sender@example.org");
		properties.put(TransportState.class.getName(), state);
		final Session session = Session.getInstance(properties);
		final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", DiagnosticTransport.class.getName(), "test", "1");
		session.addProvider(provider);
		session.setProvider(provider);
		return session;
	}

	public static final class DiagnosticTransport extends Transport {
		private final TransportState state;

		public DiagnosticTransport(final Session session, final URLName name) {
			super(session, name);
			state = (TransportState) session.getProperties().get(TransportState.class.getName());
		}

		@Override
		protected boolean protocolConnect(final String host, final int port, final String user, final String password) throws MessagingException {
			state.connected++;
			state.onConnect.run();
			if (state.connectFailure != null) {
				throw state.connectFailure;
			}
			return true;
		}

		@Override
		public URLName getURLName() {
			return new URLName("smtp", state.host, state.port, "/private", "private-user", "private-password");
		}

		@Override
		public void sendMessage(final Message message, final Address[] addresses) throws MessagingException {
			state.sent++;
			if (state.sendFailure != null) {
				throw state.sendFailure;
			}
			try {
				final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
				message.writeTo(bytes);
				state.bytes = bytes.toByteArray();
				state.serializations++;
			} catch (IOException failure) {
				throw new MessagingException("test serialization", failure);
			}
		}

		@Override
		public void close() throws MessagingException {
			state.closed++;
			state.onClose.run();
			setConnected(false);
			if (state.closeFailure != null) {
				throw state.closeFailure;
			}
		}
	}

	private static final class TransportState {
		private String host = "actual-relay.example";
		private int port = 2525;
		private Runnable onConnect = () -> { };
		private Runnable onClose = () -> { };
		private MessagingException connectFailure;
		private MessagingException sendFailure;
		private MessagingException closeFailure;
		private int connected;
		private int sent;
		private int closed;
		private int serializations;
		private byte[] bytes;
	}
}
