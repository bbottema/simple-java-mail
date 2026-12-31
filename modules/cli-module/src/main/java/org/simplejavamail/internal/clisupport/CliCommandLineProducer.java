package org.simplejavamail.internal.clisupport;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.clisupport.model.CliBuilderApiType;
import org.simplejavamail.api.internal.clisupport.model.CliDeclaredOptionSpec;
import org.simplejavamail.api.internal.clisupport.model.CliDeclaredOptionValue;
import org.simplejavamail.internal.clisupport.therapijavadoc.TherapiJavadocHelper;
import picocli.CommandLine;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;

import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static java.lang.String.format;
import static org.simplejavamail.internal.clisupport.BuilderApiToPicocliCommandsMapper.colorizeOptionsInText;
import static org.simplejavamail.internal.clisupport.CliColorScheme.COMMAND_OPTION_STYLE;
import static org.simplejavamail.internal.clisupport.CliColorScheme.OPTION_VALUE_STYLE;
import static org.simplejavamail.internal.util.ListUtil.getFirst;

/**
 * Builds a fresh Picocli command tree from the generated builder-API option model.
 * Each builder option receives both its executable form and an option-specific help command backed by runtime Javadoc.
 */
class CliCommandLineProducer {
    
    static final String OPTION_HELP_POSTFIX = "--help";
    static final String EMPTY_PARAM_LABEL = "<empty>";
    static final String AUTHENTICATE_OPTION = "--authenticate";
    static final String ALL_ROUTES = "--all-routes";
    static final String SENDER = "--sender";
    static final String RECIPIENT = "--recipient";
    static final String PROBE_RECIPIENTS = "probe-recipients";
    
    @SuppressWarnings("SameParameterValue")
    static CommandLine configurePicoCli(List<CliDeclaredOptionSpec> declaredOptions, int maxTextWidth) {
        // Share presentation values within this build; every command still owns its mutable specs and occurrences.
        final Map<CliDeclaredOptionSpec, OptionPresentation> presentations = new IdentityHashMap<>();
        CommandSpec rootCommandsHolder = createDefaultCommandSpec("SimpleJavaMail",
                "Simple Java Mail Command Line Interface.%n" +
                        "%n" +
                        "Builder options are a direct translation of the Simple Java Mail builder API and translate back into builder calls " +
                        "(as such, the order of --options matter as well as combinations). Their documentation is taken from the " +
                        "builder API Javadoc. Essentially you configure builders just like you would in Java, but with CLI commands.%n" +
                        "%n" +
                        "@|bold Note that each and every |@@|"+COMMAND_OPTION_STYLE+",bold --option|@ @|bold has an |@@|"+COMMAND_OPTION_STYLE+",bold --option--help|@ @|bold variation for full documentation.|@" +
                        "%n" +
                        "Configuration files and environment variables use the same configuration loading as the Java API. " +
                        "Conflicting explicit connection settings are rejected by default. " +
                        "Use --mailer:withConnectionConflictPolicy--help for advanced override behavior; locked settings remain enforced.")
                .version("Simple Java Mail " + CliVersion.value());
        
        rootCommandsHolder.usageMessage()
                .customSynopsis("",
                        colorizeOptionsInText("\tsend     [--help -h, --version -V] --email:options --mailer:options", COMMAND_OPTION_STYLE),
                        colorizeOptionsInText("\tconnect  [--help -h, --version -V] --mailer:options", COMMAND_OPTION_STYLE),
                        colorizeOptionsInText("\tprobe    [--help -h, --version -V] [--authenticate] [--all-routes] --mailer:options", COMMAND_OPTION_STYLE),
                        colorizeOptionsInText("\tprobe-recipients --recipient mailbox [--sender mailbox] [--authenticate] [--all-routes] --mailer:options", COMMAND_OPTION_STYLE),
                        colorizeOptionsInText("\tvalidate [--help -h, --version -V] --email:options --mailer:options", COMMAND_OPTION_STYLE));
    
        createRootCommand(rootCommandsHolder, "send", "Send an email: starting blank, replying to or forwarding another email.",
                colorizeOptionsInText("\tsend [--help -h, --version -V] --email:options --mailer:options", COMMAND_OPTION_STYLE), declaredOptions, maxTextWidth, presentations);
        createRootCommand(rootCommandsHolder, "connect", "Test a server connection, including possible authentication and any proxy settings",
                colorizeOptionsInText("\tconnect [--help -h, --version -V] --mailer:options", COMMAND_OPTION_STYLE), declaredOptions, maxTextWidth, presentations);
        createProbeCommand(rootCommandsHolder, declaredOptions, maxTextWidth, presentations);
        createRootCommand(rootCommandsHolder, "validate", "Rehearse preparing an email with the mailer's defaults, overrides, MIME security and size limit, without connecting to SMTP. "
                        + "Reuses a ready compatible daemon Mailer; otherwise prepares transiently without starting sending pools.",
                colorizeOptionsInText("\tvalidate [--help -h, --version -V] --email:options --mailer:options", COMMAND_OPTION_STYLE), declaredOptions, maxTextWidth, presentations);
        
        return new CommandLine(rootCommandsHolder).setUsageHelpWidth(maxTextWidth).setSeparator(" ").setExpandAtFiles(false);
    }

