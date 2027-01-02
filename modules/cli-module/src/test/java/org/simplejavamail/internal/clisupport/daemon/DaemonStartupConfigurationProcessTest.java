package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.subethamail.smtp.server.SMTPServer;
import org.subethamail.wiser.Wiser;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class DaemonStartupConfigurationProcessTest {

	@TempDir Path stateRoot;

    @Test
    void unsupportedNamedPinSpellingStopsOneShotAndDaemonStartup() throws Exception {
        String instance = "named-pins";
        String key = "SIMPLEJAVAMAIL_LOCKED_MAILERS_EAST_SMTP_TLS_PUBLICKEYPINS";
        try {
            for (String mode : List.of("off", "acquire")) {
                var result = invoke(Map.of(), Map.of(key, "private-list"), "org.simplejavamail.cli.SimpleJavaMail", validation(mode, instance));
                assertThat(result.exitCode()).as(result.output()).isNotZero();
                assertThat(result.output()).contains(key, "mailers.<name>.smtp.tls.publickeypins").doesNotContain("private-list");
            }
            assertThat(invoke(Map.of(), "daemon", "status", "--daemon-instance=" + instance).exitCode())
                    .isEqualTo(CliExitCode.DAEMON_ABSENT.code());
        } finally {
            invoke(Map.of(), "daemon", "stop", "--daemon-instance=" + instance);
        }
    }

	@ParameterizedTest
	@ValueSource(strings = {"", "locked.", "mailers.east.", "locked.mailers.east."})
	void aBlankPinCannotDisappearDuringDaemonStartup(final String scope) throws Exception {
		final String key = "simplejavamail." + scope + "smtp.tls.publickeypins";
		final String env = scope.contains("mailers.") ? key : key.replace('.', '_').toUpperCase(java.util.Locale.ROOT);
		final String instance = "blank-pins";
		try {
			for (String mode : List.of("off", "acquire")) {
				final Invocation result = invoke(Map.of(key, " "), Map.of(env, "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="),
						"org.simplejavamail.cli.SimpleJavaMail", validation(mode, instance));
				assertThat(result.exitCode()).as("%s: %s", mode, result.output()).isNotZero();
				assertThat(result.output()).doesNotContain("sha256/");
			}
			assertThat(invoke(Map.of(), "daemon", "status", "--daemon-instance=" + instance).exitCode())
					.isEqualTo(CliExitCode.DAEMON_ABSENT.code());
		} finally {
			invoke(Map.of(), "daemon", "stop", "--daemon-instance=" + instance);
		}
	}

	@Test
	void blankJvmChoiceDoesNotTurnAnAcquiredLoggingOnlySendIntoSmtpSubmission() throws Exception {
		assertLoggingOnlyAcrossStartup("blank-logging", Map.of("simplejavamail.transport.mode.logging.only", ""),
				Map.of("SIMPLEJAVAMAIL_TRANSPORT_MODE_LOGGING_ONLY", "true"), "org.simplejavamail.cli.SimpleJavaMail");
	}

	@Test
	void typedDirectChoiceDoesNotReviveAnInheritedFalseValueDuringStartup() throws Exception {
		assertLoggingOnlyAcrossStartup("typed-logging", Map.of(), Map.of(), TypedLoggingOnlyLauncher.class.getName());
	}

	private void assertLoggingOnlyAcrossStartup(final String instance, final Map<String, String> properties,
			final Map<String, String> environment, final String entryPoint) throws Exception {
		final Wiser smtp = Wiser.create(SMTPServer.port(0).hostName("localhost"));
		smtp.start();
		try {
			for (String mode : List.of("off", "acquire")) {
				assertSuccess(invoke(properties, environment, entryPoint,
						"send", "--daemon=" + mode, "--daemon-instance=" + instance,
						"--email:startingBlank", "--email:from", "sender@example.org", "--email:to", "recipient@example.org",
						"--email:withPlainText", "Logging-only startup",
						"--mailer:withSMTPServer", "127.0.0.1", Integer.toString(smtp.getServer().getPortAllocated()),
						"--mailer:withConnectionPoolCoreSize", "0",
						"--mailer:withProperty", "mail.host", "localhost"));
				assertThat(smtp.getMessages()).as("%s keeps logging-only enabled", mode).isEmpty();
			}
		} finally {
			try {
				final Invocation stopped = invoke(Map.of(), "daemon", "stop", "--daemon-instance=" + instance);
				assertThat(stopped.exitCode()).as(stopped.output()).isIn(0, CliExitCode.DAEMON_ABSENT.code());
			} finally {
				smtp.stop();
			}
		}
	}

	public static final class TypedLoggingOnlyLauncher {
		public static void main(final String[] args) {
			System.setProperty("simplejavamail.transport.mode.logging.only", "false");
			final Properties properties = new Properties(System.getProperties());
			properties.put("simplejavamail.transport.mode.logging.only", Boolean.TRUE);
			System.setProperties(properties);
			org.simplejavamail.cli.SimpleJavaMail.main(args);
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"start", "acquire"})
	void startupCapturesTheCompleteRouteAndRestartUsesTheNewInvocationsConfiguration(final String mode) throws Exception {
		final String instance = "startup-" + mode;
		final Map<String, String> original = startupConfiguration("primary.example.invalid", "standby");
		final boolean explicitStart = mode.equals("start");
		if (explicitStart) {
			assertSuccess(invoke(original, validation("off", instance)));
		}
		try {
			if (explicitStart) {
				assertSuccess(invoke(original, "daemon", "start", "--daemon-instance=" + instance));
				assertSuccess(invoke(Map.of(), validation("require", instance)));
			} else {
				final String[] acquisition = validation("acquire", instance);
				acquisition[1] = "-d";
				assertSuccess(invoke(original, acquisition));
				final Invocation status = invoke(Map.of(), "daemon", "status", "--daemon-instance=" + instance);
				assertSuccess(status);
				assertThat(status.output()).contains("state=READY", "transport=TCP", "mailers=0", "recentRequests=1");
			}

			final Map<String, String> laterClient = Map.of("simplejavamail.smtp.host", "client.example.invalid",
					"simplejavamail.failover.mailer", "undefined-on-purpose");
			// Check ready-daemon routing through both client modes across the two startup paths.
			assertSuccess(invoke(laterClient, validation(explicitStart ? "acquire" : "require", instance)));
			assertLockedHost(instance, "client.example.invalid");

			// Both startup paths reach the same ready daemon before the shared restart operation.
			if (explicitStart) {
				final Map<String, String> replacement = startupConfiguration("replacement.example.invalid", "new-standby");
				assertSuccess(invoke(replacement, "daemon", "restart", "--daemon-instance=" + instance));
				assertSuccess(invoke(Map.of(), validation("require", instance)));
				assertLockedHost(instance, "primary.example.invalid");
			}
		} finally {
			assertSuccess(invoke(Map.of(), "daemon", "stop", "--daemon-instance=" + instance));
		}
	}

	private void assertLockedHost(final String instance, final String attemptedHost) throws Exception {
		final List<String> arguments = new ArrayList<>(List.of(validation("require", instance)));
		arguments.addAll(List.of("--mailer:withSMTPServer", attemptedHost));
		final Invocation rejected = invoke(Map.of(), arguments.toArray(new String[0]));
		assertThat(rejected.exitCode()).as(rejected.output()).isNotZero();
		assertThat(rejected.output()).contains("simplejavamail.locked.smtp.host");
	}

	private static Map<String, String> startupConfiguration(final String primaryHost, final String secondary) {
		final Map<String, String> properties = new LinkedHashMap<>();
		properties.put("simplejavamail.smtp.host", primaryHost);
		properties.put("simplejavamail.locked.smtp.host", primaryHost);
		properties.put("simplejavamail.failover.mailer", secondary);
		properties.put("simplejavamail.mailers." + secondary + ".smtp.host", "backup.example.invalid");
		properties.put("simplejavamail.locked.mailers." + secondary + ".smtp.port", "2525");
		properties.put("simplejavamail.mailers." + secondary + ".failover.mailer", "last");
		properties.put("simplejavamail.mailers." + secondary + ".extraproperties.mail.smtp.timeout", "1000");
		properties.put("simplejavamail.mailers.last.smtp.host", "last.example.invalid");
		return properties;
	}

	private static String[] validation(final String mode, final String instance) {
		return new String[] {"validate", "--daemon=" + mode, "--daemon-instance=" + instance,
				"--email:startingBlank", "--email:from", "sender@example.org", "--email:to", "recipient@example.org",
				"--email:withPlainText", "Startup configuration",
				"--mailer:withProperty", "mail.host", "localhost"};
	}

	private Invocation invoke(final Map<String, String> properties, final String... arguments) throws Exception {
		return invoke(properties, Map.of(), "org.simplejavamail.cli.SimpleJavaMail", arguments);
	}

	private Invocation invoke(final Map<String, String> properties, final Map<String, String> environment,
			final String entryPoint, final String... arguments) throws Exception {
		final List<String> command = new ArrayList<>();
		command.add(Path.of(System.getProperty("java.home"), "bin", DaemonPaths.isWindows() ? "java.exe" : "java").toString());
		command.add("-D" + DaemonPaths.STATE_DIRECTORY_PROPERTY + "=" + stateRoot);
		command.add("-D" + DaemonPaths.FORCE_TCP_PROPERTY + "=true");
		command.add("-Dsimplejavamail.cli.daemon.console-child=true");
		properties.forEach((name, value) -> command.add("-D" + name + "=" + value));
		command.addAll(List.of("-cp", System.getProperty("java.class.path"), entryPoint));
		command.addAll(List.of(arguments));
		final Path output = Files.createTempFile(stateRoot, "cli-", ".log");
		final ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
		builder.environment().putAll(environment);
		final Process process = builder.start();
		try {
			assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("CLI process completed").isTrue();
			return new Invocation(process.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
		} finally {
			if (process.isAlive()) {
				process.destroyForcibly();
				assertThat(process.waitFor(5, TimeUnit.SECONDS)).as("Owned CLI process stopped").isTrue();
			}
		}
	}

	private static void assertSuccess(final Invocation invocation) {
		assertThat(invocation.exitCode()).as(invocation.output()).isZero();
	}

	private record Invocation(int exitCode, String output) { }
}
