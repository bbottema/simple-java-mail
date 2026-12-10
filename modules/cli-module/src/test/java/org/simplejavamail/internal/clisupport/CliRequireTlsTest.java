package org.simplejavamail.internal.clisupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.simplejavamail.config.ConfigLoader;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CliRequireTlsTest {

    @TempDir Path workingDirectory;

    @Test
    void helpListsAndExplainsBothOnwardDeliveryFlags() {
        try (CliExecutionEnvironment environment = new CliExecutionEnvironment(ConfigLoader.builder().load(), mock(MailerProvider.class))) {
            final CliExecutionResult help = execute(environment, List.of("send", "--help"));
            assertThat(help.exitCode()).isZero();
            assertThat(help.stdout()).contains("--email:withTlsRequiredForOnwardDelivery",
                    "--email:withExactTlsRequiredForOnwardDelivery");

            assertOnwardDeliveryHelp(execute(environment, List.of("send", "--email:withTlsRequiredForOnwardDelivery--help")));
            final CliExecutionResult exact = execute(environment, List.of("send", "--email:withExactTlsRequiredForOnwardDelivery--help"));
            assertOnwardDeliveryHelp(exact);
        }
    }

    private static void assertOnwardDeliveryHelp(final CliExecutionResult help) {
        assertThat(help.exitCode()).isZero();
        assertThat(help.stdout()).contains("onward delivery", "REQUIRETLS")
                .doesNotContain("best effort");
    }

    private CliExecutionResult execute(final CliExecutionEnvironment environment, final List<String> arguments) {
        return CliSupport.execute(arguments.toArray(new String[0]), workingDirectory, UUID.randomUUID(), environment, null);
    }
}
