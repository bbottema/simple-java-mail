package org.simplejavamail.internal.clisupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class CliMailerProfileTest {
	@TempDir
	Path workingDirectory;

    @Test
    void pinOrderDoesNotChangeThePolicyButEitherRelayCanChangeKeys() {
        String first = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";
        String next = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
        for (String root : java.util.List.of("", "locked.", "mailers.east.", "locked.mailers.east.")) {
            var values = new java.util.HashMap<String, String>();
            values.put("simplejavamail.failover.mailer", "east");
            values.put("simplejavamail.mailers.east.smtp.host", "east.example.org");
            String key = "simplejavamail." + root + "smtp.tls.publickeypins";
            values.put(key, first + ";" + next);
            var both = profile(ConfigLoader.builder().withMap(values).load(), new byte[32]);
            values.put(key, next + ";" + first);
            assertThat(profile(ConfigLoader.builder().withMap(values).load(), new byte[32])).as(root).isEqualTo(both);
            values.put(key, next);
            assertThat(profile(ConfigLoader.builder().withMap(values).load(), new byte[32])).as(root).isNotEqualTo(both);
        }
    }

	@Test
	void equivalentSnapshotsMatchWhileSecretsAndDaemonKeysSeparateProfiles() {
		final String firstPassword = "password-" + UUID.randomUUID();
		final String secondPassword = "password-" + UUID.randomUUID();
		final byte[] firstDaemonKey = new byte[32];
		final byte[] secondDaemonKey = new byte[32];
		secondDaemonKey[0] = 1;
		final CliMailerProfile first = profile(config(firstPassword), firstDaemonKey);
		final CliMailerProfile equivalent = profile(config(firstPassword), firstDaemonKey);
		final CliMailerProfile changedSecret = profile(config(secondPassword), firstDaemonKey);
		final CliMailerProfile anotherDaemon = profile(config(firstPassword), secondDaemonKey);

		assertThat(first).isEqualTo(equivalent).hasSameHashCodeAs(equivalent);
		assertThat(first).isNotEqualTo(changedSecret).isNotEqualTo(anotherDaemon);
		assertThat(first.toString()).doesNotContain(firstPassword).isEqualTo("CliMailerProfile{<redacted>}");
	}

	@Test
	void legacyContentPermissionSeparatesDaemonMailerProfiles() {
		final ConfigLoader.Property property = ConfigLoader.Property.SMTP_LEGACY_CONTENT_SUPPORT;
		final CliMailerProfile strict = profile(ConfigLoader.builder().withMap(Map.of(property.key(), false)).load(), new byte[32]);
		final CliMailerProfile legacy = profile(ConfigLoader.builder().withMap(Map.of(property.key(), true)).load(), new byte[32]);
		assertThat(strict).isNotEqualTo(legacy);
	}

	@Test
	void smimeCapacitySeparatesProfilesWhileEquivalentParsedChoicesRemainCompatible() {
		final String key = org.simplejavamail.config.ConfigKeys.SMIME_KEY_CACHE_CAPACITY.key();
		final CliMailerProfile disabled = profile(ConfigLoader.builder().withMap(Map.of(key, 0)).load(), new byte[32]);
		final CliMailerProfile retained = profile(ConfigLoader.builder().withMap(Map.of(key, 1)).load(), new byte[32]);
		final CliMailerProfile equivalent = profile(ConfigLoader.builder().withMap(Map.of(key, "1")).load(), new byte[32]);
		final CliMailerProfile unlimited = profile(ConfigLoader.builder().withMap(Map.of(key, -1)).load(), new byte[32]);
		assertThat(retained).isEqualTo(equivalent).hasSameHashCodeAs(equivalent);
		assertThat(disabled).isNotEqualTo(retained).isNotEqualTo(unlimited);
		assertThat(retained).isNotEqualTo(unlimited);
	}

	private CliMailerProfile profile(final SimpleJavaMailConfig config, final byte[] daemonKey) {
		return CliMailerProfile.create(config, List.of(), daemonKey, workingDirectory);
	}

	@Test
	void namedRouteSettingsLocksDurationsAndKeyContentsParticipateInIdentity() throws Exception {
		final Path key = workingDirectory.resolve("failover-key.pem");
		Files.writeString(key, "first key");
		final Properties properties = new Properties();
		properties.setProperty("simplejavamail.failover.mailer", "other");
		properties.setProperty("simplejavamail.failover.primary.recheckinterval", "PT30S");
		properties.setProperty("simplejavamail.mailers.other.smtp.host", "other.example.org");
		properties.setProperty("simplejavamail.mailers.other." + ConfigLoader.Property.DKIM_PRIVATE_KEY_FILE_OR_DATA.key().substring("simplejavamail.".length()),
				key.getFileName().toString());
		final SimpleJavaMailConfig firstConfig = ConfigLoader.builder().withProperties(properties).load();
		final CliMailerProfile first = profile(firstConfig, new byte[32]);
		assertThat(first).isEqualTo(profile(ConfigLoader.builder().withProperties(properties).load(), new byte[32]));
		Files.writeString(key, "second key");
		assertThat(first).isNotEqualTo(profile(firstConfig, new byte[32]));
		Files.writeString(key, "first key");
		properties.setProperty("simplejavamail.locked.mailers.other.smtp.host", "other.example.org");
		assertThat(first).isNotEqualTo(profile(ConfigLoader.builder().withProperties(properties).load(), new byte[32]));
	}

	private static SimpleJavaMailConfig config(final String password) {
		final Properties properties = new Properties();
		properties.setProperty(ConfigLoader.Property.SMTP_HOST.key(), "smtp.example.test");
		properties.setProperty(ConfigLoader.Property.SMTP_PASSWORD.key(), password);
		return ConfigLoader.builder().withProperties(properties).load();
	}
}
