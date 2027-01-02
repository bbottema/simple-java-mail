package org.simplejavamail.springsupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.config.ConfigKeys;
import org.simplejavamail.api.SimpleJavaMail;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.PropertiesPropertySourceLoader;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.simplejavamail.mailer.internal.SelectedSpringMailer.failoverOf;
import static testutil.configcontracts.ConfigurationContractCoverage.record;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Ensures plain Spring uses the same final-property guard as a Java-created Mailer. */
class SimpleJavaMailSpringTlsConfigurationTest {

	private static final String REQUIRED = "simplejavamail.extraproperties.mail.smtp.starttls.required";

	@ParameterizedTest
	@CsvSource({"'', false", "'', true", "locked., false", "locked., true"})
	void bootRejectsCollidingDottedPinsAtStartupInEitherFileOrder(final String scope, final boolean compactFirst) throws Exception {
		final String dashed = "simplejavamail." + scope + "mailers.east-west.smtp.tls.publickeypins";
		final String compact = "simplejavamail." + scope + "mailers.eastwest.smtp.tls.publickeypins";
		final String first = dashed + "=sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=\n";
		final String second = compact + "=sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=\n";
		final String settings = REQUIRED + "=true\n"
				+ "simplejavamail.failover.mailer=east-west\n"
				+ "simplejavamail.mailers.east-west.smtp.host=localhost\n"
				+ "simplejavamail.mailers.east-west.transportstrategy=SMTP_TLS\n"
				+ "simplejavamail.mailers.eastwest.smtp.host=localhost\n"
				+ "simplejavamail.mailers.eastwest.transportstrategy=SMTP_TLS\n"
				+ (compactFirst ? second + first : first + second);
		try (var context = context("SMTP_TLS")) {
			final var environment = context.getEnvironment();
			final var file = new PropertiesPropertySourceLoader().load("application.properties", new ByteArrayResource(settings.getBytes(UTF_8)));
			environment.getPropertySources().addFirst(file.get(0));
			ConfigurationPropertySources.attach(environment);
			assertThatThrownBy(context::refresh).rootCause().isInstanceOf(IllegalArgumentException.class)
					.hasMessageContainingAll(dashed, compact, "application.properties", "distinct Mailer names")
					.hasMessageNotContaining("sha256/");
		}
	}

