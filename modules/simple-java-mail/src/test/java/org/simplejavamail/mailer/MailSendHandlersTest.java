package org.simplejavamail.mailer;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import testutil.ConfigLoaderTestHelper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class MailSendHandlersTest {

	@Test
	void factoryFailureIsTheOriginalFailureAndNotifiesFixedHandlersBeforeAsyncCompletion() throws Exception {
		final RuntimeException injected = new IllegalArgumentException("factory failed");
		final List<MailSendOutcome> outcomes = new ArrayList<>();
		final UUID id = UUID.randomUUID();
		try (Mailer mailer = builder().withSendIdGenerator(() -> id)
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
				.withSendHandlersFactory(ignored -> { throw injected; }).buildMailer()) {
			final Throwable failure = mailer.async().sendMail(email()).getCompletion().handle((receipt, cause) -> cause).join();
			assertThat(failure).isSameAs(injected);
			assertThat(outcomes).hasSize(1);
			assertThat(outcomes.get(0).getObservationId()).isEqualTo(id);
			assertThat(outcomes.get(0).getFailure()).containsSame(injected);
			assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
		}
	}

	@Test
	void generatorFailureHasNoOutcomeAndAsyncReturnsAFailedHandle() throws Exception {
		final RuntimeException injected = new IllegalArgumentException("identity failed");
		final AtomicInteger factories = new AtomicInteger();
		final AtomicInteger results = new AtomicInteger();
		try (Mailer mailer = builder().withSendIdGenerator(() -> { throw injected; })
				.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> results.incrementAndGet()).build())
				.withSendHandlersFactory(id -> { factories.incrementAndGet(); return MailSendHandlers.builder().build(); }).buildMailer()) {
			assertThat(catchThrowable(() -> mailer.sync().sendMail(email()))).isSameAs(injected);
			assertThat(mailer.async().sendMail(email()).getCompletion().handle((receipt, failure) -> failure).join()).isSameAs(injected);
		}
		assertThat(factories).hasValue(0);
		assertThat(results).hasValue(0);
	}

	@Test
	void lazyBatchStopsAtFactoryFailureWithoutInitializingUntouchedEmails() throws Exception {
		final AtomicInteger factories = new AtomicInteger();
		final List<MailSendOutcome> results = new ArrayList<>();
		final RuntimeException injected = new IllegalStateException("second email setup");
		try (Mailer mailer = builder().withSendHandlers(MailSendHandlers.builder().withResultObserver(results::add).build())
				.withSendHandlersFactory(id -> {
					if (factories.incrementAndGet() == 2) { throw injected; }
					return MailSendHandlers.builder().build();
				}).buildMailer()) {
			assertThat(catchThrowable(() -> mailer.sync().sendMailsInSimpleBatch(Arrays.asList(email(), email(), email())))).isSameAs(injected);
		}
		assertThat(factories).hasValue(2);
		assertThat(results).hasSize(2);
		assertThat(results.get(0).isSuccessful()).isTrue();
		assertThat(results.get(1).getFailure()).containsSame(injected);
	}

	private static MailerRegularBuilder<?> builder() {
		return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder().withTransportModeLoggingOnly(true);
	}

	@Test
	void nullHookResultsAbortAndRehearsalDoesNotInitializeHandlers() throws Exception {
		final AtomicInteger factories = new AtomicInteger();
		final List<MailSendOutcome> results = new ArrayList<>();
		try (Mailer mailer = builder().withSendHandlers(MailSendHandlers.builder().withResultObserver(results::add).build())
				.withSendHandlersFactory(id -> { factories.incrementAndGet(); return null; }).buildMailer()) {
			mailer.rehearse(email());
			assertThat(factories).hasValue(0);
			assertThat(catchThrowable(() -> mailer.sync().sendMail(email()))).isInstanceOf(NullPointerException.class);
			assertThat(results).hasSize(1);
			assertThat(results.get(0).getObservationId()).isNotNull();
			assertThat(results.get(0).getSubmissionReceipt()).isEmpty();
		}
		try (Mailer mailer = builder().withSendIdGenerator(() -> null).withSendHandlersFactory(id -> {
			throw new AssertionError("factory must not run without ID");
		}).buildMailer()) {
			assertThat(mailer.async().sendMail(email()).getCompletion().handle((receipt, failure) -> failure).join())
					.isInstanceOf(NullPointerException.class);
		}
	}

	@Test
	void aConcurrentSendDuringHandlerCreationCannotChangeTheInitialId() throws Exception {
		final Email shared = email();
		try (Mailer other = builder().withProperty("mail.host", "localhost").buildMailer();
		     Mailer first = builder().withProperty("mail.host", "localhost").withSendHandlersFactory(ignored -> {
			     assertThat(shared.getId()).isNull();
			     other.async().sendMail(shared).getCompletion().orTimeout(15, TimeUnit.SECONDS).join();
			     assertThat(shared.getId()).isNotNull();
			     return MailSendHandlers.builder().build();
		     }).buildMailer()) {
			final var outcome = first.async().sendMail(shared).getOutcome().get(5, TimeUnit.SECONDS);
			assertThat(outcome.isSuccessful()).isTrue();
			assertThat(outcome.getInitialMessageId()).isNull();
		}
	}

	@Test
	void concurrentSendsHaveIndependentGeneratedCallbacksForTheSameEmail() throws Exception {
		final ExecutorService callers = Executors.newFixedThreadPool(4);
		final List<UUID> results = new CopyOnWriteArrayList<>();
		final AtomicInteger factories = new AtomicInteger();
		try (Mailer mailer = builder().withSendHandlersFactory(id -> {
			factories.incrementAndGet();
			return MailSendHandlers.builder().withResultObserver(outcome -> {
				assertThat(outcome.getObservationId()).isEqualTo(id);
				results.add(id);
			}).build();
		}).buildMailer()) {
			final Email shared = email();
			final List<CompletableFuture<?>> sends = new ArrayList<>();
			for (int i = 0; i < 12; i++) { sends.add(CompletableFuture.runAsync(() -> mailer.sync().sendMail(shared), callers)); }
			CompletableFuture.allOf(sends.toArray(new CompletableFuture<?>[0])).join();
		} finally { callers.shutdownNow(); }
		assertThat(factories).hasValue(12);
		assertThat(results).hasSize(12).doesNotHaveDuplicates();
	}

	private static Email email() {
		return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
				.from("from@example.org").to("to@example.org").withPlainText("handler scope").buildEmail();
	}
}
