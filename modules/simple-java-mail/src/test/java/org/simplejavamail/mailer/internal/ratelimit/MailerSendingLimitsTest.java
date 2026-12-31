package org.simplejavamail.mailer.internal.ratelimit;

import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.simplejavamail.api.mailer.config.ValidationConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.util.ByteArrayDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.mailer.internal.MailerFromSessionBuilderImpl;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;
import testutil.smtp.RecordingSmtpServer;
import testutil.socks.AuthenticatedSocksTestPeer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Iterator;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import static testutil.MailerTestConfig.updateMailer;
import static java.util.concurrent.TimeUnit.SECONDS;
import static java.util.Arrays.stream;
import static java.util.stream.Collectors.toList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.CALLS_REAL_METHODS;



@Timeout(20)
class MailerSendingLimitsTest {

	private static final Duration PERIOD = Duration.ofHours(1);

	@Test
	void rejectedSessionReuseAndIndependentMailersCannotReplaceTheInvokingMailersLimits() throws Exception {
		final Clock clock = new Clock();
		final AtomicInteger invoked = new AtomicInteger();
		final MailerFromSessionBuilderImpl firstBuilder = builder(new FactorySendingLimits(clock), new State());
		try (Mailer limited = firstBuilder.withSendingLimitsConfig(firstBuilder.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build()).withCustomMailer(countingCustomMailer(invoked)).buildMailer();
			 Mailer unlimited = builder(new FactorySendingLimits(), new State())
					.withCustomMailer(countingCustomMailer(invoked)).buildMailer()) {
			assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoader.builder().load()).mailerBuilder(limited.getSession())
					.withCustomMailer(countingCustomMailer(invoked)).buildMailer()).isInstanceOf(IllegalArgumentException.class);
			limited.sync().sendMail(email("limited"));
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> waiting = limited.async().sendMail(email("still limited"));
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				unlimited.sync().sendMail(email("independent"));
				assertThat(invoked.get()).isEqualTo(2);
				assertThat(waiting.getCompletion()).isNotDone();
			} finally {
				waiting.requestCancellation();
			}
			assertThat(waiting.getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS)).isInstanceOf(MailSendCancelledException.class);
		}
	}

	@Test
	void failedConstructionAndPoolRegistrationReleaseTheirProvisionalGroupRules() throws Exception {
		final SimpleJavaMail factory = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
		final String group = "construction-rollback";
		assertThatThrownBy(() -> factory.mailerBuilder().withSMTPServer("localhost", 25).withTransportStrategy(TransportStrategy.SMTP_TLS)
				.withProperty("mail.smtp.starttls.required", "false").withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup(group).withMessageRateLimit(30, PERIOD).build()).buildMailer())
				.hasMessageContaining("requires STARTTLS");

		final Session invalid = Session.getInstance(new Properties());
		invalid.getProperties().setProperty("mail.transport.protocol", "smtppool");
		assertThatThrownBy(() -> factory.mailerBuilder(invalid).withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup(group).withMessageRateLimit(1, PERIOD).build()).buildMailer())
				.hasMessageContaining("exactly one component");
		try (Mailer valid = factory.mailerBuilder().withSMTPServer("localhost", 25).withTransportModeLoggingOnly(true)
				.withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup(group).withMessageRateLimit(60, PERIOD).build()).buildMailer()) {
			assertThat(valid.getOperationalConfig().getMessageRateLimit().getCount()).isEqualTo(60);
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void independentSessionKeepsLimitsAcrossIndividualAndRetainedSendPaths(final boolean custom) throws Exception {
		final State state = new State();
		final MailerFromSessionBuilderImpl configured = updateMailer(builder(new FactorySendingLimits(), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRecipientRateLimit(1, PERIOD).build()));
		if (custom) {
			configured.withCustomMailer(countingCustomMailer(state.submissions));
		}
		try (Mailer limited = configured.buildMailer();
			 Mailer unlimited = updateMailer(builder(new FactorySendingLimits(), state), fixture -> fixture
					.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClusterKey(UUID.randomUUID()).withCoreSize(0).build())).buildMailer()) {
			final Email oversized = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("two recipients"))
					.withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("archive@example.org").withType(RecipientType.BCC).build()).buildEmail();
			assertThatThrownBy(() -> limited.sync().sendMail(oversized)).hasMessageContaining("2 envelope recipients");
			assertThat(limited.async().sendMail(oversized).getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS))
					.hasMessageContaining("2 envelope recipients");
			assertThatThrownBy(() -> limited.sync().sendMailsInSimpleBatch(List.of(oversized)))
					.isInstanceOf(org.simplejavamail.MailException.class).hasMessage(
					"This email has 2 envelope recipients, but the sending limit allows only 1 in a whole period. "
							+ "Use fewer recipients or increase the configured recipient limit; the email has not been submitted.");
			if (!custom) {
				assertThatThrownBy(() -> limited.withOpenConnection(sender -> sender.sendMail(oversized)))
						.hasMessageContaining("2 envelope recipients");
			}
			assertThat(state.submissions.get()).isZero();
			unlimited.sync().sendMail(oversized);
			assertThat(state.submissions.get()).isEqualTo(1);
		}
	}

	@Test
	void gracefulShutdownWaitsForAnAcceptedRateWaiterWithoutDiscardingItsCharge() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final State state = new State();
		try (Mailer mailer = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build())).buildMailer()) {
			mailer.sync().sendMail(email("first"));
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> waiting = mailer.async().sendMail(email("drain me"));
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				final Future<Void> shutdown = mailer.closeAsync();
				assertThat(shutdown.isDone()).isFalse();
				assertThat(state.submissions.get()).isEqualTo(1);
				clock.now.set(PERIOD.toNanos());
				limits.register("account", new SendingRateLimit(1, PERIOD), null, true, unused -> { }).wakeWaiters();
				assertThat(waiting.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
				shutdown.get(5, SECONDS);
				assertThat(state.submissions.get()).isEqualTo(2);
			} finally {
				waiting.requestCancellation();
			}
		}
	}

	@Test
	void cancellationDuringARetainedBatchWaitStopsBeforeTheNextEmailIsRead() throws Exception {
		final Clock clock = new Clock();
		final State state = new State();
		final AtomicInteger supplied = new AtomicInteger();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		final Iterable<Email> emails = () -> new Iterator<>() {
			@Override public boolean hasNext() { return supplied.get() < 2; }
			@Override public Email next() { return email("retained " + supplied.incrementAndGet()); }
		};
		try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(clock), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build()))
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
			mailer.sync().sendMail(email("exhaust allowance"));
			clock.reads.drainPermits();
			final MailSend<Void> batch = mailer.async().sendMailsInSimpleBatch(emails);
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				assertThat(state.connections.get()).isEqualTo(2); // The dedicated batch connection remains open while it waits.
				assertThat(batch.getCompletion()).isNotDone();
			} finally {
				batch.requestCancellation();
			}
			assertThat(batch.getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS)).isInstanceOf(MailSendCancelledException.class);
			assertThat(supplied.get()).isEqualTo(1);
			assertThat(state.submissions.get()).isEqualTo(1);
			assertThat(outcomes).hasSize(2);
			assertThat(outcomes.get(1).getDiagnostics().orElseThrow().getRateLimitWait().isFailureObservedHere()).isTrue();
		}
	}

	@Test
	void pooledWaitHoldsNoLeaseAndCancellationDoesNotConsumeAllowance() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final State state = new State();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		try (Mailer mailer = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
			mailer.sync().sendMail(email("first"));
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> waiting = mailer.async().sendMail(email("waiting"));
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				assertThat(state.connections.get()).isEqualTo(1);
				assertThat(state.submissions.get()).isEqualTo(1);
				final LifecycleDelegatingTransport available = ModuleLoader.loadBatchModule().acquireTransport(
						mailer.getOperationalConfig().getClusterKey(), mailer.getSession(), true, null);
				available.signalTransportUsed(); // Pool-size one still has its lease available while the send waits at the rate gate.
			} finally {
				waiting.requestCancellation();
			}
			assertThat(waiting.getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS)).isInstanceOf(MailSendCancelledException.class);
			assertThat(outcomes.get(1).getDiagnostics().orElseThrow().getRateLimitWait().isFailureObservedHere()).isTrue();
			assertThat(outcomes.get(1).getSubmissionReceipt()).isEmpty();
			clock.now.set(PERIOD.toNanos());
			mailer.sync().sendMail(email("after cancellation"));
			assertThat(state.connections.get()).isEqualTo(1);
			assertThat(state.submissions.get()).isEqualTo(2);
		}
	}

	@Test
	void resumedRetryReservesAllowanceBeforeBorrowingItsPinnedConnection() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final RetryProviderTransport.State providerState = new RetryProviderTransport.State();
		final Session session = RetryProviderTransport.session(providerState);
		try (Mailer mailer = new MailerFromSessionBuilderImpl(ConfigLoader.builder().load(), limits).usingSession(session)
				.withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).withExpireAfter(Duration.ofMillis(60000)).withClaimTimeout(Duration.ofMillis(5000)).build())
				.withSendingLimitsConfig(SendingLimitsConfig.builder().withMessageRateLimit(1, PERIOD).withRateLimitGroup("account").build())
				.withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build())
				.buildMailer()) {
			final MailSend<MailSubmissionReceipt> waiting = mailer.async().sendMail(email("rate-gated retry"));
			try {
				// Initial reservation, initial invocation commitment, then the resumed invocation's rate gate.
				assertThat(clock.reads.tryAcquire(3, 10, SECONDS))
						.as("Rate gate reached; premature terminal failure: %s", waiting.getCompletion().handle((value, failure) -> failure).getNow(null))
						.isTrue();
				assertThat(providerState.invocations).hasValue(1);
				assertThat(waiting.getCompletion()).isNotDone();
				final LifecycleDelegatingTransport available = ModuleLoader.loadBatchModule().acquireTransport(
						mailer.getOperationalConfig().getClusterKey(), session, true, null);
				available.signalTransportUsed();
				clock.now.set(PERIOD.toNanos());
				limits.register("account", new SendingRateLimit(1, PERIOD), null, true, unused -> { }).wakeWaiters();
				assertThat(waiting.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
				assertThat(providerState.invocations).hasValue(2);
				assertThat(providerState.captures).hasValue(1);
			} finally {
				waiting.requestCancellation();
			}
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"ordinary", "batch", "callback"})
	void bothProviderInvocationsConsumeRecipientAllowance(final String scope) throws Exception {
		final AtomicLong time = new AtomicLong();
		final AtomicReference<Thread> sender = new AtomicReference<>();
		final FactorySendingLimits limits = new FactorySendingLimits(() -> {
			sender.set(Thread.currentThread());
			return time.get();
		});
		final RetryProviderTransport.State provider = new RetryProviderTransport.State();
		final SendingLimitsConfig account = SendingLimitsConfig.builder().withRecipientRateLimit(2, PERIOD).withRateLimitGroup("retry").build();
		final Email invoice = email("one recipient, two attempts");
		try (Mailer mailer = new MailerFromSessionBuilderImpl(ConfigLoader.builder().load(), limits)
				.usingSession(RetryProviderTransport.session(provider))
				.withSendingLimitsConfig(account)
				.withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofNanos(1)).build())
				.buildMailer()) {
			if ("batch".equals(scope)) {
				mailer.async().sendMailsInSimpleBatch(List.of(invoice)).getCompletion().get(5, SECONDS);
			} else if ("callback".equals(scope)) {
				mailer.withOpenConnection(connection -> connection.sendMail(invoice));
			} else {
				mailer.async().sendMail(invoice).getCompletion().get(5, SECONDS);
			}
			assertThat(provider.invocations).hasValue(2);
			assertThat(provider.captures).hasValue(1);

			// A 451 and its successful retry fill this window. A fresh send must wait for it to roll.
			sender.set(null);
			final MailSend<MailSubmissionReceipt> next = mailer.async().sendMail(email("next invoice"));
			try {
				final var completion = next.getCompletion();
				final long started = System.nanoTime();
				while (!completion.isDone() && !waitingForRate(sender.get())) {
					assertThat(System.nanoTime() - started).as("arrival at the rate gate").isLessThan(SECONDS.toNanos(5));
					Thread.sleep(1);
				}
				assertThat(provider.invocations).hasValue(2);
				assertThat(completion).isNotDone();
				time.set(PERIOD.toNanos());
				limits.register("retry", null, new SendingRateLimit(2, PERIOD), true, unused -> { }).wakeWaiters();
				assertThat(completion.get(5, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
				assertThat(provider.invocations).hasValue(3);
			} finally {
				next.requestCancellation();
			}
		}
	}

	private static boolean waitingForRate(final Thread worker) {
		return worker != null && worker.getState() == Thread.State.TIMED_WAITING
				&& stream(worker.getStackTrace()).anyMatch(frame -> frame.getClassName().equals(MailSendRateLimiter.class.getName()));
	}

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void retainedEmailUsesTheSelectedMailersRecipientLimit(final boolean batch) throws Exception {
		final SimpleJavaMail factory = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final Email oversized = factory.emailBuilder().copying(email("two recipients")).bcc("archive@example.org").buildEmail();
		final State selected = new State();
		try (var primary = new RecordingSmtpServer((peer, connection) -> peer.close());
			 Mailer fallback = builder(new FactorySendingLimits(), selected)
					 .withSendingLimitsConfig(SendingLimitsConfig.builder().withRecipientRateLimit(1, PERIOD).build()).buildMailer();
			 Mailer owner = factory.mailerBuilder().withSMTPServer("localhost", primary.port())
					 .withTransportStrategy(TransportStrategy.SMTP)
					 .withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
			if (batch) {
				assertThatThrownBy(() -> owner.sync().sendMailsInSimpleBatch(List.of(oversized)))
						.hasMessageContaining("2 envelope recipients");
			} else {
				assertThatThrownBy(() -> owner.withOpenConnection(sender -> sender.sendMail(oversized)))
						.hasMessageContaining("2 envelope recipients");
			}
			assertThat(selected.submissions).hasValue(0);
			owner.sync().sendMailsInSimpleBatch(List.of(email("one recipient")));
			assertThat(selected.submissions).hasValue(1);
			assertThat(primary.messages()).isEmpty();
		}
	}

	@Test
	void failedAcquisitionAndMimePreparationReleaseReservationButProviderFailureStaysCharged() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final State state = new State();
		state.failConnect.set(1);
		try (Mailer mailer = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build()).withValidationConfig(fixture.getValidationConfig().toBuilder().withMaximumEmailSize(1000).build())).buildMailer()) {
			assertThatThrownBy(() -> mailer.sync().sendMail(email("connection failure"))).isInstanceOf(RuntimeException.class);
			final Email tooLarge = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("MIME failure"))
					.withPlainText("x".repeat(2000)).buildEmail();
			assertThatThrownBy(() -> mailer.sync().sendMail(tooLarge)).isInstanceOf(RuntimeException.class);
			state.failSend.set(1);
			assertThatThrownBy(() -> mailer.sync().sendMail(email("provider failure"))).isInstanceOf(RuntimeException.class);
			assertThat(state.submissions.get()).isEqualTo(1);
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> waiting = mailer.async().sendMail(email("charged"));
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				assertThat(waiting.getCompletion()).isNotDone();
			} finally {
				clock.now.set(PERIOD.toNanos());
				limits.register("account", new SendingRateLimit(1, PERIOD), null, true, unused -> { }).wakeWaiters();
			}
			assertThat(waiting.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
			assertThat(state.submissions.get()).isEqualTo(2);
		}
	}

	@Test
	void recipientCostIncludesBccAdditionalHeadersDuplicatesAndEnvelopeOverridesBeforeAcquisition() throws Exception {
		final State state = new State();
		final FactorySendingLimits limits = new FactorySendingLimits();
		try (Mailer mailer = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRecipientRateLimit(3, PERIOD).build())).buildMailer()) {
			final SimpleJavaMail factory = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
			final Email fourRecipients = factory.emailBuilder().copying(email("duplicates"))
					.withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("archive@example.org").withType(RecipientType.BCC).build())
					.withHeader("To", "recipient@example.org, another@example.org").buildEmail();
			assertThatThrownBy(() -> mailer.sync().sendMail(fourRecipients)).hasMessageContaining("4 envelope recipients").hasMessageContaining("only 3");
			assertThat(state.connections.get()).isZero();
			final Email overridden = factory.emailBuilder().copying(fourRecipients).withOverrideReceivers(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("only@example.org").withType(RecipientType.TO).build()).buildEmail();
			mailer.sync().sendMail(overridden);
			assertThat(state.envelopes.get(0)).containsExactly("only@example.org");
		}
	}

	@Test
	void retainedBatchAndOpenConnectionWaitPerEmailWithoutReconnecting() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final State state = new State();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		try (Mailer mailer = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
			outcomes.add(outcome);
			clock.now.addAndGet(PERIOD.toNanos());
		}).build()).buildMailer()) {
			mailer.async().sendMailsInSimpleBatch(List.of(email("a"), email("b"))).getCompletion().get(5, SECONDS);
			mailer.withOpenConnection(sender -> {
				sender.sendMail(email("c"));
				sender.sendMail(email("d"));
			});
			assertThat(state.submissions.get()).isEqualTo(4);
			assertThat(state.connections.get()).isEqualTo(2);
			assertThat(outcomes).allSatisfy(outcome -> {
				assertThat(outcome.getDiagnostics().orElseThrow().getRateLimitWait().getElapsed()).isNotNull();
				assertThat(outcome.getDiagnostics().orElseThrow().getConnectionAcquisition().getElapsed()).isNull();
			});
		}
	}

	@Test
	void namedHistorySurvivesParticipantClosureAndAnotherFactoryRemainsIndependent() throws Exception {
		final SimpleJavaMail factory = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
		final AtomicInteger invoked = new AtomicInteger();
		try (Mailer first = factory.mailerBuilder().withSMTPServer("localhost", 25).withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup("account").withMessageRateLimit(1, PERIOD).build())
				.withCustomMailer(countingCustomMailer(invoked)).buildMailer()) {
			first.sync().sendMail(email("first"));
		}
		try (Mailer replacement = factory.mailerBuilder().withSMTPServer("localhost", 25).withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup("account").withMessageRateLimit(1, PERIOD).build())
				.withCustomMailer(countingCustomMailer(invoked)).buildMailer();
			 Mailer independent = SimpleJavaMail.withConfig(factory.getConfig()).mailerBuilder().withSMTPServer("localhost", 25)
					.withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup("account").withMessageRateLimit(1, PERIOD).build())
					.withCustomMailer(countingCustomMailer(invoked)).buildMailer()) {
			final MailSend<MailSubmissionReceipt> waiting = replacement.async().sendMail(email("replacement"));
			try {
				independent.sync().sendMail(email("independent"));
			} finally {
				waiting.requestCancellation();
			}
			assertThat(waiting.getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS)).isInstanceOf(MailSendCancelledException.class);
			assertThat(invoked.get()).isEqualTo(2);
		}
	}

	@Test
	void selectedClusterConfigurationSuppliesTheRuleRatherThanTheInvokingMailer() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final UUID cluster = UUID.randomUUID();
		final State firstState = new State();
		final State secondState = new State();
		try (Mailer first = updateMailer(builder(limits, firstState), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClusterKey(cluster).withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build()).withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRateLimitGroup("first").withMessageRateLimit(1, PERIOD).build()))
				.buildMailer();
			 Mailer second = updateMailer(builder(limits, secondState), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClusterKey(cluster).withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build()).withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRateLimitGroup("second").withMessageRateLimit(2, PERIOD).build()))
					.buildMailer()) {
			first.sync().sendMail(email("one"));
			first.sync().sendMail(email("two"));
			assertThat(firstState.submissions.get()).isEqualTo(1);
			assertThat(secondState.submissions.get()).isEqualTo(1);
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> third = first.async().sendMail(email("three"));
			// Whichever destination round-robin started with, one of the next two hits the exhausted one-message configuration.
			final MailSend<MailSubmissionReceipt> fourth = first.async().sendMail(email("four"));
			try {
				assertThat(clock.reads.tryAcquire(2, 5, SECONDS)).isTrue();
				clock.now.set(PERIOD.toNanos());
				limits.register("first", new SendingRateLimit(1, PERIOD), null, true, unused -> { }).wakeWaiters();
				limits.register("second", new SendingRateLimit(2, PERIOD), null, true, unused -> { }).wakeWaiters();
				third.getCompletion().get(5, SECONDS);
				fourth.getCompletion().get(5, SECONDS);
			} finally {
				third.requestCancellation();
				fourth.requestCancellation();
			}
			assertThat(firstState.submissions.get()).isEqualTo(2);
			assertThat(secondState.submissions.get()).isEqualTo(2);
		}
	}

	@Test
	void waitingParticipantDoesNotStartItsAuthenticatedProxyOrResetTheClosedParticipantsHistory() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		try (Mailer original = updateMailer(builder(limits, new State()), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build()))
				.withCustomMailer(countingCustomMailer(new AtomicInteger())).buildMailer()) {
			original.sync().sendMail(email("original"));
		}
		final Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "smtp.example.invalid");
		properties.setProperty("mail.smtp.port", "2525");
		final Session session = Session.getInstance(properties);
		final Provider provider = session.getProvider("smtp");
		try (AuthenticatedSocksTestPeer proxy = new AuthenticatedSocksTestPeer(AuthenticatedSocksTestPeer.Protocol.SMTP);
			 Mailer replacement = new MailerFromSessionBuilderImpl(ConfigLoaderTestHelper.emptyConfig(), limits).usingSession(session)
					.withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).build())
					.withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup("account").withMessageRateLimit(1, PERIOD).build())
					.withProxyConfig(SocksProxyConfig.builder().withHost("127.0.0.1").withPort(proxy.port())
							.withUsername("proxy-user").withPassword("proxy-secret").build()).buildMailer()) {
			assertThat(replacement.getSession()).isSameAs(session);
			assertThat(session.getProvider("smtp")).isSameAs(provider);
			assertThat(MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(session)).isTrue();
			assertThat(session.getProperty("mail.smtp.socks.port")).isEqualTo(Integer.toString(proxy.port()));
			assertThat(session.getProperties().get("mail.smtp.socketFactory.transport")).isNotNull();
			clock.reads.drainPermits();
			final MailSend<MailSubmissionReceipt> waiting = replacement.async().sendMail(email("waiting"));
			try {
				assertThat(clock.reads.tryAcquire(5, SECONDS)).isTrue();
				assertThat(waiting.getCompletion()).isNotDone();
				assertThat(proxy.accepted()).isZero();
				assertThat(proxy.authenticationAttempts()).isZero();
				assertThat(proxy.messages()).isZero();
			} finally {
				waiting.requestCancellation();
			}
			assertThat(waiting.getCompletion().handle((receipt, failure) -> failure).get(5, SECONDS))
					.isInstanceOf(MailSendCancelledException.class);
			assertThat(proxy.accepted()).isZero();
			assertThat(proxy.authenticationAttempts()).isZero();
			assertThat(proxy.messages()).isZero();
			proxy.assertHealthy();
		}
	}

	@Test
	void localAdapterRejectionDoesNotConsumeAnAttempt() throws Exception {
		final State state = new State();
		try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build())).buildMailer()) {
			final Email unsupported = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("unsupported"))
					.withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withTlsRequiredForOnwardDelivery().build()).buildEmail();
			assertThatThrownBy(() -> mailer.sync().sendMail(unsupported)).isInstanceOf(RuntimeException.class);
			mailer.sync().sendMail(email("ordinary"));
			assertThat(state.submissions.get()).isEqualTo(1);
		}
	}

	@Test
	void directSendsWithoutTheBatchModuleStillApplyLimitsBeforeConnecting() throws Exception {
		final Clock clock = new Clock();
		final State state = new State();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
			modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
			try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(clock), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRecipientRateLimit(1, PERIOD).build()))
					.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
				final Email oversized = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("too many"))
						.withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("archive@example.org").withType(RecipientType.BCC).build()).buildEmail();
				assertThatThrownBy(() -> mailer.sync().sendMail(oversized)).hasMessageContaining("2 envelope recipients");
				assertThat(state.connections.get()).isZero();
				mailer.sync().sendMail(email("first direct"));
				clock.now.set(PERIOD.toNanos());
				mailer.sync().sendMail(email("second direct"));
				assertThat(state.connections.get()).isEqualTo(2);
				assertThat(state.submissions.get()).isEqualTo(2);
				assertThat(clock.reads.availablePermits()).isEqualTo(4);
				assertThat(outcomes).filteredOn(MailSendOutcome::isSuccessful).hasSize(2)
						.allSatisfy(outcome -> assertThat(outcome.getDiagnostics().orElseThrow().getRateLimitWait().getElapsed()).isNotNull());
			}
		}
	}

	private static CustomMailer countingCustomMailer(final AtomicInteger invoked) {
		final CustomMailer custom = mock(CustomMailer.class);
		doAnswer(invocation -> { invoked.incrementAndGet(); return null; }).when(custom).sendMessage(any(), any(), any(), any());
		return custom;
	}

	@Test
	void poolSizeOneObserverCanSendAgainAfterTheFirstReservationAndLeaseAreReleased() throws Exception {
		final State state = new State();
		final AtomicReference<Mailer> owner = new AtomicReference<>();
		final AtomicInteger observations = new AtomicInteger();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(() -> 0), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(2, PERIOD).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
			outcomes.add(outcome);
			if (observations.incrementAndGet() == 1) {
				owner.get().sync().sendMail(email("reentrant"));
			}
		}).build()).buildMailer()) {
			owner.set(mailer);
			mailer.sync().sendMail(email("original"));
			assertThat(state.submissions.get()).isEqualTo(2);
			assertThat(state.connections.get()).isEqualTo(1);
			assertThat(outcomes).hasSize(2).allSatisfy(outcome -> assertThat(outcome.isSuccessful()).isTrue());
		}
	}

	@Test
	void groupedHeaderMembersCountIndividuallyBeforeTransportAcquisition() throws Exception {
		final State state = new State();
		try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(), state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withRecipientRateLimit(2, PERIOD).build())).buildMailer()) {
			final Email grouped = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("grouped"))
					.withHeader("Cc", "Team: a@example.org, b@example.org;").buildEmail();
			assertThatThrownBy(() -> mailer.sync().sendMail(grouped)).hasMessageContaining("3 envelope recipients");
			assertThat(state.connections.get()).isZero();
			assertThat(state.submissions.get()).isZero();
		}
	}

	@Test
	void customBatchStopsAtFirstFailureWithoutReadingUntouchedEmails() throws Exception {
		final AtomicInteger supplied = new AtomicInteger();
		final AtomicInteger invoked = new AtomicInteger();
		final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
		final CustomMailer custom = mock(CustomMailer.class);
		doAnswer(invocation -> {
			if (invoked.incrementAndGet() == 2) {
				throw new IllegalStateException("test callback rejection");
			}
			return null;
		}).when(custom).sendMessage(any(), any(), any(), any());
		final Iterable<Email> emails = () -> new Iterator<>() {
			@Override public boolean hasNext() { return supplied.get() < 3; }
			@Override public Email next() { return email("batch " + supplied.incrementAndGet()); }
		};
		try (Mailer mailer = updateMailer(builder(new FactorySendingLimits(() -> 0), new State()), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(2, PERIOD).build()))
				.withCustomMailer(custom).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
			assertThatThrownBy(() -> mailer.sync().sendMailsInSimpleBatch(emails)).isInstanceOf(RuntimeException.class);
			assertThat(supplied.get()).isEqualTo(2);
			assertThat(invoked.get()).isEqualTo(2);
			assertThat(outcomes).hasSize(2);
			assertThat(outcomes.get(0).isSuccessful()).isTrue();
			assertThat(outcomes.get(1).getDiagnostics().orElseThrow().getSubmission().isFailureObservedHere()).isTrue();
		}
	}

	@Test
	void loggingOnlyIgnoresLimitsAndAdmissionDoesNotReadAttachmentsAgain() throws Exception {
		final Clock clock = new Clock();
		final FactorySendingLimits limits = new FactorySendingLimits(clock);
		final State state = new State();
		final AtomicInteger reads = new AtomicInteger();
		final ByteArrayDataSource attachment = new ByteArrayDataSource(new byte[128], "application/octet-stream") {
			@Override public InputStream getInputStream() throws IOException {
				reads.incrementAndGet();
				return super.getInputStream();
			}
		};
		final Email attached = SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().copying(email("attachment"))
				.withAttachment("file.bin", attachment).buildEmail();
		try (Mailer unbounded = builder(new FactorySendingLimits(), new State()).buildMailer();
			 Mailer limited = updateMailer(builder(limits, state), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build())).buildMailer()) {
			unbounded.sync().sendMail(attached);
			final int baselineReads = reads.getAndSet(0);
			limited.sync().sendMail(attached);
			assertThat(reads.get()).isEqualTo(baselineReads);
		}
		final Clock loggingClock = new Clock();
		try (Mailer logging = updateMailer(builder(new FactorySendingLimits(loggingClock), new State()), fixture -> fixture.withSendingLimitsConfig(fixture.getSendingLimitsConfig().toBuilder().withMessageRateLimit(1, PERIOD).build()))
				.withTransportModeLoggingOnly(true).buildMailer()) {
			logging.sync().sendMail(email("log a"));
			logging.sync().sendMail(email("log b"));
			assertThat(loggingClock.reads.availablePermits()).isZero();
		}
	}

	private static MailerFromSessionBuilderImpl builder(final FactorySendingLimits limits, final State state) throws Exception {
		final Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.host", "localhost");
		properties.setProperty("mail.smtp.port", "25");
		properties.setProperty("mail.from", "sender@example.org");
		properties.put(State.class.getName(), state);
		final Session session = Session.getInstance(properties);
		final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", RecordingTransport.class.getName(), "test", "1");
		session.addProvider(provider);
		session.setProvider(provider);
		return new MailerFromSessionBuilderImpl(ConfigLoader.builder().load(), limits).usingSession(session).withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).withClaimTimeout(Duration.ofMillis(1000)).build())
				.withSendingLimitsConfig(SendingLimitsConfig.builder().withRateLimitGroup("account").build());
	}

	private static Email email(final String subject) {
		return SimpleJavaMail.withConfig(ConfigLoader.builder().load()).emailBuilder().startingBlank().from("sender@example.org")
				.withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("recipient@example.org").withType(RecipientType.TO).build()).withSubject(subject).withPlainText("test")
				.fixingMessageId("rate-test@example.org").fixingSentDate(Instant.EPOCH).buildEmail();
	}

	private static final class Clock implements LongSupplier {
		private final AtomicLong now = new AtomicLong();
		private final Semaphore reads = new Semaphore(0);
		@Override public long getAsLong() {
			reads.release();
			return now.get();
		}
	}

	private static final class State {
		private final AtomicInteger connections = new AtomicInteger();
		private final AtomicInteger submissions = new AtomicInteger();
		private final AtomicInteger failConnect = new AtomicInteger();
		private final AtomicInteger failSend = new AtomicInteger();
		private final List<List<String>> envelopes = new CopyOnWriteArrayList<>();
	}

	public static final class RecordingTransport extends Transport {
		private final State state;
		public RecordingTransport(final Session session, final URLName name) {
			super(session, name);
			state = (State) session.getProperties().get(State.class.getName());
		}
		@Override protected boolean protocolConnect(final String host, final int port, final String user, final String password) throws MessagingException {
			if (state.failConnect.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
				throw new MessagingException("test connection failure");
			}
			state.connections.incrementAndGet();
			return true;
		}
		@Override public void sendMessage(final Message message, final Address[] addresses) throws MessagingException {
			state.submissions.incrementAndGet();
			if (state.failSend.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
				throw new MessagingException("test provider failure");
			}
			state.envelopes.add(stream(addresses).map(Object::toString).collect(toList()));
			try {
				message.writeTo(new ByteArrayOutputStream());
			} catch (IOException failure) {
				throw new MessagingException("test serialization", failure);
			}
		}
	}
}