    /** Probe authentication is a per-command choice, not a generated builder option or a Mailer default. */
    private static void createProbeCommand(final CommandSpec rootCommandsHolder,
            final List<CliDeclaredOptionSpec> declaredOptions, final int maxTextWidth,
            final Map<CliDeclaredOptionSpec, OptionPresentation> presentations) {
        final CommandSpec probe = createRootCommand(rootCommandsHolder, "probe",
                "Inspect SMTP capabilities and TLS without sending an email. The probe does not authenticate unless --authenticate is supplied. "
                        + "Connects even in logging-only mode. Prints the report to stdout, including failures: "
                        + "exit 0 for success, 3 for a failed or unsupported probe, 2 for invalid arguments.",
                colorizeOptionsInText("\tprobe [--help -h, --version -V] [--authenticate] [--all-routes] --mailer:options", COMMAND_OPTION_STYLE),
                declaredOptions, maxTextWidth, presentations);
        final CommandSpec recipients = createRootCommand(rootCommandsHolder, PROBE_RECIPIENTS,
                "Check the supplied SMTP addresses before uploading content. Repeat --recipient for additional mailboxes. "
                        + "The relay sees these addresses, including in logging-only mode. Message templates and archive copies are skipped. "
                        + "Exit 0 when all checks succeed, 3 for refusal or incomplete checks, 2 for invalid arguments.",
                colorizeOptionsInText("\tprobe-recipients --recipient mailbox [--sender mailbox] [--authenticate] [--all-routes] --mailer:options",
                        COMMAND_OPTION_STYLE), declaredOptions, maxTextWidth, presentations);
        for (CommandSpec command : List.of(probe, recipients)) {
            addProbeOptions(command);
        }
        addProbeOption(recipients, RECIPIENT, String[].class, "mailbox",
                "Check this mailbox or address list. Repeat to keep each occurrence in the supplied order.");
        addProbeOption(recipients, SENDER, String.class, "mailbox",
                "Use this return address for the check. Otherwise try the configured SMTP sender.");
    }

    private static void addProbeOptions(final CommandSpec probe) {
        final String authenticationHelp = "Test the configured SMTP credentials as part of this probe. "
                + "Without this flag, the probe does not use configured SMTP credentials. Proxy authentication still follows the proxy settings. "
                + "A nonzero connection-pool core size can separately open and authenticate send connections when the Mailer is built; "
                + "use core size 0 (the default), including any per-cluster override, to avoid warming a send pool. "
                + "No email is sent in either mode.";
        addProbeOption(probe, AUTHENTICATE_OPTION, boolean.class, EMPTY_PARAM_LABEL, authenticationHelp);
        addProbeOption(probe, ALL_ROUTES, boolean.class, EMPTY_PARAM_LABEL,
                "Check each configured cluster member and failover destination separately. "
                        + "For recipient checks this discloses the sample to every inspected relay.");
    }

    private static void addProbeOption(final CommandSpec command, final String name, final Class<?> type,
            final String label, final String description) {
        command.addOption(OptionSpec.builder(name).type(type).arity(type == boolean.class ? "0" : "1")
                .paramLabel(label).description(description).build());
        command.addOption(OptionSpec.builder(name + OPTION_HELP_POSTFIX).type(boolean.class).arity("0")
                .paramLabel(label).hidden(true).help(true).description(description).build());
    }

    private static CommandSpec createRootCommand(CommandSpec rootCommandsHolder, String name, String description, String synopsis,
                                                 List<CliDeclaredOptionSpec> declaredOptions, int maxTextWidth,
                                                 Map<CliDeclaredOptionSpec, OptionPresentation> presentations) {
        final CommandSpec rootCommand = createDefaultCommandSpec(name, description);
		final Collection<CliBuilderApiType> compatibleBuilderApiTypes = CliBuilderApiType.findForCliSynopsis(synopsis);
        rootCommand.usageMessage().customSynopsis(synopsis);
		populateRootCommands(rootCommand, declaredOptions, compatibleBuilderApiTypes, maxTextWidth, presentations);
        rootCommandsHolder.addSubcommand(rootCommand.name(), rootCommand);
        return rootCommand;
    }
    
