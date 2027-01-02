package org.simplejavamail.internal.clisupport;

import jakarta.mail.internet.MimeMessage;
import org.bbottema.javareflection.valueconverter.IncompatibleTypeException;
import org.bbottema.javareflection.valueconverter.ValueConversionHelper;
import org.bbottema.javareflection.valueconverter.ValueFunction;
import org.bbottema.javareflection.valueconverter.converters.FileConverters;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.EmailStartingBuilder;
import org.simplejavamail.api.email.ExactEmailBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.internal.clisupport.CliEmailHelperBuilder;
import org.simplejavamail.api.internal.clisupport.CliEmailRecipientBuilder;
import org.simplejavamail.api.internal.clisupport.CliMailerConfigurationBuilder;
import org.simplejavamail.internal.config.ServerPublicKeyPins;
import org.simplejavamail.api.internal.clisupport.model.Cli;
import org.simplejavamail.api.internal.clisupport.model.CliBuilderApiType;
import org.simplejavamail.api.internal.clisupport.model.CliCommandType;
import org.simplejavamail.api.internal.clisupport.model.CliDeclaredOptionSpec;
import org.simplejavamail.api.internal.clisupport.model.CliReceivedCommand;
import org.simplejavamail.api.internal.clisupport.model.CliReceivedOptionData;
import org.simplejavamail.email.internal.ExactEmlValidator;
import org.simplejavamail.internal.clisupport.valueinterpreters.MessageFilePathToMimeMessageFunction;
import org.simplejavamail.internal.clisupport.valueinterpreters.PemFilePathToX509CertificateFunction;
import org.simplejavamail.internal.clisupport.valueinterpreters.StringToFileFunction;
import org.simplejavamail.internal.util.MiscUtil;
import org.simplejavamail.recipient.internal.MailboxInterpretation;
import org.slf4j.Logger;
import picocli.CommandLine.ParseResult;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.Method;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static java.lang.String.format;
import static java.util.Arrays.asList;
import static org.bbottema.javareflection.TypeUtils.containsAnnotation;
import static org.simplejavamail.internal.util.Preconditions.assumeTrue;
import static org.slf4j.LoggerFactory.getLogger;

/**
 * Converts a successfully parsed, non-help Picocli command into ordered builder invocations.
 * Each supplied occurrence retains its own arguments before conversion to the exact builder parameter types.
 */
class CliCommandLineConsumer {
    
    private static final Logger LOGGER = getLogger(CliCommandLineConsumer.class);
    
    // we reach here when terminal input was value and no help was requested
    static CliReceivedCommand consumeCommandLineInput(ParseResult providedCommand, @SuppressWarnings("SameParameterValue") Iterable<CliDeclaredOptionSpec> declaredOptions) {
        return consumeCommandLineInput(providedCommand, declaredOptions, null);
    }

    /** Picocli can consume an unknown option as an optional username or password. Check ownership before converting any values. */
    private static void rejectMisplacedPinOptions(CliOptionOccurrences occurrences, Map<String, CliDeclaredOptionSpec> options) {
        for (var occurrence : occurrences.occurrences()) {
            var option = options.get(occurrence.optionName());
            if (!option.applicableToRootCommand(List.of(CliBuilderApiType.MAILER))) { continue; }
            var parameters = option.getPossibleOptionValues();
            var arguments = occurrence.arguments();
            for (int i = 0; i < Math.min(arguments.size(), parameters.size()); i++) {
                if (!parameters.get(i).isRequired() && arguments.get(i).startsWith(CliSupport.PINS_WITH_EQUALS)) {
                    throw CliSupport.invalidPinArguments();
                }
            }
        }
    }

