package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider;
import org.simplejavamail.api.mailer.config.TransportStrategy;

import java.util.Properties;
import java.util.function.Supplier;

import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROPERTY;
import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_OAUTH2;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTPS_OAUTH2;

/**
 * Keeps OAuth2 credential validation separate from connection-time token resolution so providers remain lazy.
 */
public final class OAuth2AccessTokenResolver {

	/** Pass an SJM preset only for an owned Session; null selects the supplied Session's effective authentication mechanisms. */
	@Nullable
	static Supplier<String> validateConfiguration(@NotNull Properties sessionProperties,
			@NotNull Properties additionalProperties,
			@Nullable TransportStrategy transportStrategy,
			@Nullable OAuth2AccessTokenProvider explicitProvider) {
		final boolean fixedTokenConfigured = sessionProperties.getProperty(OAUTH2_TOKEN_PROPERTY) != null
				|| additionalProperties.getProperty(OAUTH2_TOKEN_PROPERTY) != null;
		final Object sessionProvider = sessionProperties.get(OAUTH2_TOKEN_PROVIDER_PROPERTY);
		final Object additionalProvider = additionalProperties.get(OAUTH2_TOKEN_PROVIDER_PROPERTY);
		final Object configuredProvider = selectProvider(explicitProvider, sessionProvider, additionalProvider);
		if (configuredProvider != null && transportStrategy == null && sessionProperties.getProperty("mail.transport.protocol") == null) {
			throw new IllegalArgumentException("Declare mail.transport.protocol on the supplied Session or through withProperty(...) "
					+ "before configuring an OAuth2 access-token provider, so Simple Java Mail can validate the selected authentication mechanisms.");
		}
		final boolean oauth2Transport = isOAuth2Transport(transportStrategy)
				|| (transportStrategy == null && hasOAuth2AuthenticationMechanism(sessionProperties));

		if (configuredProvider != null && !(configuredProvider instanceof Supplier)) {
			throw new MailerException(MailerException.INVALID_OAUTH2_TOKEN_PROVIDER);
		}
		if (configuredProvider != null && !oauth2Transport) {
			throw new MailerException(MailerException.OAUTH2_PROVIDER_REQUIRES_OAUTH2_STRATEGY);
		}
		if (oauth2Transport && fixedTokenConfigured && configuredProvider != null) {
			throw new MailerException(MailerException.CONFLICTING_OAUTH2_CREDENTIALS);
		}
		if (oauth2Transport && !fixedTokenConfigured && configuredProvider == null) {
			throw new MailerException(MailerException.MISSING_OAUTH2_TOKEN);
		}
		@SuppressWarnings("unchecked")
		final Supplier<String> provider = (Supplier<String>) configuredProvider;
		return provider;
	}

	@Nullable
	public static String resolveAccessToken(@NotNull Session session) {
		final Supplier<String> provider = captureAccessTokenProvider(session);
		return provider == null ? null : provider.get();
	}

	/** Captures the current credential source without obtaining a token or changing caller-owned property storage. */
	@Nullable
	static Supplier<String> captureAccessTokenProvider(@NotNull Session session) {
		return captureAccessTokenProvider(session, () -> { });
	}

	/** A supplied Session can run separate application callbacks for the provider and the fixed token. */
	@Nullable
	static Supplier<String> captureAccessTokenProvider(@NotNull final Session session, @NotNull final Runnable afterProviderLookup) {
		final Object provider = session.getProperties().get(OAUTH2_TOKEN_PROVIDER_PROPERTY);
		afterProviderLookup.run();
		final String fixedToken = session.getProperties().getProperty(OAUTH2_TOKEN_PROPERTY);
		if (provider != null && fixedToken != null) {
			throw new MailerException(MailerException.CONFLICTING_OAUTH2_CREDENTIALS);
		}
		if (provider == null) {
			return fixedToken == null ? null : () -> fixedToken;
		}
		if (!(provider instanceof Supplier)) {
			throw new MailerException(MailerException.INVALID_OAUTH2_TOKEN_PROVIDER);
		}
		return () -> resolveProvidedToken((Supplier<?>) provider);
	}

	private static String resolveProvidedToken(final Supplier<?> provider) {
		final Object providedToken;
		try {
			providedToken = provider.get();
		} catch (Error failure) {
			throw failure;
		} catch (Throwable failure) {
			// JVM providers can throw checked failures through Supplier. Keep the send's ordinary failure path.
			throw new MailerException(MailFailureKind.CONFIGURATION, MailerException.OAUTH2_TOKEN_PROVIDER_FAILED, failure);
		}
		if (!(providedToken instanceof String) || ((String) providedToken).trim().isEmpty()) {
			throw new MailerException(MailerException.BLANK_OAUTH2_TOKEN_FROM_PROVIDER);
		}
		return (String) providedToken;
	}

	@Nullable
	private static Object selectProvider(@Nullable Object explicitProvider,
			@Nullable Object sessionProvider,
			@Nullable Object additionalProvider) {
		Object selected = explicitProvider;
		selected = selectProvider(selected, sessionProvider);
		return selectProvider(selected, additionalProvider);
	}

	@Nullable
	private static Object selectProvider(@Nullable Object selected, @Nullable Object candidate) {
		if (candidate == null) {
			return selected;
		}
		if (selected != null && selected != candidate) {
			throw new MailerException(MailerException.MULTIPLE_OAUTH2_TOKEN_PROVIDERS);
		}
		return candidate;
	}

	private static boolean hasOAuth2AuthenticationMechanism(@NotNull Properties properties) {
		final String protocol = properties.getProperty("mail.transport.protocol");
		if (protocol == null) { return false; }
		final String authenticationMechanisms = properties.getProperty("mail." + protocol + ".auth.mechanisms");
		if (authenticationMechanisms == null) {
			return false;
		}
		for (String mechanism : authenticationMechanisms.split("[,\\s]+")) {
			if ("XOAUTH2".equalsIgnoreCase(mechanism)) {
				return true;
			}
		}
		return false;
	}

	static boolean isOAuth2Transport(@Nullable final TransportStrategy strategy) {
		return strategy == SMTP_OAUTH2 || strategy == SMTPS_OAUTH2;
	}

	private OAuth2AccessTokenResolver() {
	}
}
