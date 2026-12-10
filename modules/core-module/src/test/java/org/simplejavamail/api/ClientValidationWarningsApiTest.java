package org.simplejavamail.api;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClientValidationWarningsApiTest {
    private static final String IMPORTS = "import org.simplejavamail.api.mailer.*; import org.simplejavamail.api.mailer.config.*;";
    private static final String PARAMETERS = "ValidationConfig.Builder builder, ValidationConfig value,"
            + "OperationalConfig operational, MailerRegularBuilder<?> mailer";

    @TempDir Path classes;

    @Test
    void java11ConsumerUsesWarningNamesThroughCoreContracts() throws Exception {
        assertCompiles(
                "builder.withClientValidationWarningsOnly(true).resetClientValidationWarningsOnly()"
                + ".useConfiguredClientValidationWarningsOnly();"
                + "Boolean supplied = builder.getClientValidationWarningsOnly();"
                + "Boolean captured = value.getClientValidationWarningsOnly();"
                + "boolean effective = operational.isClientValidationWarningsOnly();"
                + "mailer.withValidationConfig(builder.withClientValidationWarningsOnly(false).build());");
    }

    private static final List<String> REMOVED_STATEMENTS = List.of(
            "builder.disablingAllClientValidation(true);",
            "builder.getDisableAllClientValidation();",
            "builder.resetDisableAllClientValidations();",
            "builder.useConfiguredDisableAllClientValidation();",
            "value.getDisableAllClientValidation();",
            "operational.isDisableAllClientValidation();",
            "mailer.withClientValidationWarningsOnly(true);",
            "mailer.disablingAllClientValidation(true);"
    );

    private static Stream<String> removedStatements() {
        return REMOVED_STATEMENTS.stream();
    }

    private List<Long> negativeErrorLines;

    @ParameterizedTest
    @MethodSource("removedStatements")
    void oldGroupedNamesAndScalarRootAliasesAreUnavailable(final String statement) throws Exception {
        if (negativeErrorLines == null) {
            negativeErrorLines = compileRejectedStatements();
        }
        assertThat(negativeErrorLines).as("Compilation error for %s", statement)
                .contains(REMOVED_STATEMENTS.indexOf(statement) + 2L);
    }

    private List<Long> compileRejectedStatements() throws Exception {
        final StringBuilder program = new StringBuilder(IMPORTS).append('\n');
        for (int index = 0; index < REMOVED_STATEMENTS.size(); index++) {
            program.append("class RejectedValidation").append(index).append(" { void use(").append(PARAMETERS)
                    .append(") { ").append(REMOVED_STATEMENTS.get(index)).append(" } }\n");
        }
        final Path file = classes.resolve("RejectedValidation.java");
        Files.writeString(file, program);
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        final boolean compiled = PublicApiBoundaryTest.compile(file, classes, diagnostics);
        assertThat(compiled).as(diagnostics.getDiagnostics().toString()).isFalse();
        return diagnostics.getDiagnostics().stream().filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(Diagnostic::getLineNumber).collect(java.util.stream.Collectors.toUnmodifiableList());
    }

    private void assertCompiles(final String statements) throws Exception {
        final Path file = classes.resolve("ValidationConsumer.java");
        Files.writeString(file, IMPORTS + "class ValidationConsumer { void use(" + PARAMETERS + ") {" + statements + "}}");
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        final boolean compiled = PublicApiBoundaryTest.compile(file, classes, diagnostics);
        assertThat(compiled).as("%s%n%s", statements, diagnostics.getDiagnostics()).isTrue();
    }
}
