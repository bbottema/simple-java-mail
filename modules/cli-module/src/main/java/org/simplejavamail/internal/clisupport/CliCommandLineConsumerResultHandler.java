package org.simplejavamail.internal.clisupport;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.internal.clisupport.CliMailerConfigurationBuilder;
import org.simplejavamail.api.internal.clisupport.model.CliBuilderApiType;
import org.simplejavamail.api.internal.clisupport.model.CliReceivedCommand;
import org.simplejavamail.api.internal.clisupport.model.CliReceivedOptionData;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailerGenericBuilder;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpProbe;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.internal.util.SmtpDiagnosticText;
import org.simplejavamail.internal.util.SmtpProbeReports;
import org.slf4j.Logger;

import java.io.PrintStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;

import static java.lang.String.format;
import static org.slf4j.LoggerFactory.getLogger;

/**
 * Turns one parsed CLI command into the corresponding Email/Mailer builder flow and waits for its terminal result.
 * Mailer ownership stays outside this class: one-shot execution receives a close-after-command provider while daemon
 * execution receives a profile-keyed lease, keeping operation semantics identical across both routes.
 * Probe reports go to the request's output stream, never process-global stdout.
 */
class CliCommandLineConsumerResultHandler {

	private static final Logger LOGGER = getLogger(CliCommandLineConsumerResultHandler.class);

	static CliExitCode executeReceivedCommand(final CliReceivedCommand cliReceivedCommand,
			final CliExecutionEnvironment environment, final byte[] profileKey, final PrintStream out) {
		LOGGER.debug("invoking Builder API in order of provided options...");

		final List<CliReceivedOptionData> receivedOptions = cliReceivedCommand.getReceivedOptions();
		switch (cliReceivedCommand.getMatchedCommand()) {
			case send -> sendEmail(receivedOptions, environment, profileKey);
			case validate -> validateEmail(receivedOptions, environment, profileKey);
			case connect -> testConnection(receivedOptions, environment, profileKey);
			case probe, probe_recipients -> {
				return runProbe(cliReceivedCommand, environment, profileKey, out);
			}
		}
		return CliExitCode.SUCCESS;
	}

	private static void sendEmail(final List<CliReceivedOptionData> receivedOptions,
			final CliExecutionEnvironment environment, final byte[] profileKey) {
		final Object selectedEmailBuilder = applyBuilderOptions(receivedOptions, CliBuilderApiType.EMAIL,
				environment.simpleJavaMail().emailBuilder());
		final MailerGenericBuilder<?> mailerBuilder = applyBuilderOptions(receivedOptions, CliBuilderApiType.MAILER,
				environment.simpleJavaMail().mailerBuilder());
		final Email email = buildSelectedEmail(selectedEmailBuilder);
		final CliMailerProfile profile = CliMailerProfile.create(environment.config(), receivedOptions, profileKey,
				environment.configurationWorkingDirectory());
		try (MailerProvider.Lease lease = environment.mailerProvider().acquire(profile, mailerBuilder::buildMailer)) {
			lease.mailer().sync().sendMail(email);
		}
	}

	private static void testConnection(final List<CliReceivedOptionData> receivedOptions,
			final CliExecutionEnvironment environment, final byte[] profileKey) {
		final MailerGenericBuilder<?> mailerBuilder = applyBuilderOptions(receivedOptions, CliBuilderApiType.MAILER,
				environment.simpleJavaMail().mailerBuilder());
		final CliMailerProfile profile = CliMailerProfile.create(environment.config(), receivedOptions, profileKey,
				environment.configurationWorkingDirectory());
		try (MailerProvider.Lease lease = environment.mailerProvider().acquire(profile, mailerBuilder::buildMailer)) {
			lease.mailer().sync().testConnection();
		}
	}

	private static CliExitCode runProbe(final CliReceivedCommand command, final CliExecutionEnvironment environment,
			final byte[] profileKey, final PrintStream out) {
		final List<CliReceivedOptionData> options = command.getReceivedOptions();
		final MailerGenericBuilder<?> builder = applyBuilderOptions(options, CliBuilderApiType.MAILER,
				environment.simpleJavaMail().mailerBuilder());
		final CliMailerProfile profile = CliMailerProfile.create(environment.config(), options, profileKey,
				environment.configurationWorkingDirectory());
		try (MailerProvider.Lease lease = environment.mailerProvider().acquire(profile, builder::buildMailer)) {
			final SmtpProbe.Sync request = lease.mailer().sync().probe();
			final SmtpProbe.Sync probe = command.isAuthenticationRequested() ? request.withAuthentication() : request;
			if (command.getSender() != null) {
				probe.withEnvelopeSender(command.getSender());
			}
			final boolean successful = printProbe(command, probe, out);
			return successful ? CliExitCode.SUCCESS : CliExitCode.COMMAND_FAILED;
		}
	}

