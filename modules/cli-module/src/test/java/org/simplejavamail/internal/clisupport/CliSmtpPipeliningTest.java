package org.simplejavamail.internal.clisupport;

import org.junit.jupiter.api.Test;
import org.simplejavamail.config.ConfigLoader;

import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CliSmtpPipeliningTest {

    @Test
    void generatedHelpDescribesBothPipeliningOptions() {
        try (CliExecutionEnvironment environment = new CliExecutionEnvironment(ConfigLoader.builder().load(), new OneShotMailerProvider())) {
            final CliExecutionResult help = execute(environment, "send", "--help");
            assertThat(help.exitCode()).isZero();
            assertThat(help.stdout()).contains("--mailer:withSmtpPipelining", "--mailer:resetSmtpPipelining");

            final CliExecutionResult optionHelp = execute(environment, "send", "--mailer:withSmtpPipelining--help");
            assertThat(optionHelp.exitCode()).isZero();
            assertThat(optionHelp.stdout()).contains("SMTP envelope pipelining", "relay", "sequential sending");
        }
    }

    private static CliExecutionResult execute(final CliExecutionEnvironment environment, final String... arguments) {
        return CliSupport.execute(arguments, Path.of(".").toAbsolutePath(), UUID.randomUUID(), environment, null);
    }
}
