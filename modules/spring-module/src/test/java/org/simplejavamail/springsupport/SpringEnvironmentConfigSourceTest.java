package org.simplejavamail.springsupport;

import org.simplejavamail.config.ConfigKeys;

import java.time.Duration;
import static testutil.configcontracts.ConfigurationContractCoverage.record;
import static org.simplejavamail.internal.config.ConfigurationSnapshot.locksOf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.config.ConfigDiagnostics;
import org.simplejavamail.config.ConfigDiagnosticGroup;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.ConfigPropertyDiagnostic;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.ConnectionConflictPolicy;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.SpringApplicationJsonEnvironmentPostProcessor;
import org.springframework.boot.env.SystemEnvironmentPropertySourceEnvironmentPostProcessor;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.SimpleCommandLinePropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ByteArrayResource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS;
import static org.simplejavamail.config.ConfigLoader.Property.DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS;
import static org.simplejavamail.config.ConfigLoader.Property.SMIME_SIGNING_KEY_PASSWORD;
import static org.simplejavamail.config.ConfigLoader.Property.SMTP_HOST;

class SpringEnvironmentConfigSourceTest {

	private static final String FIRST_PIN = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
	private static final String SECOND_PIN = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";

	@ParameterizedTest
	@CsvSource({"'', east-west, east_west", "locked., east-west, east_west", "'', east, East", "locked., east, East",
			"'', eastwest, east-west", "locked., east-west, eastwest"})
	void bootRejectsDottedPinsTakenFromAnotherMailerInAHigherProfile(final String scope, final String lower, final String higher) {
		final String prefix = "simplejavamail." + scope + "mailers.";
		final String base = prefix + lower + ".smtp.tls.publickeypins";
		final String profile = prefix + higher + ".smtp.tls.publickeypins";
		final String pin = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
		final var environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("base settings", base, pin));
		environment.getPropertySources().addFirst(new MapPropertySource("deployment profile", Map.of(profile, "${relay.pins}", "relay.pins", pin)));
		ConfigurationPropertySources.attach(environment);

		assertThatThrownBy(() -> loadConfig(environment)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContainingAll(base, "base settings", profile, "deployment profile", "distinct Mailer names")
				.hasMessageNotContaining(pin).hasMessageNotContaining("relay.pins");
	}

	@Test
	void separatePlaceholdersCannotDisambiguateTwoNamesInBootProfileFiles() throws Exception {
		final String base = "simplejavamail.mailers.east-west.smtp.tls.publickeypins";
		final String profile = "simplejavamail.mailers.east_west.smtp.tls.publickeypins";
		final String yaml = "simplejavamail:\n  mailers:\n    east_west:\n      smtp:\n        tls:\n          publickeypins: ${profile.pins}\n";
		final var environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("application.properties",
				Map.of(base, "${base.pins}", "base.pins", "first-list", "profile.pins", "second-list")));
		final var sources = new YamlPropertySourceLoader().load("application-prod.yml", new ByteArrayResource(yaml.getBytes(UTF_8)));
		environment.getPropertySources().addFirst(sources.get(0));
		ConfigurationPropertySources.attach(environment);