	private static boolean printProbe(final CliReceivedCommand command, final SmtpProbe.Sync probe, final PrintStream out) {
		if (command.isAllRoutes()) {
			final var routes = probe.allRoutes();
			final MailRouteReport<?> report = command.getRecipients() == null
					? routes.connection() : routes.recipients(command.getRecipients());
			int number = 0;
			for (var route : report.getRoutes()) {
				out.printf("Route #%d (stage %d)%n", ++number, route.getStage());
				if ((command.getRecipients() != null || route.getResult().isEmpty()) && route.getSmtpHost() != null) {
					final String port = route.getSmtpPort() == null ? "" : ":" + route.getSmtpPort();
					out.println("Endpoint: " + SmtpDiagnosticText.display(route.getSmtpHost()) + port);
				}
				route.getResult().ifPresentOrElse(result -> printProbeResult(result, out),
						() -> out.println(route.getFailureDescription()));
			}
			if (report.isInterrupted()) {
				out.println("The route inspection was interrupted. The individual results above are still available.");
			}
			return report.isSuccessful();
		}
		if (command.getRecipients() != null) {
			final var report = probe.recipients(command.getRecipients());
			printProbeResult(report, out);
			return report.isSuccessful();
		}
		final SmtpConnectionReport report = probe.connection();
		out.println(report);
		return report.isSuccessful();
	}

	private static void printProbeResult(final Object result, final PrintStream out) {
		// Other failures before MAIL FROM also leave the sender absent. Keep their original remedy.
		if (result instanceof SmtpRecipientProbeReport report && SmtpProbeReports.MISSING_SENDER.equals(report.getFailureDescription())) {
			out.println(report.toBuilder().failureDescription("Cannot determine the return mailbox. Add --sender <mailbox>.").build());
		} else {
			out.println(result);
		}
	}

	private static void validateEmail(final List<CliReceivedOptionData> receivedOptions,
			final CliExecutionEnvironment environment, final byte[] profileKey) {
		final Object selectedEmailBuilder = applyBuilderOptions(receivedOptions, CliBuilderApiType.EMAIL,
				environment.simpleJavaMail().emailBuilder());
		final MailerGenericBuilder<?> mailerBuilder = applyBuilderOptions(receivedOptions, CliBuilderApiType.MAILER,
				environment.simpleJavaMail().mailerBuilder());
		final Email email = buildSelectedEmail(selectedEmailBuilder);
		final CliMailerProfile profile = CliMailerProfile.create(environment.config(), receivedOptions, profileKey,
				environment.configurationWorkingDirectory());
		final Optional<MailerProvider.Lease> existing = environment.mailerProvider().tryAcquireExisting(profile);
		if (existing.isPresent()) {
			try (MailerProvider.Lease lease = existing.get()) {
				lease.mailer().validate(email);
			}
		} else {
			((CliMailerConfigurationBuilder) mailerBuilder).validateEmailForCli(email);
		}
	}

	@NotNull
	private static Email buildSelectedEmail(@NotNull final Object selectedEmailBuilder) {
		if (selectedEmailBuilder instanceof EmailPopulatingBuilder) {
			return ((EmailPopulatingBuilder) selectedEmailBuilder).buildEmail();
		}
		if (selectedEmailBuilder instanceof ExactEmailBuilder) {
			return ((ExactEmailBuilder) selectedEmailBuilder).buildEmail();
		}
		throw new CliExecutionException(
				"The selected email options did not produce a completable email builder",
				new IllegalStateException("Unsupported email builder: " + selectedEmailBuilder.getClass().getName()));
	}

	@SuppressWarnings("unchecked")
	private static <T> T applyBuilderOptions(final List<CliReceivedOptionData> receivedOptions,
			final CliBuilderApiType builderApiType, final Object initialBuilderInstance) {
		LOGGER.debug("\t{}", initialBuilderInstance.getClass().getSimpleName());
		Object currentBuilder = initialBuilderInstance;
		for (CliReceivedOptionData option : receivedOptions) {
			if (option.determineTargetBuilderApi() == builderApiType) {
				currentBuilder = invokeBuilderOption(currentBuilder, option);
			}
		}
		return (T) currentBuilder;
	}

	private static Object invokeBuilderOption(final Object currentBuilder, final CliReceivedOptionData option) {
		try {
			LOGGER.debug("\t\t.{}(<redacted>)", option.getDeclaredOptionSpec().getSourceMethod().getName());
			final Method sourceMethod = resolveDeserializedSourceMethod(option.getDeclaredOptionSpec().getSourceMethod());
			return sourceMethod.invoke(currentBuilder, option.getProvidedOptionValues().toArray());
		} catch (IllegalArgumentException e) {
			throw new CliExecutionException(
					formatCliInvocationError(CliExecutionException.WRONG_CURRENT_BUILDER, option), e);
		} catch (IllegalAccessException | InvocationTargetException e) {
			throw new CliExecutionException(
					formatCliInvocationError(CliExecutionException.ERROR_INVOKING_BUILDER_API, option), e);
		} catch (NoSuchMethodException e) {
			throw new CliExecutionException("This should never happen", e);
		}
	}

	/** Rebinds the deserialized method descriptor to the reflection object owned by this JVM. */
	@NotNull
	private static Method resolveDeserializedSourceMethod(@NotNull final Method sourceMethod) throws NoSuchMethodException {
		return sourceMethod.getDeclaringClass().getDeclaredMethod(sourceMethod.getName(), sourceMethod.getParameterTypes());
	}

	private static String formatCliInvocationError(final String exceptionTemplate, final CliReceivedOptionData option) {
		return format(exceptionTemplate, "<redacted>", option.getDeclaredOptionSpec().getName());
	}
}
