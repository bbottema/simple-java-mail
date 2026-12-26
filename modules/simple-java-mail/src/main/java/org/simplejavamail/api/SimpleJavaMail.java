package org.simplejavamail.api;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.converter.ConfiguredEmailConverter;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.IRecipientBuilder;
import org.simplejavamail.api.email.IRecipientsBuilder;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.internal.clisupport.model.Cli;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerFromSessionBuilder;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.converter.internal.ConfiguredEmailConverterImpl;
import org.simplejavamail.email.internal.EmailStartingBuilderImpl;
import org.simplejavamail.integration.internal.MailIntegrationImpl;
import org.simplejavamail.mailer.internal.FactoryMailerRuntime;
import org.simplejavamail.mailer.internal.MailerFromSessionBuilderImpl;
import org.simplejavamail.mailer.internal.MailerRegularBuilderImpl;
import org.simplejavamail.recipient.internal.RecipientBuilderImpl;
import org.simplejavamail.recipient.internal.RecipientsBuilderImpl;

import static java.util.Objects.requireNonNull;

/**
 * Start with {@code SimpleJavaMail.fromDefaults()}, compose with {@code mail.emailBuilder().startingBlank()}, and send
 * through a reusable {@code Mailer} created by {@code mail.mailerBuilder()}. Choose {@code mailer.sync().sendMail(email)}
 * or {@code mailer.async().sendMail(email)}; close the Mailer during application shutdown.
 * <p>
 * Every builder from this entry point uses one immutable configuration snapshot.
 * <p>
 * Keep one instance in application scope and request a fresh builder for each independent construction flow. The factory owns no Mailer resources and does
 * not reload configuration. It retains factory-local sending-limit history so participating Mailers can share allowance without sharing executors or pools.
 * <p>
 * A snapshot can also contain {@code simplejavamail.locked.} settings, for example a fixed company relay or archive BCC. Every Mailer created by this
 * factory inherits those restrictions. Ordinary builder customization remains available; conflicting locked values are rejected and required recipients
 * remain in the actual submission envelope. Creating a separate, independently configured factory remains possible.
 */
public final class SimpleJavaMail {

	private final SimpleJavaMailConfig config;
	private final FactoryMailerRuntime runtime;

	private SimpleJavaMail(@NotNull final SimpleJavaMailConfig config) {
		this.config = requireNonNull(config, "config");
		this.runtime = new FactoryMailerRuntime(config);
	}

	/**
	 * Uses the conventional {@code simplejavamail.properties}, environment-variable, and system-property sources in that order. The immutable snapshot is
	 * initialized lazily on first use. Spring configuration is never consulted by this method.
	 *
	 * @return The conventional configured factory.
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public static SimpleJavaMail fromDefaults() {
		return DefaultsHolder.INSTANCE;
	}

	/**
	 * Creates a factory for an explicit immutable configuration snapshot.
	 *
	 * @param config The snapshot used by every builder produced by the factory.
	 * @return A configured factory independent from every other factory.
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public static SimpleJavaMail withConfig(@NotNull final SimpleJavaMailConfig config) {
		return new SimpleJavaMail(config);
	}

	/**
	 * Returns the exact immutable snapshot used to create every builder from this factory. It does not include later builder overrides or generated runtime
	 * defaults. Use {@link SimpleJavaMailConfig#getDiagnostics()} for safe property-source diagnostics and {@link Mailer#getOperationalConfig()} to inspect a
	 * built Mailer's effective operational settings.
	 *
	 * @return This factory's configuration snapshot.
	 */
	@NotNull
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public SimpleJavaMailConfig getConfig() {
		return config;
	}

	/**
	 * @return A fresh email starter governed by {@link EmailStartingBuilder}.
	 * @see EmailStartingBuilder
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public EmailStartingBuilder emailBuilder() {
		return new EmailStartingBuilderImpl(config, runtime.smime());
	}

	/**
	 * @return A conversion entry point that creates email builders from this factory's configuration snapshot.
	 * @see ConfiguredEmailConverter
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public ConfiguredEmailConverter converter() {
		return new ConfiguredEmailConverterImpl(config, runtime.smime());
	}

	/**
	 * Connect your application's queue to a Mailer. You can save a finished email now, turn a job
	 * into an email later or let a worker prepare and send it in one call.
	 *
	 * @return The integration helpers for this factory.
	 * @see MailIntegration
	 */
	@NotNull
	@Cli.ExcludeApi(reason = "Integration callbacks are supplied by the Java application")
	public MailIntegration integration() {
		return new MailIntegrationImpl(this);
	}

	/**
	 * @return A fresh regular Mailer builder governed by {@link MailerRegularBuilder}.
	 * @see MailerRegularBuilder
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public MailerRegularBuilder<?> mailerBuilder() {
		return new MailerRegularBuilderImpl(config, runtime);
	}

	/**
	 * Creates a fresh Mailer builder around the caller-provided Session.
	 *
	 * @see MailerFromSessionBuilder#usingSession(Session)
	 */
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public MailerFromSessionBuilder<?> mailerBuilder(@NotNull final Session session) {
		return new MailerFromSessionBuilderImpl(config, runtime).usingSession(session);
	}

	/** @return A fresh builder for one recipient and its optional certificate and delivery-notification preferences. */
	@NotNull
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public IRecipientBuilder recipientBuilder() {
		return new RecipientBuilderImpl();
	}

	/** @return A fresh builder for recipients with shared defaults and overrides. */
	@NotNull
	@Cli.ExcludeApi(reason = "This API is specifically for Java use")
	public IRecipientsBuilder recipientsBuilder() {
		return new RecipientsBuilderImpl();
	}

	private static final class DefaultsHolder {
		private static final SimpleJavaMail INSTANCE = new SimpleJavaMail(ConfigLoader.builder()
				.withClasspathResource(ConfigLoader.DEFAULT_CONFIG_FILENAME)
				.withEnvironmentVariables()
				.withSystemProperties()
				.load());
	}
}