		assertThat(environment.getProperty(base)).isEqualTo("second-list");
		assertThatThrownBy(() -> new SpringEnvironmentConfigSource(environment).getProperties())
				.hasMessageContainingAll(base, "application.properties", profile, "application-prod.yml", "distinct Mailer names")
				.hasMessageNotContaining("first-list").hasMessageNotContaining("second-list")
				.hasMessageNotContaining("profile.pins").hasMessageNotContaining("base.pins");
	}

	@ParameterizedTest
	@CsvSource({"'', SYSTEM_PROPERTY, east_west", "locked., SYSTEM_PROPERTY, east_west",
			"'', SYSTEM_PROPERTY, EastWest", "locked., SYSTEM_PROPERTY, EastWest",
			"'', COMMAND_LINE, east_west", "locked., COMMAND_LINE, east_west",
			"'', COMMAND_LINE, EastWest", "locked., COMMAND_LINE, EastWest",
			"'', ENVIRONMENT, EastWest", "locked., ENVIRONMENT, east_west"})
	void bootRejectsJsonPinsThatAlsoSupplyAnotherMailer(final String scope, final JsonInput input, final String other) {
		final String prefix = "simplejavamail." + scope + "mailers.";
		final String base = prefix + "east-west.smtp.tls.publickeypins";
		final String override = prefix + other + ".smtp.tls.publickeypins";
		final var environment = bootJson(input, "{\"" + override + "\":\"" + SECOND_PIN + "\"}");
		environment.getPropertySources().addLast(source("application.properties", base, FIRST_PIN));

		assertThat(environment.getProperty(base)).isEqualTo(SECOND_PIN);
		assertThatThrownBy(() -> loadConfig(environment)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContainingAll(base, "application.properties", override, "spring.application.json", "distinct Mailer names")
				.hasMessageNotContaining(FIRST_PIN).hasMessageNotContaining(SECOND_PIN);
	}

	@ParameterizedTest
	@CsvSource({"'', ENVIRONMENT, east-west, west", "locked., ENVIRONMENT, east-west, west",
			"'', ENVIRONMENT, east-west, east_west", "locked., ENVIRONMENT, east-west, east_west",
			"'', SYSTEM_PROPERTY, east-west, EastWest", "locked., COMMAND_LINE, east-west, east_west",
			"'', COMMAND_LINE, EastWest, east_west", "locked., ENVIRONMENT, EastWest, east_west"})
	void bootKeepsIndependentlyResolvedPinsInOneJsonDocument(final String scope, final JsonInput input,
			final String firstMailer, final String secondMailer) {
		final String prefix = "simplejavamail." + scope + "mailers.";
		final String first = prefix + firstMailer + ".smtp.tls.publickeypins";
		final String second = prefix + secondMailer + ".smtp.tls.publickeypins";
		final var environment = bootJson(input, "{\"" + second + "\":\"" + SECOND_PIN + "\",\"" + first + "\":\"" + FIRST_PIN + "\"}");
		environment.getPropertySources().addLast(source("application.properties", first, "overridden"));

		final var mailers = loadConfig(environment).get(ConfigKeys.NAMED_MAILERS);
		assertThat(mailers.get(firstMailer).get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(FIRST_PIN);
		assertThat(mailers.get(secondMailer).get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(SECOND_PIN);
		final var adapter = new SpringEnvironmentConfigSource(environment);
		assertThat(adapter.getPropertySourceName(first)).isEqualTo("spring.application.json");
		assertThat(adapter.getPropertySourceName(second)).isEqualTo("spring.application.json");
	}

	@ParameterizedTest
	@CsvSource({"'', false", "locked., false", "'', true", "locked., true"})
	void bootAllowsTwoMailersToShareAYamlAnchor(final String scope, final boolean merge) throws Exception {
		final String prefix = "simplejavamail." + scope + "mailers.";
		final String yaml = merge
				? prefix + "east: &relay\n  smtp.tls.publickeypins: " + FIRST_PIN + "\n" + prefix + "west:\n  <<: *relay\n"
				: prefix + "east.smtp.tls.publickeypins: &pins " + FIRST_PIN + "\n" + prefix + "west.smtp.tls.publickeypins: *pins\n";
		final var environment = new StandardEnvironment();
		final var sources = new YamlPropertySourceLoader().load("application.yml", new ByteArrayResource(yaml.getBytes(UTF_8)));
		environment.getPropertySources().addFirst(sources.get(0));
		ConfigurationPropertySources.attach(environment);

		final var mailers = loadConfig(environment).get(ConfigKeys.NAMED_MAILERS);
		assertThat(mailers.get("east").get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(FIRST_PIN);
		assertThat(mailers.get("west").get(ConfigKeys.SMTP_TLS_PUBLIC_KEY_PINS)).containsOnly(FIRST_PIN);
	}

	@ParameterizedTest
	@CsvSource({"false, eastwest", "true, east_west", "true, EastWest", "true, west"})
	void separatelyResolvedDottedPinsKeepSpringPrecedenceAndPlaceholders(final boolean boot, final String other) {
		final String dashed = "simplejavamail.mailers.east-west.smtp.tls.publickeypins";
		final String second = "simplejavamail.mailers." + other + ".smtp.tls.publickeypins";
		final var environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("defaults", dashed, " "));
		environment.getPropertySources().addFirst(new MapPropertySource("routes", Map.of(
				dashed, "${first.pins}", "first.pins", "first", second, "second")));
		if (boot) {
			ConfigurationPropertySources.attach(environment);
		}

		final var captured = new SpringEnvironmentConfigSource(environment);
		final var properties = captured.getProperties();
		assertThat(properties.get(dashed)).isEqualTo("first");
		assertThat(properties.get(second)).isEqualTo("second");
		assertThat(captured.getPropertySourceName(dashed)).isEqualTo("routes");
		assertThat(captured.getPropertySourceName(second)).isEqualTo("routes");
	}

	@Test
	void aSingleDottedPinOnlyAppliesToItsDeclaredMailerEvenWhenBootRecognizesBothSpellings() {
		final String key = "simplejavamail.mailers.east-west.smtp.tls.publickeypins";
		final String other = "simplejavamail.mailers.eastwest.smtp.tls.publickeypins";
		final var environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("routes", Map.of(
				key, "first", "simplejavamail.mailers.eastwest.smtp.host", "localhost")));
		ConfigurationPropertySources.attach(environment);

		assertThat(environment.getProperty(other)).isEqualTo("first");
		final var properties = new SpringEnvironmentConfigSource(environment).getProperties();
		assertThat(properties.get(key)).isEqualTo("first");
		assertThat(properties).doesNotContainKey(other);
	}

    @ParameterizedTest
    @ValueSource(strings = {"", "locked."})
    void exactNamedPinWinnersKeepTheirSourceEvenWithBoot(String scope) {
        String root = "simplejavamail." + scope + "mailers.";
        for (String name : java.util.List.of("east_west", "EastWest")) {
            String key = root + name + ".smtp.tls.publickeypins";
            String other = root + "east-west.smtp.tls.publickeypins";
            var environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(source("owner", key, " "));
            environment.getPropertySources().addFirst(source("other", other, "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="));
            ConfigurationPropertySources.attach(environment);
            var captured = new SpringEnvironmentConfigSource(environment);
            assertThat(environment.getProperty(key)).isBlank();
            assertThat(captured.getProperties().get(key)).isEqualTo(" ");
            assertThat(captured.getPropertySourceName(key)).isEqualTo("owner");
            assertThat(captured.getPropertySourceName(other)).isEqualTo("other");
            assertThatThrownBy(() -> loadConfig(environment)).hasMessageContaining("owner").hasMessageContaining(key);
        }
    }

    @Test
    void ambiguousEnvironmentSpellingCannotChooseBetweenTwoDottedDefinitions() {
        var environment = new StandardEnvironment();
        String key = "SIMPLEJAVAMAIL_MAILERS_EAST_WEST_SMTP_TLS_PUBLICKEYPINS";
        environment.getPropertySources().addFirst(new MapPropertySource("definitions", Map.of(
                "simplejavamail.mailers.east_west.smtp.tls.publickeypins", "overridden",
                "simplejavamail.mailers.east-west.smtp.tls.publickeypins", "overridden")));
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("deployment", Map.of(key, "private-list")));
        assertThatThrownBy(() -> loadConfig(environment)).hasMessageContaining("deployment")
                .hasMessageContaining(key).hasMessageNotContaining("private-list");
    }

    @ParameterizedTest
    @ValueSource(strings = {"EAST", "EAST_WEST"})
    void bootCannotDiscoverANamedPinByGuessingTheMailerName(String name) {
        String key = "SIMPLEJAVAMAIL_MAILERS_" + name + "_SMTP_TLS_PUBLICKEYPINS";
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("deployment", Map.of(key, "private-list")));
        ConfigurationPropertySources.attach(environment);
        assertThatThrownBy(() -> loadConfig(environment)).hasMessageContaining("deployment")
                .hasMessageContaining(key).hasMessageNotContaining("private-list");
    }

	@Test
	void smimeCacheCapacityKeepsSpringSourceAuthorityAndVisibleMetadata() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addLast(source("application", "simplejavamail.smime.cache.capacity", "10000"));
		environment.getPropertySources().addFirst(new MapPropertySource("central cache policy", Map.of(
				"simple-java-mail.locked.smime.cache.capacity", "${retained.keys}", "retained.keys", "0")));
		ConfigurationPropertySources.attach(environment);
		final SimpleJavaMailConfig config = loadConfig(environment);

		assertThat(config.get(ConfigKeys.SMIME_KEY_CACHE_CAPACITY)).isZero();
		assertThat(locksOf(config).contains(ConfigLoader.Property.SMIME_KEY_CACHE_CAPACITY)).isTrue();
		final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), "simplejavamail.locked.smime.cache.capacity");
		assertThat(diagnostic.getSourceName()).isEqualTo("central cache policy");
		assertThat(diagnostic.getDisplayValue()).isEqualTo("0");
		assertThat(diagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.MESSAGE_SECURITY);
		assertThat(diagnostic.isRedacted()).isFalse();
	}

	@Test
	void importLimitsKeepSpringPrecedencePlaceholdersAndLockedMetadata() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addLast(new MapPropertySource("application import choices", Map.of(
				"simplejavamail.conversion.import.maximuminputbytes", "10",
				"simplejavamail.conversion.import.maximumpartcount", "500")));
		environment.getPropertySources().addFirst(new MapPropertySource("deployment import choices", Map.of(
				"simple-java-mail.conversion.import.maximuminputbytes", "${accepted.bytes}", "accepted.bytes", "4294967296",
				"simplejavamail.locked.conversion.import.maximumpartcount", "100",
				"simplejavamail.conversion.import.maximumnestingdepth", "0")));
		ConfigurationPropertySources.attach(environment);
		final SimpleJavaMailConfig config = loadConfig(environment);
		assertThat(config.get(ConfigKeys.IMPORT_MAXIMUM_INPUT_BYTES)).isEqualTo(4_294_967_296L);
		assertThat(config.get(ConfigKeys.IMPORT_MAXIMUM_PART_COUNT)).isEqualTo(100);
		assertThat(config.get(ConfigKeys.IMPORT_MAXIMUM_NESTING_DEPTH)).isZero();
		assertThat(locksOf(config).contains(ConfigLoader.Property.IMPORT_MAXIMUM_PART_COUNT)).isTrue();
		final ConfigPropertyDiagnostic ordinary = diagnostic(config.getDiagnostics(), ConfigKeys.IMPORT_MAXIMUM_INPUT_BYTES.key());
		assertThat(ordinary.getSourceName()).isEqualTo("deployment import choices");
		assertThat(ordinary.getDisplayValue()).isEqualTo("4294967296");
		assertThat(ordinary.getGroup()).isEqualTo(ConfigDiagnosticGroup.DIAGNOSTICS_AND_VALIDATION);
		assertThat(ordinary.isRedacted()).isFalse();
		assertThat(diagnostic(config.getDiagnostics(), "simplejavamail.locked.conversion.import.maximumpartcount").getSourceName())
				.isEqualTo("deployment import choices");
	}

	@ParameterizedTest
	@ValueSource(strings = {"simplejavamail.proxy.socks5bridge.port", "simplejavamail.locked.proxy.socks5bridge.port",
			"simplejavamail.mailers.backup.proxy.socks5bridge.port", "simplejavamail.locked.mailers.backup.proxy.socks5bridge.port"})
	void bridgePortInputsRequireMigrationAndIdentifyTheSpringSource(final String key) {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("bridge defaults", key, "1082"));
		environment.getPropertySources().addFirst(new MapPropertySource("proxy deployment", Map.of(
				key, "${bridge.listener.port}", "bridge.listener.port", "1081")));
		assertRemovedBridgePort(environment, "proxy deployment");
	}

	@ParameterizedTest
	@ValueSource(strings = {"simple-java-mail.proxy.socks5bridge.port",
			"simple-java-mail.locked.mailers.backup.proxy.socks5bridge.port"})
	void relaxedBootInputsCannotSilentlyRetainTheRemovedSetting(final String key) {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("Boot proxy deployment", key, "1081"));
		ConfigurationPropertySources.attach(environment);
		assertRemovedBridgePort(environment, "Boot proxy deployment");
	}

	@ParameterizedTest
	@ValueSource(strings = {"SIMPLEJAVAMAIL_LOCKED_PROXY_SOCKS5BRIDGE_PORT",
			"SIMPLEJAVAMAIL_MAILERS_MY_BACKUP_PROXY_SOCKS5BRIDGE_PORT"})
	void uppercaseSpringEnvironmentInputsRequireMigration(final String key) {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("proxy environment", Map.of(key, "1081")));
		assertRemovedBridgePort(environment, "proxy environment");
	}

	@ParameterizedTest
	@ValueSource(strings = {"", "${missing.bridge.listener.port}", "private-invalid-port"})
	void retiredSettingValuesAreNotResolvedBeforeMigrationGuidance(final String value) {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("obsolete proxy deployment", "simplejavamail.proxy.socks5bridge.port", value));
		assertRemovedBridgePort(environment, "obsolete proxy deployment");
	}

	@Test
	void nonEnumerableSourcesCannotRetainARemovedRootSetting() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new org.springframework.core.env.PropertySource<Object>("private proxy deployment") {
			@Override public Object getProperty(final String name) {
				return name.equals("simplejavamail.locked.proxy.socks5bridge.port") ? "${missing.listener.port}" : null;
			}
		});
		assertRemovedBridgePort(environment, "private proxy deployment");
	}

	@Test
	void resolvesConnectionConflictPolicyAfterSpringPrecedenceAndPlaceholderResolution() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("application", "simplejavamail.connection.conflictpolicy", "REJECT_CONFLICTS"));
		environment.getPropertySources().addFirst(new MapPropertySource("deployment", Map.of(
				"simple-java-mail.connection.conflictpolicy", "${mail.conflict.policy}",
				"mail.conflict.policy", "ALLOW_EXPLICIT_OVERRIDES")));
		ConfigurationPropertySources.attach(environment);
		final SimpleJavaMailConfig config = loadConfig(environment);
		assertThat(config.get(ConfigKeys.CONNECTION_CONFLICT_POLICY)).isSameAs(ConnectionConflictPolicy.ALLOW_EXPLICIT_OVERRIDES);
		final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), ConfigKeys.CONNECTION_CONFLICT_POLICY.key());
		assertThat(diagnostic.getDisplayValue()).isEqualTo("ALLOW_EXPLICIT_OVERRIDES");
		assertThat(diagnostic.getSourceName()).isEqualTo("deployment");
		assertThat(diagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.SMTP_CONNECTION);
		assertThat(diagnostic.isRedacted()).isFalse();
		record("adapter", "spring.environment");
		record("rule", "spring.source-precedence");
		record("case", "spring.environment-policy");
	}

	@Test
	void resolvesLockedConnectionConflictPolicyWithoutChangingTheOrdinarySchema() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("application", "simplejavamail.connection.conflictpolicy", "ALLOW_EXPLICIT_OVERRIDES"));
		environment.getPropertySources().addFirst(new MapPropertySource("central deployment", Map.of(
				"simplejavamail.locked.connection.conflictpolicy", "${mail.conflict.policy}",
				"mail.conflict.policy", "REJECT_CONFLICTS")));
		ConfigurationPropertySources.attach(environment);
		final SimpleJavaMailConfig config = loadConfig(environment);
		assertThat(config.get(ConfigKeys.CONNECTION_CONFLICT_POLICY)).isSameAs(ConnectionConflictPolicy.REJECT_CONFLICTS);
		assertThat(locksOf(config).contains(ConfigLoader.Property.CONNECTION_CONFLICT_POLICY)).isTrue();
		assertThat(diagnostic(config.getDiagnostics(), "simplejavamail.locked.connection.conflictpolicy").getSourceName())
				.isEqualTo("central deployment");
	}

	@Test
	void invalidConnectionConflictPolicyNamesIdentifyTheSpringPropertySource() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("deployment", "simplejavamail.connection.conflictpolicy", "LAST_WINS"));
		assertThatThrownBy(() -> loadConfig(environment)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("simplejavamail.connection.conflictpolicy", "deployment", "connection conflict policy");
	}

	@Test
	void resolvesIndividualSocketTimeoutsThroughRelaxedNamesPlaceholdersAndLocks() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("socket defaults", Map.of(
				"simple-java-mail.defaults.connecttimeoutmillis", "10000",
				"simplejavamail.defaults.readtimeoutmillis", "30000",
				"simplejavamail.defaults.writetimeoutmillis", "${write.timeout}", "write.timeout", "45000",
				"simplejavamail.locked.defaults.readtimeoutmillis", "20000")));
		ConfigurationPropertySources.attach(environment);

		final ConfigDiagnostics diagnostics = load(environment);
		final Map<String, String> expected = Map.of("connect", "10000", "read", "20000", "write", "45000");
		for (final Map.Entry<String, String> timeout : expected.entrySet()) {
			final String prefix = timeout.getKey().equals("read") ? "simplejavamail.locked.defaults." : "simplejavamail.defaults.";
			final ConfigPropertyDiagnostic diagnostic = diagnostic(diagnostics, prefix + timeout.getKey() + "timeoutmillis");
			assertThat(diagnostic.getDisplayValue()).isEqualTo(timeout.getValue());
			assertThat(diagnostic.getSourceName()).isEqualTo("socket defaults");
			assertThat(diagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.SMTP_CONNECTION);
			assertThat(diagnostic.isRedacted()).isFalse();
		}
	}

	@Test
	void lockedNamespaceSupportsAliasesPlaceholdersAndUnderlyingSourceNames() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("central deployment", Map.of(
				"simplejavamail.locked.smtp.host", "${relay.host}", "relay.host", "relay.example.org",
				"simplejavamail.locked.javaxmail.debug-out", "STDERR",
				"simplejavamail.locked.extraproperties.mail.smtp.auth", "true")));
		environment.getPropertySources().addFirst(source("application override", SMTP_HOST.key(), "ignored.example.org"));
		ConfigurationPropertySources.attach(environment);
		final SimpleJavaMailConfig config = loadConfig(environment);
		assertThat(config.get(ConfigKeys.SMTP_HOST)).isEqualTo("relay.example.org");
		assertThat(locksOf(config).contains(SMTP_HOST)).isTrue();
		assertThat(config.getDiagnostics().toString()).contains("simplejavamail.locked.smtp.host = relay.example.org (source: central deployment)",
				"simplejavamail.locked.javaxmail.debug.out = STDERR", "simplejavamail.locked.extraproperties.mail.smtp.auth = true");
		record("rule", "spring.lock-authority");
		record("case", "spring.locked-setting");
	}

	@Test
	void resolvesCreationAgeExpirationThroughSpringWithoutLosingClusterSources() {
		final StandardEnvironment environment = new StandardEnvironment();
		final UUID clusterKey = UUID.fromString("00000000-0000-0000-0000-000000000301");
		final String clusterPrefix = "simplejavamail.defaults.connectionpool.clusters.orders.";
		final String clusterAgeProperty = clusterPrefix + "expireaftercreation.millis";
		environment.getPropertySources().addFirst(new MapPropertySource("pool defaults", Map.of(
				DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS.key(), "0450000",
				clusterPrefix + "clusterkey.uuid", clusterKey.toString(),
				clusterAgeProperty, "600000")));
		environment.getPropertySources().addFirst(source("deployment values", "pool.creationAge", "0900000"));
		environment.getPropertySources().addFirst(source("profile override", clusterAgeProperty, "${pool.creationAge}"));
		ConfigurationPropertySources.attach(environment);

		final SimpleJavaMailConfig config = loadConfig(environment);
		final Map<UUID, ConnectionPoolClusterConfig> clusters = config.get(ConfigKeys.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS);

		assertThat(config.get(ConfigKeys.CONNECTION_POOL_EXPIRE_AFTER_CREATION)).isEqualTo(Duration.ofMillis(450000));
		assertThat(clusters.get(clusterKey).getExpireAfterCreation()).isEqualTo(Duration.ofMillis(900000));
		assertThat(diagnostic(config.getDiagnostics(), DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS.key()).getSourceName())
				.isEqualTo("pool defaults");
		final ConfigPropertyDiagnostic clusterDiagnostic = diagnostic(config.getDiagnostics(), clusterAgeProperty);
		assertThat(clusterDiagnostic.getDisplayValue()).isEqualTo("900000");
		assertThat(clusterDiagnostic.getSourceName()).isEqualTo("profile override");
		assertThat(clusterDiagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.EXECUTION_AND_POOLING);
		assertThat(clusterDiagnostic.isRedacted()).isFalse();
	}

	@ParameterizedTest
	@ValueSource(ints = {0, -1})
	void preservesCreationAgeValuesAndSourcesForValidationByTheBatchModule(final int value) {
		final StandardEnvironment environment = new StandardEnvironment();
		final UUID clusterKey = UUID.fromString("00000000-0000-0000-0000-000000000301");
		final String globalProperty = DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS.key();
		final String clusterProperty = "simplejavamail.defaults.connectionpool.clusters." + clusterKey + ".expireaftercreation.millis";
		environment.getPropertySources().addFirst(new MapPropertySource("pool defaults", Map.of(
				globalProperty, "450000", clusterProperty, "600000")));
		environment.getPropertySources().addFirst(new MapPropertySource("deployment values", Map.of(
				globalProperty, Integer.toString(value), clusterProperty, Integer.toString(value))));
		ConfigurationPropertySources.attach(environment);

		final SimpleJavaMailConfig config = loadConfig(environment);
		final Map<UUID, ConnectionPoolClusterConfig> clusters = config.get(ConfigKeys.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS);
		assertThat(config.get(ConfigKeys.CONNECTION_POOL_EXPIRE_AFTER_CREATION)).isEqualTo(Duration.ofMillis(value));
		assertThat(clusters.get(clusterKey).getExpireAfterCreation()).isEqualTo(Duration.ofMillis(value));
		for (String property : new String[] {globalProperty, clusterProperty}) {
			final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), property);
			assertThat(diagnostic.getDisplayValue()).isEqualTo(Integer.toString(value));
			assertThat(diagnostic.getSourceName()).isEqualTo("deployment values");
			assertThat(diagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.EXECUTION_AND_POOLING);
			assertThat(diagnostic.isRedacted()).isFalse();
		}
	}

	@ParameterizedTest
	@ValueSource(strings = {"false", "2147483648"})
	void rejectsMalformedOrOverflowingCreationAgeValuesWithTheirSpringSources(final String value) {
		final String globalProperty = DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS.key();
		final String clusterProperty = "simplejavamail.defaults.connectionpool.clusters.orders.expireaftercreation.millis";
		for (String property : new String[] {globalProperty, clusterProperty}) {
			final StandardEnvironment environment = new StandardEnvironment();
			environment.getPropertySources().addFirst(source("invalid deployment", property, value));
			assertThatThrownBy(() -> loadConfig(environment))
					.isInstanceOf(IllegalArgumentException.class)
					.hasMessageContaining(property)
					.hasMessageContaining("invalid deployment")
					.hasMessageContaining("integer");
		}
	}

	@Test
	void resolvesLegacyContentPermissionWithSpringPrecedenceAndVisibleTypedDiagnostics() {
		final StandardEnvironment environment = new StandardEnvironment();
		final ConfigLoader.Property property = ConfigLoader.Property.SMTP_LEGACY_CONTENT_SUPPORT;
		environment.getPropertySources().addFirst(source("defaults", property.key(), "true"));
		environment.getPropertySources().addFirst(source("production", property.key(), "false"));
		final SimpleJavaMailConfig config = loadConfig(environment);
		assertThat(config.get(ConfigKeys.SMTP_LEGACY_CONTENT_SUPPORT)).isFalse();
		final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), property.key());
		assertThat(diagnostic.getDisplayValue()).isEqualTo("false");
		assertThat(diagnostic.getSourceName()).isEqualTo("production");
		assertThat(diagnostic.isRedacted()).isFalse();
		assertThat(diagnostic.getGroup()).isEqualTo(ConfigDiagnosticGroup.SMTP_CONNECTION);
	}

	@Test
	void resolvesQueueSettingsWithSpringPrecedenceAndTypedDiagnostics() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(new MapPropertySource("queue defaults", Map.of(
				"simplejavamail.defaults.async.queue.capacity", "8",
				"simplejavamail.defaults.async.queue.overflowpolicy", "WAIT_FOR_CAPACITY",
				"simplejavamail.defaults.async.queue.waittimeoutmillis", "250")));
		environment.getPropertySources().addFirst(source("production queue", "simplejavamail.defaults.async.queue.capacity", "03"));
		final SimpleJavaMailConfig config = loadConfig(environment);
		final AsyncQueueOverflowPolicy policy = config.get(ConfigKeys.DEFAULT_ASYNC_QUEUE_OVERFLOW_POLICY);
		assertThat(policy).isEqualTo(AsyncQueueOverflowPolicy.WAIT_FOR_CAPACITY);
		assertThat(diagnostic(config.getDiagnostics(), ConfigLoader.Property.DEFAULT_ASYNC_QUEUE_CAPACITY.key()).getDisplayValue()).isEqualTo("3");
		assertThat(diagnostic(config.getDiagnostics(), ConfigLoader.Property.DEFAULT_ASYNC_QUEUE_CAPACITY.key()).getSourceName()).isEqualTo("production queue");
	}


	@Test
	void reportsTheHighestPriorityUnderlyingSpringPropertySource() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("low priority", SMTP_HOST.key(), "low.example.test"));
		environment.getPropertySources().addFirst(source("application-production.properties", SMTP_HOST.key(), "smtp.example.test"));
		ConfigurationPropertySources.attach(environment);
		assertThat(environment.getPropertySources().get("configurationProperties")).isNotNull();

		final ConfigPropertyDiagnostic diagnostic = diagnostic(load(environment), SMTP_HOST.key());

		assertThat(diagnostic.getDisplayValue()).isEqualTo("smtp.example.test");
		assertThat(diagnostic.getSourceName()).isEqualTo("application-production.properties");
	}

	@Test
	void reportsTheSourceOfACompatibilityAliasWhileDisplayingTheCanonicalName() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source(
				"legacy application properties",
				"simplejavamail.smime.signing.key-password",
				"secret"));

		final SimpleJavaMailConfig config = loadConfig(environment);
		final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), SMIME_SIGNING_KEY_PASSWORD.key());

		assertThat(config.get(ConfigKeys.SMIME_SIGNING_KEY_PASSWORD)).isEqualTo("secret");
		assertThat(diagnostic.getPropertyName()).isEqualTo(SMIME_SIGNING_KEY_PASSWORD.key());
		assertThat(diagnostic.getSourceName()).isEqualTo("legacy application properties");
		assertThat(diagnostic.isRedacted()).isTrue();
		record("case", "spring.compatibility-alias");
	}

	@Test
	void preservesCanonicalKeyPreferenceOverCompatibilityAliases() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source(
				"low priority canonical source",
				SMIME_SIGNING_KEY_PASSWORD.key(),
				"old secret"));
		environment.getPropertySources().addFirst(source(
				"high priority compatibility source",
				"simplejavamail.smime.signing.key-password",
				"new secret"));

		final SimpleJavaMailConfig config = loadConfig(environment);
		final ConfigPropertyDiagnostic diagnostic = diagnostic(config.getDiagnostics(), SMIME_SIGNING_KEY_PASSWORD.key());

		assertThat(config.get(ConfigKeys.SMIME_SIGNING_KEY_PASSWORD)).isEqualTo("old secret");
		assertThat(diagnostic.getSourceName()).isEqualTo("low priority canonical source");
		record("rule", "spring.canonical-alias");
		record("case", "spring.canonical-alias-preference");
	}

	@Test
	void reportsWhereTheSimpleJavaMailPropertyWasDeclaredRatherThanThePlaceholderValue() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("placeholder values", "smtp.target", "smtp.example.test"));
		environment.getPropertySources().addFirst(source("mail settings", SMTP_HOST.key(), "${smtp.target}"));

		final ConfigPropertyDiagnostic diagnostic = diagnostic(load(environment), SMTP_HOST.key());

		assertThat(diagnostic.getDisplayValue()).isEqualTo("smtp.example.test");
		assertThat(diagnostic.getSourceName()).isEqualTo("mail settings");
		record("rule", "spring.placeholder-provenance");
		record("case", "spring.placeholder-source");
	}

	@Test
	void reportsIndividualSourcesForWildcardProperties() {
		final StandardEnvironment environment = new StandardEnvironment();
		final String clusterPrefix = "simplejavamail.defaults.connectionpool.clusters.orders.";
		final String maximumSize = clusterPrefix + "maxsize";
		final Map<String, Object> lowPriority = new LinkedHashMap<>();
		lowPriority.put(clusterPrefix + "clusterkey.uuid", "00000000-0000-0000-0000-000000000301");
		lowPriority.put(maximumSize, "3");
		lowPriority.put(extra("mail.smtp.timeout"), "1000");
		lowPriority.put(extra("mail.smtp.connectiontimeout"), "500");
		environment.getPropertySources().addFirst(new MapPropertySource("low priority", lowPriority));
		environment.getPropertySources().addFirst(new MapPropertySource("profile override",
				Map.of(extra("mail.smtp.timeout"), "2000", maximumSize, "05")));

		final ConfigDiagnostics diagnostics = load(environment);

		assertThat(diagnostic(diagnostics, extra("mail.smtp.timeout")).getDisplayValue()).isEqualTo("2000");
		assertThat(diagnostic(diagnostics, extra("mail.smtp.timeout")).getSourceName()).isEqualTo("profile override");
		assertThat(diagnostic(diagnostics, extra("mail.smtp.connectiontimeout")).getSourceName()).isEqualTo("low priority");
		final ConfigPropertyDiagnostic clusterSize = diagnostic(diagnostics, maximumSize);
		assertThat(clusterSize.getDisplayValue()).isEqualTo("5");
		assertThat(clusterSize.getSourceName()).isEqualTo("profile override");
		record("rule", "spring.wildcard-provenance");
		record("case", "spring.wildcard-source");
	}

	@Test
	void locatesTheUnderlyingSourceWhenBootResolvesARelaxedPropertyName() {
		final StandardEnvironment environment = new StandardEnvironment();
		environment.getPropertySources().addFirst(source("relaxed application config", "simple-java-mail.smtp.host", "smtp.example.test"));
		ConfigurationPropertySources.attach(environment);

		final ConfigPropertyDiagnostic diagnostic = diagnostic(load(environment), SMTP_HOST.key());

		assertThat(diagnostic.getDisplayValue()).isEqualTo("smtp.example.test");
		assertThat(diagnostic.getSourceName()).isEqualTo("relaxed application config");
		record("rule", "spring.relaxed-name");
		record("case", "spring.relaxed-source");
	}

	private static void assertRemovedBridgePort(final StandardEnvironment environment, final String sourceName) {
		assertThatThrownBy(() -> loadConfig(environment)).isInstanceOf(IllegalArgumentException.class)
				.hasMessageContainingAll("authenticated SOCKS bridge has been removed", "Remove property", sourceName, "connects directly");
	}

	private static ConfigDiagnostics load(final StandardEnvironment environment) {
		return loadConfig(environment).getDiagnostics();
	}

	private static SimpleJavaMailConfig loadConfig(final StandardEnvironment environment) {
		return ConfigLoader.builder()
				.withSource(new SpringEnvironmentConfigSource(environment))
				.load();
	}

	private static ConfigPropertyDiagnostic diagnostic(final ConfigDiagnostics diagnostics, final String propertyName) {
		return diagnostics.getGroups().stream()
				.flatMap(group -> diagnostics.getProperties(group).stream())
				.filter(property -> property.getPropertyName().equals(propertyName))
				.findFirst()
				.orElseThrow(() -> new AssertionError("No diagnostic found for " + propertyName));
	}

	private static MapPropertySource source(final String sourceName, final String propertyName, final Object value) {
		final Map<String, Object> properties = new LinkedHashMap<>();
		properties.put(propertyName, value);
		return new MapPropertySource(sourceName, properties);
	}

	private enum JsonInput { SYSTEM_PROPERTY, COMMAND_LINE, ENVIRONMENT }

	private static StandardEnvironment bootJson(final JsonInput input, final String json) {
		final var environment = new StandardEnvironment();
		final var sources = environment.getPropertySources();
		sources.replace("systemProperties", new MapPropertySource("systemProperties",
				input == JsonInput.SYSTEM_PROPERTY ? Map.of("spring.application.json", json) : Map.of()));
		sources.replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment",
				input == JsonInput.ENVIRONMENT ? Map.of("SPRING_APPLICATION_JSON", json) : Map.of()));
		if (input == JsonInput.COMMAND_LINE) {
			sources.addFirst(new SimpleCommandLinePropertySource("--spring.application.json=" + json));
		}
		final var application = new SpringApplication(SpringEnvironmentConfigSourceTest.class);
		ConfigurationPropertySources.attach(environment);
		new SystemEnvironmentPropertySourceEnvironmentPostProcessor().postProcessEnvironment(environment, application);
		new SpringApplicationJsonEnvironmentPostProcessor().postProcessEnvironment(environment, application);
		ConfigurationPropertySources.attach(environment);
		return environment;
	}

	private static String extra(final String propertyName) {
		return "simplejavamail.extraproperties." + propertyName;
	}
}