    private static void populateRootCommands(CommandSpec rootCommand, List<CliDeclaredOptionSpec> declaredOptions,
            Collection<CliBuilderApiType> compatibleBuilderApiTypes, int maxTextWidth,
            Map<CliDeclaredOptionSpec, OptionPresentation> presentations) {
		final CliOptionOccurrences occurrences = (CliOptionOccurrences) rootCommand.userObject();
		for (CliDeclaredOptionSpec cliDeclaredOptionSpec : declaredOptions) {
            if (cliDeclaredOptionSpec.applicableToRootCommand(compatibleBuilderApiTypes)) {
                final OptionPresentation presentation = presentations.computeIfAbsent(cliDeclaredOptionSpec,
                        option -> new OptionPresentation(option, maxTextWidth));
                rootCommand.addOption(OptionSpec.builder(cliDeclaredOptionSpec.getName())
                        .type(List.class)
                        .auxiliaryTypes(String.class)
                        .arity(format("%s..%s",
                                cliDeclaredOptionSpec.getMandatoryOptionValues().size(),
                                cliDeclaredOptionSpec.getPossibleOptionValues().size()))
                        .paramLabel(presentation.paramLabel)
                        .hideParamSyntax(true)
                        .description(presentation.description(false))
                        .getter(occurrences)
                        .setter(occurrences.setterFor(cliDeclaredOptionSpec.getName()))
                        .hasInitialValue(true)
                        .initialValue(null)
                        .build());
                rootCommand.addOption(OptionSpec.builder(cliDeclaredOptionSpec.getName() + OPTION_HELP_POSTFIX)
                        .type(List.class) // cannot use .usageHelp(true), because this cannot be boolean, because description
                        .auxiliaryTypes(String.class)
                        .arity("*")
                        .hidden(true)
                        .help(true)
                        .paramLabel(presentation.paramLabel)
                        .hideParamSyntax(true)
                        .description(presentation.description(true))
                        .build());
            }
        }
    }
    
    private static final class OptionPresentation {
        private final String paramLabel;
        private final String[] summary;
        private final String[] details;

        private OptionPresentation(final CliDeclaredOptionSpec option, final int maxTextWidth) {
            paramLabel = determineParamLabel(option.getPossibleOptionValues());
            final List<String> descriptions = formatOptionDescription(option, maxTextWidth);
            details = descriptions.toArray(new String[]{});
            // Hide multi-line descriptions except for the option-specific help variation.
            summary = descriptions.size() > 1 ? new String[]{getFirst(descriptions) + " (...more)"} : details;
        }

        private String[] description(final boolean fullDescription) {
            return (fullDescription ? details : summary).clone();
        }
    }
    
    @NotNull
    private static List<String> formatOptionDescription(CliDeclaredOptionSpec cliOption, int maxTextWidth) {
        final List<String> fullDescription = new ArrayList<>(cliOption.getDescription());
        if (!cliOption.getPossibleOptionValues().isEmpty()) {
            fullDescription.add("%n@|bold,underline Parameters|@:");
            for (CliDeclaredOptionValue possibleValue : cliOption.getPossibleOptionValues()) {
				String optionalInfix = !possibleValue.isRequired() ? " (optional->null)" : "";
				fullDescription.add(format("@|%s %s%s|@: %s", OPTION_VALUE_STYLE, possibleValue.getName(), optionalInfix, possibleValue.formatDescription()));
            }
        }
	
		List<String> seeAlsoReferences = TherapiJavadocHelper.getJavadocSeeAlsoReferences(cliOption.getSourceMethod(), true, maxTextWidth);
        if (!seeAlsoReferences.isEmpty()) {
            fullDescription.add("%n@|bold,underline See also|@:");
			fullDescription.addAll(seeAlsoReferences);
        }
        return fullDescription;
    }
    
    private static String determineParamLabel(List<CliDeclaredOptionValue> possibleParams) {
        final StringBuilder paramLabel = new StringBuilder();
        for (CliDeclaredOptionValue possibleParam : possibleParams) {
            paramLabel.append(possibleParam.isRequired() ? "" : "[");
            paramLabel.append(possibleParam.getName()).append("(=").append(possibleParam.getHelpLabel()).append(")");
            paramLabel.append(possibleParam.isRequired() ? " " : "] ");
        }
        String declaredParamLabel = paramLabel.toString().trim();
        return declaredParamLabel.isEmpty() ? EMPTY_PARAM_LABEL : declaredParamLabel;
    }
    
    private static CommandSpec createDefaultCommandSpec(@NotNull String name, @Nullable String... descriptions) {
        final CommandSpec command = CommandSpec.wrapWithoutInspection(new CliOptionOccurrences())
                .name(name)
                .mixinStandardHelpOptions(true);
        command.usageMessage()
                .description(descriptions)
                .headerHeading("%n@|bold,underline Usage|@:")
                .commandListHeading("%n@|bold,underline Commands|@:%n")
                .synopsisHeading(" ")
                .descriptionHeading("%n@|bold,underline Description|@:%n")
                .optionListHeading("%n@|bold,underline Options|@:%n")
                .parameterListHeading("%n@|bold,underline Parameters|@:%n")
                .footerHeading("%n")
                .footer("@|faint,italic https://www.simplejavamail.org/cli.html|@");
        return command;
    }
}
