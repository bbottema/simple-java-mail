package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.SimpleJavaMail;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_OAUTH2;

class OAuth2AccessTokenProviderTest {

	@ParameterizedTest
	@ValueSource(booleans = {false, true})
	void providerFailureSettlesTheSendAndLeavesShutdownRunnable(final boolean async) throws Exception {
		final IOException cause = new IOException("provider unreachable");
		final var result = new CompletableFuture<MailSendOutcome>();
		final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
		final var message = mail.emailBuilder().startingBlank().from("sender@example.test")
				.to("reader@example.test").withPlainText("fixture").buildEmail();
		try (var relay = new RecordingSmtpServer()) {
			final var mailer = mail.mailerBuilder().withSMTPServer("localhost", relay.port(), "fixture")
					.withTransportStrategy(SMTP_OAUTH2)
					.withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
					.withOAuth2AccessTokenProvider(failingProvider(cause))
					.withSendHandlers(MailSendHandlers.builder().withResultObserver(result::complete).build()).buildMailer();
			try {
				final Throwable failure;
				if (async) {
					final var send = mailer.async().sendMail(message);
					failure = ReplayBarrier.await(send.getCompletion().handle((receipt, error) -> error), "failed token supplier");
				} else {
					failure = catchThrowable(() -> mailer.sync().sendMail(message));
				}
				assertThat(failure).isInstanceOf(MailException.class).hasRootCause(cause);
				final var outcome = ReplayBarrier.await(result, "result after token failure");
				assertThat(outcome.getFailure()).containsSame(failure);
				assertThat(outcome.getSubmissionReceipt()).isEmpty();
				assertThat(relay.connectionCount()).isZero();
			} finally {
				ReplayBarrier.await(mailer.closeAsync(), "shutdown after token failure");
			}
		}
	}

	@Test
	void undeclaredProviderFailureMustReachTheMailerAsAMailFailure() throws Exception {
		final IOException failure = new IOException("provider unreachable");
		final Properties settings = new Properties();
		settings.put(OAUTH2_TOKEN_PROVIDER_PROPERTY, failingProvider(failure));
		final Session session = Session.getInstance(settings);
		assertThatThrownBy(() -> OAuth2AccessTokenResolver.resolveAccessToken(session))
				.isInstanceOf(MailException.class).hasCause(failure);
	}

	private static OAuth2AccessTokenProvider failingProvider(final IOException failure) {
		return new OAuth2AccessTokenProvider() {
			@Override
			@SneakyThrows
			public String getAccessToken() {
				throw failure;
			}
		};
	}

	@Test
	void regularMailerShouldStoreProviderWithoutResolvingIt() {
		AtomicInteger calls = new AtomicInteger();
		OAuth2AccessTokenProvider provider = new OAuth2AccessTokenProvider() {
			@Override
			public String getAccessToken() {
				return "token-" + calls.incrementAndGet();
			}

			@Override
			public String toString() {
				return "provider-diagnostic-marker";
			}
		};


		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withSMTPServer("smtp.example.com", 587, "user@example.com", null)
				.withTransportStrategy(SMTP_OAUTH2)
				.withOAuth2AccessTokenProvider(provider)
				.buildMailer();

		assertThat(calls).hasValue(0);
		assertThat(mailer.getSession().getProperties().get(OAUTH2_TOKEN_PROVIDER_PROPERTY)).isSameAs(provider);
		assertThat(mailer.getOperationalConfig().getOAuth2AccessTokenProvider()).isSameAs(provider);
		assertThat(mailer.getOperationalConfig().toString()).doesNotContain("provider-diagnostic-marker");
	}

	@Test
	void convenienceEntryPointShouldConfigureProvider() {
		OAuth2AccessTokenProvider provider = () -> "token";

		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withOAuth2AccessTokenProvider(provider)
				.withSMTPServer("smtp.example.com", 587, "user@example.com", null)
				.withTransportStrategy(SMTP_OAUTH2)
				.buildMailer();

		assertThat(mailer.getSession().getProperties().get(OAUTH2_TOKEN_PROVIDER_PROPERTY)).isSameAs(provider);
	}

	@Test
	void customSessionMailerShouldAcceptProvider() {
		Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		properties.setProperty("mail.smtp.auth.mechanisms", "XOAUTH2");
		properties.setProperty("mail.smtp.user", "user@example.com");
		Session session = Session.getInstance(properties);
		OAuth2AccessTokenProvider provider = () -> "token";

		Mailer mailer = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session)
				.withOAuth2AccessTokenProvider(provider)
				.buildMailer();

		assertThat(mailer.getSession()).isSameAs(session);
		assertThat(session.getProperties().get(OAUTH2_TOKEN_PROVIDER_PROPERTY)).isSameAs(provider);
	}

	@Test
	void customSessionProviderShouldRequireOAuth2AuthenticationMechanism() {
		Properties properties = new Properties();
		properties.setProperty("mail.transport.protocol", "smtp");
		Session session = Session.getInstance(properties);

		assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session)
				.withOAuth2AccessTokenProvider(() -> "token")
				.buildMailer())
				.isInstanceOf(MailException.class)
				.hasMessage(MailerException.OAUTH2_PROVIDER_REQUIRES_OAUTH2_STRATEGY);
	}

	@Test
	void fixedTokenAndProviderShouldBeRejected() {
		assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withSMTPServer("smtp.example.com", 587, "user@example.com", "fixed-token")
				.withTransportStrategy(SMTP_OAUTH2)
				.withOAuth2AccessTokenProvider(() -> "provided-token")
				.buildMailer())
				.isInstanceOf(MailException.class)
				.hasMessage(MailerException.CONFLICTING_OAUTH2_CREDENTIALS);
	}

	@Test
	void providerShouldRequireOAuth2TransportStrategy() {
		assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
				.withSMTPServer("smtp.example.com", 587, "user@example.com", null)
				.withTransportStrategy(TransportStrategy.SMTP_TLS)
				.withOAuth2AccessTokenProvider(() -> "provided-token")
				.buildMailer())
				.isInstanceOf(MailException.class)
				.hasMessage(MailerException.OAUTH2_PROVIDER_REQUIRES_OAUTH2_STRATEGY);
	}
}
