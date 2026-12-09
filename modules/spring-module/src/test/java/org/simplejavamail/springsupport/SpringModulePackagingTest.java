package org.simplejavamail.springsupport;

import org.junit.jupiter.api.Test;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.ConfigLoader.Property;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

import static testutil.configcontracts.ConfigurationContractCoverage.record;
import static org.assertj.core.api.Assertions.assertThat;

public class SpringModulePackagingTest {

	private static final String AUTO_CONFIGURATION_IMPORTS =
			"META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";
	private static final String AUTO_CONFIGURATION_METADATA = "META-INF/spring-autoconfigure-metadata.properties";
	private static final String CONFIGURATION_METADATA = "META-INF/spring-configuration-metadata.json";

	@Test
	public void productionOutputMustNotContainSpringApplicationConfig() throws URISyntaxException {
		final File productionRoot = productionRoot();

		for (String applicationConfig : Arrays.asList(
				"application.properties",
				"application.yml",
				"application.yaml",
				"bootstrap.properties",
				"bootstrap.yml",
				"bootstrap.yaml")) {
			assertThat(new File(productionRoot, applicationConfig))
					.as("Library production output must not provide %s", applicationConfig)
					.doesNotExist();
		}
	}

	@Test
	void productionOutputContainsOnlyTheImportsBasedAutoConfigurationRegistration() throws IOException, URISyntaxException {
		final File productionRoot = productionRoot();
		final File imports = new File(productionRoot, AUTO_CONFIGURATION_IMPORTS);
		final File metadata = new File(productionRoot, AUTO_CONFIGURATION_METADATA);

		assertThat(imports).isFile();
		assertThat(readUtf8(imports).trim())
				.isEqualTo(SimpleJavaMailAutoConfiguration.class.getName());
		assertThat(new File(productionRoot, "META-INF/spring.factories")).doesNotExist();
		assertThat(metadata).isFile();
		assertThat(readUtf8(metadata)).contains(
				SimpleJavaMailAutoConfiguration.class.getName() + ".ConditionalOnClass=org.simplejavamail.api.SimpleJavaMail");
		assertThat(new File(productionRoot, CONFIGURATION_METADATA)).isFile();
	}

	@Test
	void configurationMetadataCoversEverySupportedProperty() throws IOException, URISyntaxException {
		final String configurationMetadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		assertThat(configurationMetadata).doesNotContain("socks5bridge");

		for (Property property : Property.values()) {
			assertThat(configurationMetadata)
					.as("Spring Boot metadata should describe %s", property.key())
					.contains("\"name\": \"" + metadataNameFor(property) + "\"");
			assertThat(configurationMetadata).as("Locked Spring metadata should describe %s", property.key())
					.contains("\"name\": \"" + metadataNameFor(property).replace("simplejavamail.", "simplejavamail.locked.") + "\"");
		}
		record("adapter", "spring.metadata");
		record("rule", "spring.metadata-membership");
		record("case", "spring.generated-metadata");
	}

	private static String metadataNameFor(final Property property) {
		switch (property) {
			case JAVAXMAIL_DEBUG_OUTPUT:
				return "simplejavamail.javaxmail.debug-out";
			case CUSTOM_SSLFACTORY_CLASS:
				return "simplejavamail.custom.sslfactory.clazz";
			case DEFAULT_POOL_KEEP_ALIVE_TIME:
				return "simplejavamail.defaults.poolsize-more.keepalivetime";
			default:
				return property.key().replace('_', '-').replace(".*", "");
		}
	}

	@Test
	void legacyContentPermissionHasBooleanIdeMetadata() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		final int propertyStart = metadata.indexOf("\"name\": \"simplejavamail.smtp.legacycontentsupport\"");
		assertThat(propertyStart).isNotNegative();
		assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart))).contains("\"type\": \"java.lang.Boolean\"");
	}

	@Test
	void pipeliningPermissionHasBooleanMetadataForOrdinaryAndLockedConfiguration() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		for (String key : java.util.List.of("simplejavamail.smtp.pipelining", "simplejavamail.locked.smtp.pipelining")) {
			final int propertyStart = metadata.indexOf("\"name\": \"" + key + "\"");
			assertThat(propertyStart).isNotNegative();
			assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart))).contains("\"type\": \"java.lang.Boolean\"");
		}
	}

	@Test
	void recipientRejectionChoiceHasBooleanMetadataForOrdinaryAndLockedDefaults() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		for (String key : java.util.List.of("simplejavamail.defaults.sendtoacceptedrecipients", "simplejavamail.locked.defaults.sendtoacceptedrecipients")) {
			final int propertyStart = metadata.indexOf("\"name\": \"" + key + "\"");
			assertThat(propertyStart).isNotNegative();
			assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart))).contains("\"type\": \"java.lang.Boolean\"");
		}
	}

	@Test
	void connectionConflictPolicyHasEnumMetadataForOrdinaryAndLockedConfiguration() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		for (String key : java.util.List.of("simplejavamail.connection.conflictpolicy", "simplejavamail.locked.connection.conflictpolicy")) {
			final int propertyStart = metadata.indexOf("\"name\": \"" + key + "\"");
			assertThat(propertyStart).isNotNegative();
			assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart)))
					.contains("\"type\": \"org.simplejavamail.api.mailer.config.ConnectionConflictPolicy\"");
		}
	}

	@Test
	void importLimitsHaveWidthSpecificMetadataForOrdinaryAndLockedConfiguration() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		for (String prefix : java.util.List.of("simplejavamail.", "simplejavamail.locked.")) {
			for (String member : java.util.List.of("maximuminputbytes", "maximumpartcount", "maximumnestingdepth")) {
				final String name = prefix + "conversion.import." + member;
				final int propertyStart = metadata.indexOf("\"name\": \"" + name + "\"");
				assertThat(propertyStart).as(name).isNotNegative();
				final String type = member.equals("maximuminputbytes") ? "java.lang.Long" : "java.lang.Integer";
				assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart))).contains("\"type\": \"" + type + "\"");
			}
		}
	}

	@Test
	void smimeCacheCapacityHasIntegerMetadataForOrdinaryAndLockedRoot() throws IOException, URISyntaxException {
		final String metadata = readUtf8(new File(productionRoot(), CONFIGURATION_METADATA));
		for (String key : java.util.List.of("simplejavamail.smime.cache.capacity", "simplejavamail.locked.smime.cache.capacity")) {
			final int propertyStart = metadata.indexOf("\"name\": \"" + key + "\"");
			assertThat(propertyStart).as(key).isNotNegative();
			assertThat(metadata.substring(propertyStart, metadata.indexOf('}', propertyStart)))
					.contains("\"type\": \"java.lang.Integer\"", "\"defaultValue\": " + ConfigLoader.DEFAULT_SMIME_KEY_CACHE_CAPACITY);
		}
	}

	private static String readUtf8(final File file) throws IOException {
		return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
	}

	private static File productionRoot() throws URISyntaxException {
		final URL productionOutput = SimpleJavaMailSpringSupport.class.getProtectionDomain().getCodeSource().getLocation();
		final File productionRoot = new File(productionOutput.toURI());
		assertThat(productionRoot).isDirectory();
		return productionRoot;
	}
}
