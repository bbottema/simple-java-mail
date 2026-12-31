package org.simplejavamail.mailer.internal;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;

/** Keep a confirmed monitor cycle out of the Surefire JVM. Only the child knows which wait establishes it. */
final class IsolatedDiagnostic {
    private IsolatedDiagnostic() {
    }

    static Map<String, String> run(final Class<?> scenario, final String argument, final ExecutionScenario.Replay replay) throws Exception {
        final Path directory = Files.createTempDirectory(Files.createDirectories(Path.of("target")), scenario.getSimpleName());
        final Path arguments = directory.resolve("java.args");
        final Path output = directory.resolve("result.log");
        final String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(arguments, "-ea\n-cp\n\"" + classpath.replace('\\', '/') + "\"\n"
                + scenario.getName() + "\n" + argument + "\n");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + arguments).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(child.waitFor(20, SECONDS)).as("diagnostic completed, see %s", output).isTrue();
            final var observations = Files.readAllLines(output).stream().filter(line -> line.startsWith("CHECK "))
                    .map(line -> line.split(" ")).collect(Collectors.toMap(parts -> parts[1], parts -> parts[2]));
            if (replay != null && observations.containsKey("nested")) {
                replay.observe("nested", observations.get("nested"));
            }
            assertThat(child.exitValue()).as("%s", Files.readString(output)).isZero();
            return observations;
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(5, SECONDS)).isTrue();
            }
        }
    }
}
