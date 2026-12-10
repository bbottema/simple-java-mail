package org.simplejavamail.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.net.URI;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Compile application code against core: wrong key/type pairs must fail even with a broad Object target type. */
class ConfigKeyCompilationTest {

    @Test
    void smimeCapacityHasAnInvariantIntegerReadAndACoreOwnedFallback() throws Exception {
        assertCompiles("Integer capacity = c.get(ConfigKeys.SMIME_KEY_CACHE_CAPACITY); "
                + "Integer selected = c.valueOrProperty(null, ConfigKeys.SMIME_KEY_CACHE_CAPACITY, "
                + "ConfigLoader.DEFAULT_SMIME_KEY_CACHE_CAPACITY);");
        assertDoNotCompile(
                "Long capacity = c.get(ConfigKeys.SMIME_KEY_CACHE_CAPACITY);",
                "Object capacity = c.valueOrProperty(1L, ConfigKeys.SMIME_KEY_CACHE_CAPACITY);");
    }

    @Test
    void importLimitKeysRetainTheirDeclaredWidths() throws Exception {
        assertCompiles("Long bytes = c.get(ConfigKeys.IMPORT_MAXIMUM_INPUT_BYTES); "
                + "Integer parts = c.get(ConfigKeys.IMPORT_MAXIMUM_PART_COUNT); "
                + "Integer depth = c.get(ConfigKeys.IMPORT_MAXIMUM_NESTING_DEPTH);");
        assertDoNotCompile(
                "Integer bytes = c.get(ConfigKeys.IMPORT_MAXIMUM_INPUT_BYTES);",
                "Long depth = c.get(ConfigKeys.IMPORT_MAXIMUM_NESTING_DEPTH);");
    }
    @TempDir Path classes;

    @Test
    void validKeyReadsAndFallbacksCompile() throws Exception {
        assertCompiles("Integer port = c.get(ConfigKeys.SMTP_PORT); "
                + "org.simplejavamail.api.mailer.config.ConnectionConflictPolicy policy = c.get(ConfigKeys.CONNECTION_CONFLICT_POLICY); "
                + "java.time.Duration timeout = c.get(ConfigKeys.SESSION_TIMEOUT); "
                + "java.time.Duration connect = c.get(ConfigKeys.CONNECT_TIMEOUT); "
                + "java.time.Duration read = c.get(ConfigKeys.READ_TIMEOUT); "
                + "java.time.Duration write = c.valueOrProperty(null, ConfigKeys.WRITE_TIMEOUT, java.time.Duration.ZERO); "
                + "Integer selected = c.valueOrProperty(2525, ConfigKeys.SMTP_PORT, 25); "
                + "Integer absent = c.valueOrProperty(null, ConfigKeys.SMTP_PORT); "
                + "java.util.Map<String, String> extras = c.get(ConfigKeys.EXTRA_PROPERTIES); "
                + "java.util.Map<String, SimpleJavaMailConfig> named = c.get(ConfigKeys.NAMED_MAILERS);");
    }

    @Test
    void unsafeUnreleasedGetterFamiliesAreRemoved() throws Exception {
        assertDoNotCompile(
                "String port = c.getProperty(ConfigLoader.Property.SMTP_PORT);",
                "String port = c.getStringProperty(ConfigLoader.Property.SMTP_PORT);",
                "Integer host = c.getIntegerProperty(ConfigLoader.Property.SMTP_HOST);",
                "Boolean host = c.getBooleanProperty(ConfigLoader.Property.SMTP_HOST);");
    }

    @Test
    void incorrectGetterTargetTypesDoNotCompile() throws Exception {
        assertDoNotCompile(
                "String port = c.get(ConfigKeys.SMTP_PORT);",
                "String policy = c.get(ConfigKeys.CONNECTION_CONFLICT_POLICY);",
                "Object policy = c.valueOrProperty(\"REJECT_CONFLICTS\", ConfigKeys.CONNECTION_CONFLICT_POLICY);",
                "Integer timeout = c.get(ConfigKeys.SESSION_TIMEOUT);",
                "Integer connect = c.get(ConfigKeys.CONNECT_TIMEOUT);",
                "String read = c.get(ConfigKeys.READ_TIMEOUT);",
                "Object write = c.valueOrProperty(1, ConfigKeys.WRITE_TIMEOUT);",
                "java.util.Map<String, Integer> extras = c.get(ConfigKeys.EXTRA_PROPERTIES);");
    }

    @Test
    void wrongExplicitAndFallbackTypesCannotInferObject() throws Exception {
        assertDoNotCompile(
                "Object bad = c.valueOrProperty(\"587\", ConfigKeys.SMTP_PORT);",
                "Object bad = c.valueOrProperty(\"587\", ConfigKeys.SMTP_PORT, 25);",
                "Object bad = c.valueOrProperty(587, ConfigKeys.SMTP_PORT, \"25\");",
                "Object bad = c.valueOrProperty(java.time.Duration.ZERO, ConfigKeys.SMTP_PORT);",
                "Object bad = c.<Object>valueOrProperty(587, ConfigKeys.SMTP_PORT, \"25\");");
    }

    @Test
    void applicationsCannotConstructOrSubclassKeys() throws Exception {
        assertDoNotCompile(
                "ConfigKey<String> forged = new ConfigKey<>(ConfigLoader.Property.SMTP_PORT);",
                "ConfigKey<String> forged = new ConfigKey<String>(null) {};");
    }

    private void assertCompiles(final String body) throws Exception {
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        final boolean compiled = compile("package keyconsumer; import org.simplejavamail.config.*; "
                + "class Use { void use(SimpleJavaMailConfig c) { " + body + " } }", diagnostics);
        assertThat(compiled).as("%s%n%s", body, diagnostics.getDiagnostics()).isTrue();
    }

    private void assertDoNotCompile(final String... bodies) throws Exception {
        final StringBuilder source = new StringBuilder("package keyconsumer; import org.simplejavamail.config.*;\n");
        for (int index = 0; index < bodies.length; index++) {
            source.append("class Rejected").append(index).append(" { void use(SimpleJavaMailConfig c) { ")
                    .append(bodies[index]).append(" } }\n");
        }
        final DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        final boolean compiled = compile(source.toString(), diagnostics);
        assertThat(compiled).as(diagnostics.getDiagnostics().toString()).isFalse();
        final List<Long> errorLines = diagnostics.getDiagnostics().stream()
                .filter(diagnostic -> diagnostic.getKind() == Diagnostic.Kind.ERROR)
                .map(Diagnostic::getLineNumber).collect(java.util.stream.Collectors.toList());
        for (int index = 0; index < bodies.length; index++) {
            assertThat(errorLines).as("Compilation error for %s. Diagnostics: %s", bodies[index], diagnostics.getDiagnostics())
                    .contains(index + 2L);
        }
    }

    private boolean compile(final String program, final DiagnosticCollector<JavaFileObject> diagnostics) throws Exception {
        final JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        final JavaFileObject source = new SimpleJavaFileObject(URI.create("string:///keyconsumer/Use.java"), JavaFileObject.Kind.SOURCE) {
            @Override public CharSequence getCharContent(final boolean ignoreEncodingErrors) {
                return program;
            }
        };
        try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, null)) {
            return compiler.getTask(null, files, diagnostics,
                    List.of("--release", "11", "-proc:none", "-classpath", System.getProperty("java.class.path"), "-d", classes.toString()),
                    null, List.of(source)).call();
        }
    }
}
