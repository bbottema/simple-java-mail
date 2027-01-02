package org.simplejavamail.internal.clisupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.config.ConfigLoader;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CliTlsConfigurationTest {

    @ParameterizedTest
    @ValueSource(strings = {"inline", "file", "daemon"})
    void unsupportedEqualsSyntaxDoesNotEchoThePinList(String mode, @TempDir Path directory) throws Exception {
        String pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        String option = "--mailer:withServerPublicKeyPins";
        String[] args = {"connect", option + "=" + pin};
        if ("file".equals(mode)) {
            java.nio.file.Files.writeString(directory.resolve("options.txt"), String.join("\n", args));
            args = new String[]{"@options.txt"};
        }
        try (var environment = new CliExecutionEnvironment(ConfigLoader.builder().load(), new OneShotMailerProvider())) {
            var result = "daemon".equals(mode)
                    ? CliSupport.executeExpandedArguments(args, directory, UUID.randomUUID(), environment, null)
                    : CliSupport.execute(args, directory, UUID.randomUUID(), environment, null);
            assertThat(result.exitCode()).isEqualTo(CliExitCode.CLI_ERROR.code());
            assertThat(result.stderr()).contains(option, "space").doesNotContain(pin);
            assertThat(result.stdout()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"inline", "file", "daemon"})
    void pinSyntaxCannotDisappearIntoOptionalCredentials(String mode, @TempDir Path directory) throws Exception {
        String option = "--mailer:withServerPublicKeyPins";
        String first = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        String next = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
        String server = "--mailer:withSMTPServer";
        var config = ConfigLoader.builder().withMap(Map.of("simplejavamail.transportstrategy", "SMTP_TLS",
                "simplejavamail.smtp.host", "localhost")).load();
        var seen = new java.util.ArrayList<java.util.Set<String>>();
        MailerProvider provider = (profile, factory) -> {
            try (var lease = new OneShotMailerProvider().acquire(profile, factory)) {
                seen.add(lease.mailer().getOperationalConfig().getServerPublicKeyPins());
            }
            throw new IllegalStateException("stop before SMTP");
        };
        try (var environment = new CliExecutionEnvironment(config, provider)) {
            for (String[] args : new String[][] {
                    {"connect", server, "localhost", "587", option + "=" + first},
                    {"connect", server, "localhost", "587", "username", option + "=" + first},
                    {"connect", server, "localhost", "587", option + "="},
                    {"connect", option, first, next}}) {
                var result = request(environment, mode, directory, args);
                assertThat(seen).as("No Mailer acquisition for malformed syntax").isEmpty();
                assertThat(result.exitCode()).isEqualTo(CliExitCode.CLI_ERROR.code());
                assertThat(result.stderr()).contains(option, "space", "quote").doesNotContain(first, next);
                assertThat(result.stdout()).isEmpty();
            }
            var valid = request(environment, mode, directory, "connect", option, first + ";" + next);
            assertThat(seen).as(valid.stderr()).containsExactly(java.util.Set.of(first, next));
        }
    }

    private static CliExecutionResult request(CliExecutionEnvironment environment, String mode, Path directory, String... args) throws Exception {
        if ("file".equals(mode)) {
            java.nio.file.Files.writeString(directory.resolve("options.txt"), String.join("\n", args));
            return CliSupport.execute(new String[]{"@options.txt"}, directory, UUID.randomUUID(), environment, null);
        }
        return "daemon".equals(mode)
                ? CliSupport.executeExpandedArguments(args, directory, UUID.randomUUID(), environment, null)
                : CliSupport.execute(args, directory, UUID.randomUUID(), environment, null);
    }

    @Test
    void requiredMailerValuesAndHelpStillHaveTheirUsualMeaning(@TempDir Path directory) throws Exception {
        String literal = "--mailer:withServerPublicKeyPins=literal";
        var config = ConfigLoader.builder().load();
        var seen = new java.util.ArrayList<String>();
        MailerProvider provider = (profile, factory) -> {
            try (var lease = new OneShotMailerProvider().acquire(profile, factory)) {
                seen.add(lease.mailer().getOperationalConfig().getProperties().getProperty(literal));
            }
            throw new IllegalStateException("stop before SMTP");
        };
        try (var environment = new CliExecutionEnvironment(config, provider)) {
            var help = request(environment, "inline", directory, "connect", "--help", literal);
            assertThat(help.exitCode()).as(help.stderr()).isZero();
            assertThat(seen).isEmpty();
            var valid = request(environment, "inline", directory, "connect", "--mailer:withSMTPServer", "localhost", "587",
                    "--mailer:withProperty", literal, "example");
            assertThat(seen).as(valid.stderr()).containsExactly("example");
        }
    }

    @Test
    void laterPinListsReplaceEarlierOnesAndClearCannotRemoveALock() throws Exception {
        String current = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        String next = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
        String option = "--mailer:withServerPublicKeyPins";
        String[] replaced = {"connect", option, current, option, next};
        var config = ConfigLoader.builder().withMap(Map.of("simplejavamail.smtp.host", "localhost",
                "simplejavamail.transportstrategy", "SMTP_TLS", "simplejavamail.locked.smtp.tls.publickeypins", next)).load();
        var seen = new java.util.ArrayList<java.util.Set<String>>();
        MailerProvider provider = (profile, factory) -> {
            try (var lease = new OneShotMailerProvider().acquire(profile, factory)) {
                seen.add(lease.mailer().getOperationalConfig().getServerPublicKeyPins());
            }
            throw new IllegalStateException("stop before SMTP");
        };
        try (var environment = new CliExecutionEnvironment(config, provider)) {
            var result = CliSupport.execute(replaced, Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
            assertThat(seen).as(result.stderr()).containsExactly(java.util.Set.of(next));
            var clear = CliSupport.execute(new String[]{"connect", "--mailer:clearServerPublicKeyPins"},
                    Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
            assertThat(clear.stderr()).contains("simplejavamail.locked.smtp.tls.publickeypins").doesNotContain(next);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"send", "connect", "probe"})
    void malformedPinsFailBeforeTheCommandCanConnect(final String command) throws Exception {
        String pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        try (CliExecutionEnvironment environment = new CliExecutionEnvironment(ConfigLoader.builder().load(), new OneShotMailerProvider())) {
            String[] arguments = {command, "--mailer:withServerPublicKeyPins", pin + ";"};
            var result = CliSupport.execute(arguments, Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
            assertThat(result.exitCode()).isNotZero();
            assertThat(result.stderr()).containsIgnoringCase("public key pin").doesNotContain(pin);
        }
    }

	@ParameterizedTest
	@ValueSource(strings = {"send", "connect", "probe"})
	void loadedTlsConflictFailsBeforeAnySmtpConnection(final String command) throws Exception {
		try (ServerSocket endpoint = new ServerSocket(0, 1, InetAddress.getByName("localhost"));
			 CliExecutionEnvironment environment = new CliExecutionEnvironment(ConfigLoader.builder().withMap(Map.of(
					 "simplejavamail.smtp.host", "localhost", "simplejavamail.smtp.port", endpoint.getLocalPort(),
					 "simplejavamail.smtp.username", "test-user", "simplejavamail.smtp.password", "fake-password",
					 ConfigLoader.Property.DEFAULT_SESSION_TIMEOUT_MILLIS.key(), 1000,
					 "simplejavamail.transportstrategy", "SMTP_TLS",
					 "simplejavamail.extraproperties.mail.smtp.starttls.required", "false")).load(), new OneShotMailerProvider())) {
			final String[] arguments = command.equals("send")
					? new String[]{command, "--email:startingBlank", "--email:from", "sender@example.org", "--email:to", "receiver@example.org"}
					: new String[]{command};
			final CliExecutionResult result = CliSupport.execute(arguments, Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
			assertThat(result.exitCode()).as(result.stderr()).isEqualTo(CliExitCode.COMMAND_FAILED.code());
			assertThat(result.stdout()).isEmpty();
			assertThat(result.stderr()).contains("SMTP_TLS requires STARTTLS", "Remove that override", "TransportStrategy.SMTP")
					.doesNotContain("test-user", "fake-password");
			endpoint.setSoTimeout(250);
			assertThatThrownBy(() -> {
				try (Socket unexpected = endpoint.accept()) {
					throw new AssertionError("Configuration rejection must precede any SMTP connection");
				}
			}).isInstanceOf(SocketTimeoutException.class);
		}
	}
}