    @ParameterizedTest
    @ValueSource(strings = {"", "locked."})
    void bootResolvesOneDeclaredNameButRefusesTwoEvenWithIdenticalPins(String scope) throws Exception {
        String key = "simplejavamail." + scope + "mailers.east-west.smtp.tls.publickeypins";
        String compact = key.replace("east-west", "eastwest");
        String variable = compact.toUpperCase(java.util.Locale.ROOT).replace('.', '_');
        String pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        for (boolean ambiguous : new boolean[] {true, false}) {
            try (var context = context("SMTP_TLS")) {
                var route = new java.util.HashMap<String, Object>();
                route.put(REQUIRED, "true");
                route.put("simplejavamail.failover.mailer", "east-west");
                route.put("simplejavamail.mailers.east-west.smtp.host", "localhost");
                route.put("simplejavamail.mailers.east-west.transportstrategy", "SMTP_TLS");
                route.put(key, ambiguous ? pin : "overridden");
                if (ambiguous) {
                    route.put(compact, pin);
                    route.put("simplejavamail.mailers.eastwest.transportstrategy", "SMTP_TLS");
                }
                var env = context.getEnvironment();
                env.getPropertySources().addLast(new MapPropertySource("route", route));
                env.getPropertySources().addFirst(new MapPropertySource("local", Map.of(REQUIRED, "true")));
                env.getPropertySources().replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment", Map.of(variable, pin)));
                ConfigurationPropertySources.attach(env);
                assertThat(env.getProperty(key)).isEqualTo(pin);
                if (ambiguous) {
                    assertThat(env.getProperty(compact)).isEqualTo(pin);
                    assertThatThrownBy(context::refresh).hasStackTraceContaining(variable)
                            .hasStackTraceContaining("systemEnvironment").hasStackTraceContaining("${EAST_PINS}").hasMessageNotContaining(pin);
                } else {
                    context.refresh();
                    var config = context.getBean(SimpleJavaMailConfig.class);
                    var destination = config.get(ConfigKeys.NAMED_MAILERS).get("east-west");
                    assertThat(destination.get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(pin);
                    assertThat(new SpringEnvironmentConfigSource(env).getPropertySourceName(key)).isEqualTo("systemEnvironment");
                    var selected = failoverOf(context.getBean(Mailer.class));
                    assertThat(selected.getOperationalConfig().getServerPublicKeyPins()).containsOnly(pin);
                    assertThat(config.getDiagnostics().toString()).contains("systemEnvironment");
                    assertThat(config.getDiagnostics().toString()).doesNotContain(pin);
                }
            }
        }
    }

    @Test
    void deploymentCanLockTheRelayKeysAcrossAnOverlap() {
        String current = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
        String next = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        try (var context = context("SMTP_TLS")) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
                    REQUIRED, "true", "simplejavamail.locked.smtp.tls.publickeypins", current + ";" + next)));
            context.refresh();
            assertThat(context.getBean(Mailer.class).getOperationalConfig().getServerPublicKeyPins()).containsExactlyInAnyOrder(current, next);
            assertThat(context.getBean(SimpleJavaMailConfig.class).getDiagnostics().toString()).doesNotContain(current, next);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "locked."})
    void aNamedPinNeedsAnExplicitPropertyName(String scope) throws Exception {
        String dotted = "simplejavamail." + scope + "mailers.east.smtp.tls.publickeypins";
        String variable = dotted.toUpperCase(java.util.Locale.ROOT).replace('.', '_');
        String pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        for (String mode : java.util.List.of("unresolved", "literal", "placeholder", "precedence")) {
            try (var context = context("SMTP_TLS")) {
                var settings = new java.util.HashMap<String, Object>();
                settings.put(REQUIRED, "true");
                settings.put("simplejavamail.failover.mailer", "east");
                settings.put("simplejavamail.mailers.east.smtp.host", "localhost");
                settings.put("simplejavamail.mailers.east.transportstrategy", "SMTP_TLS");
                if ("literal".equals(mode)) { settings.put(dotted, pin); }
                if ("placeholder".equals(mode)) { settings.put(dotted, "${EAST_PINS}"); }
                if ("precedence".equals(mode)) { settings.put(dotted, "overridden"); }
                var env = context.getEnvironment();
                env.getPropertySources().addFirst(new MapPropertySource("route", settings));
                String key = "unresolved".equals(mode) || "precedence".equals(mode) ? variable : "EAST_PINS";
                env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("east deployment", Map.of(key, pin)));
                assertThat(env.getProperty(dotted)).isEqualTo(pin);
                if ("unresolved".equals(mode)) {
                    assertThatThrownBy(context::refresh).hasStackTraceContaining(variable)
                            .hasStackTraceContaining("east deployment").hasStackTraceContaining("${EAST_PINS}");
                } else {
                    context.refresh();
                    var config = context.getBean(SimpleJavaMailConfig.class);
                    var east = config.get(ConfigKeys.NAMED_MAILERS).get("east");
                    assertThat(east.get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(pin);
                    try (Mailer destination = SimpleJavaMail.withConfig(east).mailerBuilder().buildMailer()) {
                        assertThat(destination.getOperationalConfig().getServerPublicKeyPins()).containsOnly(pin);
                    }
                    assertThat(context.getBean(Mailer.class).getOperationalConfig().getServerPublicKeyPins()).isEmpty();
                    assertThat(config.getDiagnostics().toString()).doesNotContain(pin);
                }
            }
        }
    }

	@Test
	void rejectsAContradictoryWildcardPropertyDuringContextStartup() {
		final String strategy = "SMTP_TLS";
		try (AnnotationConfigApplicationContext context = context(strategy)) {
			assertThatThrownBy(context::refresh).hasRootCauseInstanceOf(MailException.class)
					.hasStackTraceContaining(strategy + " requires STARTTLS, but mail.smtp.starttls.required disables it.");
		}
		record("rule", "spring.static-construction-rejection");
		record("case", "spring.manual-tls-rejection");
	}

	@Test
	void higherPriorityPlaceholderCanCorrectTheOverride() {
		try (AnnotationConfigApplicationContext context = context("SMTP_TLS")) {
			context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
					REQUIRED, "${smtp.require-tls}", "smtp.require-tls", "true")));
			context.refresh();
			assertThat(context.getBean(Mailer.class).getSession().getProperty("mail.smtp.starttls.required")).isEqualTo("true");
			assertThat(context.getBean(SimpleJavaMailConfig.class).getDiagnostics().toString())
					.contains(REQUIRED + " = true (source: deployment)");
		}
		record("adapter", "spring.manual-context");
		record("case", "spring.manual-tls-success");
	}

	private static AnnotationConfigApplicationContext context(final String strategy) {
		final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
		context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("application", Map.of(
				"simplejavamail.smtp.host", "localhost", "simplejavamail.transportstrategy", strategy,
				"simplejavamail.smtp.username", "test-user", "simplejavamail.smtp.password", "fake-password-or-token",
				REQUIRED, "false")));
		context.register(SimpleJavaMailSpringSupport.class);
		return context;
	}
}