    static CliReceivedCommand consumeCommandLineInput(ParseResult providedCommand, Iterable<CliDeclaredOptionSpec> declaredOptions,
            final SimpleJavaMail factory) {
        assumeTrue(providedCommand.hasSubcommand(), "Command was empty, expected one of: " + Arrays.toString(CliCommandType.values()));
        
        final ParseResult mailCommand = providedCommand.subcommand();
        final String commandName = mailCommand.commandSpec().name();
        final CliCommandType matchedCommand = commandName.equals(CliCommandLineProducer.PROBE_RECIPIENTS)
                ? CliCommandType.probe_recipients : CliCommandType.valueOf(commandName);
        final Map<String, CliDeclaredOptionSpec> declaredOptionsByName = new HashMap<>();
        for (CliDeclaredOptionSpec declaredOption : declaredOptions) {
            declaredOptionsByName.put(declaredOption.getName(), declaredOption);
        }
        final CliOptionOccurrences occurrences = (CliOptionOccurrences) mailCommand.commandSpec().userObject();
        rejectMisplacedPinOptions(occurrences, declaredOptionsByName);
    
		LOGGER.debug("processing mail command: {}", matchedCommand);
		
        List<CliReceivedOptionData> receivedOptions = new ArrayList<>();
        for (CliOptionOccurrences.Occurrence occurrence : occurrences.occurrences()) {
            final CliDeclaredOptionSpec declaredOption = declaredOptionsByName.get(occurrence.optionName());
			final Method sourceMethod = declaredOption.getSourceMethod();
			final int mandatoryParameters = MiscUtil.countMandatoryParameters(sourceMethod);
			final List<String> providedStringValues = new ArrayList<>(occurrence.arguments());
            assumeTrue(providedStringValues.size() >= mandatoryParameters,
                    format("provided %s arguments for '%s', but need at least %s", providedStringValues.size(), declaredOption, mandatoryParameters));
            assumeTrue(providedStringValues.size() <= sourceMethod.getParameterTypes().length,
                    format("provided %s arguments for '%s', but need at most %s", providedStringValues.size(), declaredOption, sourceMethod.getParameterTypes().length));
			receivedOptions.add(new CliReceivedOptionData(declaredOption, convertProvidedOptionValues(providedStringValues, sourceMethod, factory)));
        }
        
        final var command = CliReceivedCommand.builder()
                .matchedCommand(matchedCommand)
                .receivedOptions(receivedOptions)
                .authenticationRequested(mailCommand.matchedOptionValue(CliCommandLineProducer.AUTHENTICATE_OPTION, false))
                .allRoutes(mailCommand.matchedOptionValue(CliCommandLineProducer.ALL_ROUTES, false));
        if (matchedCommand == CliCommandType.probe_recipients) {
            final String sender = mailCommand.matchedOptionValue(CliCommandLineProducer.SENDER, null);
            command.sender(sender == null ? null : probeMailbox(sender, "--sender"));
            command.recipients(probeRecipients(mailCommand, factory));
        }
        return command.build();
    }

    private static List<Recipient> probeRecipients(final ParseResult command, final SimpleJavaMail factory) {
        final String[] inputs = command.matchedOptionValue(CliCommandLineProducer.RECIPIENT, new String[0]);
        final var recipients = factory.recipientsBuilder();
        for (int i = 0; i < inputs.length; i++) {
            try {
                recipients.withRecipientsWithDefaultName(null, null, inputs[i]);
            } catch (IllegalArgumentException invalidList) {
                throw new IllegalArgumentException("Supply a valid mailbox or address list for --recipient #" + (i + 1) + ".");
            }
        }
        final List<Recipient> addresses = recipients.buildRecipients();
        if (addresses.isEmpty()) {
            throw new IllegalArgumentException("Supply at least one --recipient mailbox to check.");
        }
        for (int i = 0; i < addresses.size(); i++) {
            probeMailbox(addresses.get(i).getAddress(), "--recipient mailbox #" + (i + 1));
        }
        return addresses;
    }

    private static String probeMailbox(final String address, final String option) {
        try {
            return ExactEmlValidator.parseMailbox(address, option).getAddress();
        } catch (IllegalArgumentException invalidAddress) {
            // The validator's exception includes the address. Diagnostic output identifies only the option and position.
            throw new IllegalArgumentException("Supply one valid mailbox for " + option + ".");
        }
    }
	
	static List<Object> convertProvidedOptionValues(List<String> providedStringValues, Method m) {
        return convertProvidedOptionValues(providedStringValues, m, null);
    }

    static List<Object> convertProvidedOptionValues(List<String> providedStringValues, Method m, final SimpleJavaMail factory) {
		List<Object> providedValuesConverted = new ArrayList<>();
		
		final Annotation[][] annotations = m.getParameterAnnotations();
		final Class<?>[] declaredParameters = m.getParameterTypes();
		int mandatoryParameters = MiscUtil.countMandatoryParameters(m);
		
		for (int i = 0; i < declaredParameters.length; i++) {
			final boolean required = !containsAnnotation(asList(annotations[i]), Cli.Optional.class);
			Object providedValueConverted = null;
			if (required || providedStringValues.size() > mandatoryParameters) {
				final String source = providedStringValues.remove(0);
				// Composed recipients already interpret complete lists. Pre-splitting here corrupts quoted names and groups.
				if (declaredParameters[i] == String[].class && CliEmailRecipientBuilder.class.isAssignableFrom(m.getDeclaringClass())) {
					providedValueConverted = new String[]{source};
				} else if (declaredParameters[i] == String[].class && ExactEmailBuilder.class.isAssignableFrom(m.getDeclaringClass())
						&& m.getName().equals("withEnvelopeRecipients")) {
					providedValueConverted = MailboxInterpretation.splitEnvelopeEntries(source);
				} else {
					providedValueConverted = parseStringInput(source, declaredParameters[i], factory, m);
				}
			}
			providedValuesConverted.add(providedValueConverted);
			mandatoryParameters = required ? mandatoryParameters - 1 : mandatoryParameters;
		}
		
		return providedValuesConverted;
	}
    
    private static Object parseStringInput(@NotNull String stringValue, @NotNull Class<?> targetType,
            final SimpleJavaMail factory, final Method owner) {
		if (targetType == String[].class) {
			if (owner.getDeclaringClass() == CliMailerConfigurationBuilder.class && owner.getName().equals("withServerPublicKeyPins")) {
				return ServerPublicKeyPins.parse(stringValue).stream().sorted().toArray(String[]::new);
			}
			return MiscUtil.extractEmailAddresses(stringValue);
		}
		try {
            if (targetType == MimeMessage.class) {
                if (factory == null) {
                    return new MessageFilePathToMimeMessageFunction().convertValue(stringValue);
                }
                final boolean importsMime = (owner.getDeclaringClass() == EmailStartingBuilder.class
                        && (owner.getName().startsWith("replying") || owner.getName().equals("copying")))
                        || owner.getDeclaringClass() == CliEmailHelperBuilder.class;
                return new MessageFilePathToMimeMessageFunction(factory, importsMime).convertValue(stringValue);
            }
			if (targetType == X509Certificate.class) {
				return new PemFilePathToX509CertificateFunction().convertValue(stringValue);
			}
			// Keep filesystem operations outside the shared graph monitor, including File.exists().
			for (ValueFunction<File, ?> converter : FileConverters.FILE_CONVERTERS) {
				if (converter.getTargetType() == targetType) {
					return converter.convertValue(new StringToFileFunction().convertValue(stringValue));
				}
			}
			// Parse at the declared numeric width; generic conversion can coerce booleans or narrow numbers.
			if (targetType == int.class || targetType == Integer.class) {
				return Integer.valueOf(stringValue);
			}
			if (targetType == long.class || targetType == Long.class) {
				return Long.valueOf(stringValue);
			}
			if (targetType == double.class || targetType == Double.class) {
				return Double.valueOf(stringValue);
			}
			// java-reflection lazily rebuilds its shared conversion graph when an enum is first used.
			synchronized (ValueConversionHelper.class) {
				return ValueConversionHelper.convert(stringValue, targetType);
			}
		} catch (IncompatibleTypeException | NumberFormatException e) {
			LOGGER.error("Unable to parse one command-line value as {}", targetType.getName());
			throw new CliExecutionException("Unable to parse a command-line value as " + targetType.getSimpleName(), e);
		}
	}
    
}
