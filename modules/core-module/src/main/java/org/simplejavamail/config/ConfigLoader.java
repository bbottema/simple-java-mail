package org.simplejavamail.config;

import static java.util.Objects.requireNonNull;
import static org.simplejavamail.internal.config.ConfigurationSnapshot.requireInternalConfig;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.internal.config.ConfigurationLocks;
import org.simplejavamail.internal.util.SimpleConversions;

import java.time.Duration;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.UUID;
import java.util.regex.Matcher;

import static org.simplejavamail.internal.config.ConfigurationPropertyNames.CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.EXTRA_PROPERTY_PATTERN;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.NAMED_MAILER_PROPERTY_PATTERN;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isNamedPinVariable;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.unresolvedNamedPin;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isPinDeclaration;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isRecognizedKey;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isRetiredSocksBridgeProperty;
import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isWildcardKey;
import static org.simplejavamail.internal.util.MiscUtil.valueNullOrEmpty;
import static org.simplejavamail.internal.util.StringUtil.escapeControlCharacters;

/**
 * Ordered, instance-based configuration resolver. Add sources from lowest to highest priority and call {@link #load()} to create a detached immutable
 * {@link SimpleJavaMailConfig}. Later non-blank values win, with the pinning exception described in {@link #load()}. The loader owns no process-wide configuration state and can be reused to produce independent
 * snapshots.
 * <p>
 * {@link #builder()} creates an empty loader. Use {@code SimpleJavaMail.fromDefaults()} when the conventional classpath, environment and system-property
 * recipe is wanted.
 * <p>
 * Null sources, property maps, file paths, resource names and classloaders are rejected before registration, leaving earlier sources intact. Source names
 * and property values are validated by {@link #load()}; files and optional classpath resources are opened only then.
 */
public final class ConfigLoader {

	/**
	 * By default, the optional file {@value} will be loaded from classpath to load initial defaults.
	 */
	public static final String DEFAULT_CONFIG_FILENAME = "simplejavamail.properties";

	/**
	 * Default number of completed S/MIME key configurations retained by each configured factory: {@value} selects unlimited reuse.
	 * Zero retains no completed entries; a positive value applies an entry-count capacity shared by that factory's Mailers and converters.
	 * Changing the choice requires a replacement configured factory. The value is not a byte or whole-heap limit.
	 *
	 * @see ConfigKeys#SMIME_KEY_CACHE_CAPACITY
	 */
	public static final int DEFAULT_SMIME_KEY_CACHE_CAPACITY = -1;

	private final List<ConfigSource> sources = new ArrayList<>();

	/**
	 * Textual property identities recognized by Simple Java Mail. Use {@link Property#key()} with dynamic input maps or
	 * {@link SimpleJavaMailConfig#asMap()} for explicit raw integration. Ordinary type-safe Java reads use {@link ConfigKeys}.
	 * Constants and their textual names retain their parser/property-file meaning; they do not carry a caller-selectable value type.
	 *
	 * @see <a href="https://www.simplejavamail.org">simplejavamail.org</a>
	 */
	public enum Property {
		JAVAXMAIL_DEBUG("simplejavamail.javaxmail.debug"),
		JAVAXMAIL_DEBUG_OUTPUT("simplejavamail.javaxmail.debug.out"),
		TRANSPORT_STRATEGY("simplejavamail.transportstrategy"),
		CONNECTION_CONFLICT_POLICY("simplejavamail.connection.conflictpolicy"),
		IMPORT_MAXIMUM_INPUT_BYTES("simplejavamail.conversion.import.maximuminputbytes"),
		IMPORT_MAXIMUM_PART_COUNT("simplejavamail.conversion.import.maximumpartcount"),
		IMPORT_MAXIMUM_NESTING_DEPTH("simplejavamail.conversion.import.maximumnestingdepth"),
		SMTP_HOST("simplejavamail.smtp.host"),
		SMTP_PORT("simplejavamail.smtp.port"),
		SMTP_USERNAME("simplejavamail.smtp.username"),
		SMTP_PASSWORD("simplejavamail.smtp.password"),
		SMTP_CLIENT_HOSTNAME("simplejavamail.smtp.clienthostname"),
		SMTP_LEGACY_CONTENT_SUPPORT("simplejavamail.smtp.legacycontentsupport"),
		SMTP_TLS_PUBLIC_KEY_PINS("simplejavamail.smtp.tls.publickeypins"),
		TELEMETRY_ENABLED("simplejavamail.telemetry.enabled"),
		TELEMETRY_SMTP_ENDPOINT_ATTRIBUTES("simplejavamail.telemetry.smtp.endpointattributes"),
		SMTP_RATE_LIMIT_GROUP("simplejavamail.smtp.ratelimit.group"),
		SMTP_MESSAGE_RATE_LIMIT("simplejavamail.smtp.ratelimit.messages.limit"),
		SMTP_MESSAGE_RATE_PERIOD("simplejavamail.smtp.ratelimit.messages.period"),
		SMTP_RECIPIENT_RATE_LIMIT("simplejavamail.smtp.ratelimit.recipients.limit"),
		SMTP_RECIPIENT_RATE_PERIOD("simplejavamail.smtp.ratelimit.recipients.period"),
		SMTP_RATE_LIMIT_ALLOW_BURSTS("simplejavamail.smtp.ratelimit.allowbursts"),
		SMTP_RETRY_ATTEMPTS("simplejavamail.smtp.retry.attempts"),
		SMTP_RETRY_DELAY("simplejavamail.smtp.retry.delay"),
		SMTP_RETRY_BACKOFF_MULTIPLIER("simplejavamail.smtp.retry.backoffmultiplier"),
		SMTP_RETRY_MAXIMUM_DELAY("simplejavamail.smtp.retry.maximumdelay"),
		SMTP_RETRY_JITTER("simplejavamail.smtp.retry.jitter"),
		DEFAULT_MAIL_SEND_RETRY_WAITING_CAPACITY("simplejavamail.defaults.mailsend.retry.waitingcapacity"),
		DEFAULT_MAIL_SEND_RETRY_MAXIMUM_MESSAGE_SIZE("simplejavamail.defaults.mailsend.retry.maximummessagesize"),
		DEFAULT_MAIL_SEND_RETRY_MEMORY_LIMIT("simplejavamail.defaults.mailsend.retry.memorylimit"),
		FAILOVER_MAILER("simplejavamail.failover.mailer"),
		FAILOVER_PRIMARY_CONNECTION_ATTEMPTS("simplejavamail.failover.primary.connectionattempts"),
		FAILOVER_PRIMARY_RETRY_DELAY("simplejavamail.failover.primary.retrydelay"),
		FAILOVER_PRIMARY_RECHECK_INTERVAL("simplejavamail.failover.primary.recheckinterval"),
		FAILOVER_PRIMARY_BACKOFF_MULTIPLIER("simplejavamail.failover.primary.backoffmultiplier"),
		FAILOVER_PRIMARY_MAXIMUM_RECHECK_INTERVAL("simplejavamail.failover.primary.maximumrecheckinterval"),
		FAILOVER_ON_AUTHENTICATION_FAILURE("simplejavamail.failover.onauthenticationfailure"),
		FAILOVER_ON_CERTIFICATE_VERIFICATION_FAILURE("simplejavamail.failover.oncertificateverificationfailure"),
		NAMED_MAILERS("simplejavamail.mailers.*"),
		SMTP_LOCAL_ADDRESS("simplejavamail.smtp.localaddress"),
		SMTP_LOCAL_PORT("simplejavamail.smtp.localport"),
		DISABLE_ALL_CLIENTVALIDATION("simplejavamail.disable.all.clientvalidation"),
		CUSTOM_SSLFACTORY_CLASS("simplejavamail.custom.sslfactory.class"),
		PROXY_HOST("simplejavamail.proxy.host"),
		PROXY_PORT("simplejavamail.proxy.port"),
		PROXY_USERNAME("simplejavamail.proxy.username"),
		PROXY_PASSWORD("simplejavamail.proxy.password"),
		DEFAULT_SUBJECT("simplejavamail.defaults.subject"),
		DEFAULT_CONTENT_TRANSFER_ENCODING("simplejavamail.defaults.content.transfer.encoding"),
		DEFAULT_PLAIN_TEXT_CONTENT_TRANSFER_ENCODING("simplejavamail.defaults.body.text.content.transfer.encoding"),
		DEFAULT_HTML_TEXT_CONTENT_TRANSFER_ENCODING("simplejavamail.defaults.body.html.content.transfer.encoding"),
		DEFAULT_CALENDAR_TEXT_CONTENT_TRANSFER_ENCODING("simplejavamail.defaults.body.calendar.content.transfer.encoding"),
		DEFAULT_FROM_NAME("simplejavamail.defaults.from.name"),
		DEFAULT_FROM_ADDRESS("simplejavamail.defaults.from.address"),
		DEFAULT_REPLYTO_NAME("simplejavamail.defaults.replyto.name"),
		DEFAULT_REPLYTO_ADDRESS("simplejavamail.defaults.replyto.address"),
		DEFAULT_BOUNCETO_NAME("simplejavamail.defaults.bounceto.name"),
		DEFAULT_BOUNCETO_ADDRESS("simplejavamail.defaults.bounceto.address"),
		DEFAULT_DELIVERY_STATUS_NOTIFICATION_NOTIFY("simplejavamail.defaults.delivery.status.notification.notify"),
		DEFAULT_DELIVERY_STATUS_NOTIFICATION_RETURN_OPTION("simplejavamail.defaults.delivery.status.notification.return.option"),
		DEFAULT_REQUIRE_TLS("simplejavamail.defaults.requiretls"),
		DEFAULT_SEND_TO_ACCEPTED_RECIPIENTS("simplejavamail.defaults.sendtoacceptedrecipients"),
		DEFAULT_TO_NAME("simplejavamail.defaults.to.name"),
		DEFAULT_TO_ADDRESS("simplejavamail.defaults.to.address"),
		DEFAULT_CC_NAME("simplejavamail.defaults.cc.name"),
		DEFAULT_CC_ADDRESS("simplejavamail.defaults.cc.address"),
		DEFAULT_BCC_NAME("simplejavamail.defaults.bcc.name"),
		DEFAULT_BCC_ADDRESS("simplejavamail.defaults.bcc.address"),
		DEFAULT_POOL_SIZE("simplejavamail.defaults.poolsize"),
		DEFAULT_ASYNC_QUEUE_CAPACITY("simplejavamail.defaults.async.queue.capacity"),
		DEFAULT_MAIL_SEND_TIMEOUT("simplejavamail.defaults.mailsend.timeout"),
		DEFAULT_ASYNC_QUEUE_OVERFLOW_POLICY("simplejavamail.defaults.async.queue.overflowpolicy"),
		DEFAULT_ASYNC_QUEUE_WAIT_TIMEOUT_MILLIS("simplejavamail.defaults.async.queue.waittimeoutmillis"),
		DEFAULT_CONNECTIONPOOL_CLUSTER_KEY("simplejavamail.defaults.connectionpool.clusterkey.uuid"),
		DEFAULT_CONNECTIONPOOL_CORE_SIZE("simplejavamail.defaults.connectionpool.coresize"),
		DEFAULT_CONNECTIONPOOL_MAX_SIZE("simplejavamail.defaults.connectionpool.maxsize"),
		DEFAULT_CONNECTIONPOOL_CLAIMTIMEOUT_MILLIS("simplejavamail.defaults.connectionpool.claimtimeout.millis"),
		DEFAULT_CONNECTIONPOOL_EXPIREAFTER_MILLIS("simplejavamail.defaults.connectionpool.expireafter.millis"),
		DEFAULT_CONNECTIONPOOL_EXPIREAFTERCREATION_MILLIS("simplejavamail.defaults.connectionpool.expireaftercreation.millis"),
		DEFAULT_CONNECTIONPOOL_LOADBALANCING_STRATEGY("simplejavamail.defaults.connectionpool.loadbalancing.strategy"),
		DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS("simplejavamail.defaults.connectionpool.clusters.*"),
		DEFAULT_POOL_KEEP_ALIVE_TIME("simplejavamail.defaults.poolsize.keepalivetime"),
		DEFAULT_SESSION_TIMEOUT_MILLIS("simplejavamail.defaults.sessiontimeoutmillis"),
		DEFAULT_CONNECT_TIMEOUT_MILLIS("simplejavamail.defaults.connecttimeoutmillis"),
		DEFAULT_READ_TIMEOUT_MILLIS("simplejavamail.defaults.readtimeoutmillis"),
		DEFAULT_WRITE_TIMEOUT_MILLIS("simplejavamail.defaults.writetimeoutmillis"),
		DEFAULT_TRUST_ALL_HOSTS("simplejavamail.defaults.trustallhosts"),
		DEFAULT_TRUSTED_HOSTS("simplejavamail.defaults.trustedhosts"),
		DEFAULT_VERIFY_SERVER_IDENTITY("simplejavamail.defaults.verifyserveridentity"),
		TRANSPORT_MODE_LOGGING_ONLY("simplejavamail.transport.mode.logging.only"),
		OPPORTUNISTIC_TLS("simplejavamail.opportunistic.tls"),
		/** Factory-root S/MIME key-cache entry capacity; see {@link ConfigLoader#DEFAULT_SMIME_KEY_CACHE_CAPACITY}. */
		SMIME_KEY_CACHE_CAPACITY("simplejavamail.smime.cache.capacity"),
		SMIME_SIGNING_KEYSTORE("simplejavamail.smime.signing.keystore"),
		SMIME_SIGNING_KEYSTORE_PASSWORD("simplejavamail.smime.signing.keystore_password"),
		SMIME_SIGNING_KEY_ALIAS("simplejavamail.smime.signing.key_alias"),
		SMIME_SIGNING_KEY_PASSWORD("simplejavamail.smime.signing.key_password"),
		SMIME_SIGNING_ALGORITHM("simplejavamail.smime.signing.algorithm"),
		SMIME_ENCRYPTION_KEY_ENCAPSULATION_ALGORITHM("simplejavamail.smime.encryption.key_encapsulation_algorithm"),
		SMIME_ENCRYPTION_CIPHER("simplejavamail.smime.encryption.cipher"),
		DKIM_PRIVATE_KEY_FILE_OR_DATA("simplejavamail.dkim.signing.private_key_file_or_data"),
		DKIM_SELECTOR("simplejavamail.dkim.signing.selector"),
		DKIM_SIGNING_DOMAIN("simplejavamail.dkim.signing.signing_domain"),
		DKIM_SIGNING_USE_LENGTH_PARAM("simplejavamail.dkim.signing.use_length_param"),
		DKIM_EXCLUDED_HEADERS_FROM_DEFAULT_SIGNING_LIST("simplejavamail.dkim.signing.excluded_headers_from_default_signing_list"),
		DKIM_SIGNING_HEADER_CANONICALIZATION("simplejavamail.dkim.signing.header_canonicalization"),
		DKIM_SIGNING_BODY_CANONICALIZATION("simplejavamail.dkim.signing.body_canonicalization"),
		DKIM_SIGNING_ALGORITHM("simplejavamail.dkim.signing.algorithm"),
		SMIME_ENCRYPTION_CERTIFICATE("simplejavamail.smime.encryption.certificate"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_ENABLE_DIR("simplejavamail.embeddedimages.dynamicresolution.enable.dir"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_ENABLE_CLASSPATH("simplejavamail.embeddedimages.dynamicresolution.enable.classpath"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_ENABLE_URL("simplejavamail.embeddedimages.dynamicresolution.enable.url"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_BASE_DIR("simplejavamail.embeddedimages.dynamicresolution.base.dir"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_BASE_CLASSPATH("simplejavamail.embeddedimages.dynamicresolution.base.classpath"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_BASE_URL("simplejavamail.embeddedimages.dynamicresolution.base.url"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_OUTSIDE_BASE_DIR("simplejavamail.embeddedimages.dynamicresolution.outside.base.dir"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_OUTSIDE_BASE_URL("simplejavamail.embeddedimages.dynamicresolution.outside.base.url"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_OUTSIDE_BASE_CLASSPATH("simplejavamail.embeddedimages.dynamicresolution.outside.base.classpath"),
		EMBEDDEDIMAGES_DYNAMICRESOLUTION_MUSTBESUCCESFUL("simplejavamail.embeddedimages.dynamicresolution.mustbesuccesful"),
		EXTRA_PROPERTIES("simplejavamail.extraproperties.*");

		private final String key;

		Property(final String key) {
			this.key = key;
		}

		public String key() {
			return key;
		}
	}

	private ConfigLoader() {
	}

	/**
	 * Starts an independent ordered configuration loader. Every call returns a new loader and owns no process-wide Simple Java Mail configuration state.
	 */
	public static ConfigLoader builder() {
		return new ConfigLoader();
	}

	/**
	 * Adds a custom source at the current priority. Each {@link #load()} reads every source once and resolves which settings take precedence.
	 */
	public ConfigLoader withSource(final @NotNull ConfigSource source) {
		sources.add(requireNonNull(source, "source"));
		return this;
	}

	/**
	 * Adds strict caller properties using the diagnostic name {@code properties}.
	 */
	public ConfigLoader withProperties(final @NotNull Properties properties) {
		return withProperties("properties", properties);
	}

	/**
	 * Adds caller properties, including their inherited string defaults. Direct entries take precedence over inherited defaults, and unknown property
	 * names are rejected. The source is sampled during each {@link #load()} and the resulting snapshot is detached from it.
	 */
	public ConfigLoader withProperties(final @NotNull String sourceName, final @NotNull Properties properties) {
		return withSource(mapSource(sourceName, properties, true));
	}

	/**
	 * Adds a strict caller map using the diagnostic name {@code map}.
	 */
	public ConfigLoader withMap(final @NotNull Map<String, ?> properties) {
		return withMap("map", properties);
	}

	/**
	 * Adds a strict caller map. The source is sampled during each {@link #load()} and the resulting snapshot is detached from it.
	 */
	public ConfigLoader withMap(final @NotNull String sourceName, final @NotNull Map<String, ?> properties) {
		return withSource(mapSource(sourceName, properties, true));
	}

	/**
	 * Consumes and closes a caller stream immediately, then adds the loaded values as a strict source named {@code input stream}.
	 */
	public ConfigLoader withInputStream(final @NotNull InputStream inputStream) {
		return withInputStream("input stream", inputStream);
	}

	/**
	 * Consumes and closes a caller stream immediately and adds its loaded values as a strict named source.
	 */
	public ConfigLoader withInputStream(final @NotNull String sourceName, final @NotNull InputStream inputStream) {
		final Properties properties = readAndClose(inputStream, sourceName);
		return withProperties(sourceName, properties);
	}

	/**
	 * Adds a required properties file at the current priority. The file is sampled on every {@link #load()} and is identified by its path in diagnostics.
	 *
	 * @param propertiesFile Path to the properties file.
	 * @return This loader.
	 */
	public ConfigLoader withPropertiesFile(final @NotNull Path propertiesFile) {
		return withPropertiesFile("file:" + propertiesFile, propertiesFile);
	}

	/**
	 * Adds a required properties file at the current priority under the supplied diagnostic name. The file is opened, read and closed on every
	 * {@link #load()}.
	 *
	 * @param sourceName Name shown for values from this source in configuration diagnostics.
	 * @param propertiesFile Path to the properties file.
	 * @return This loader.
	 */
	public ConfigLoader withPropertiesFile(final @NotNull String sourceName, final @NotNull Path propertiesFile) {
		requireNonNull(propertiesFile, "propertiesFile");
		return withSource(new ConfigSource() {
			@Override
			public String getName() {
				return sourceName;
			}

			@Override
			public Map<String, ?> getProperties() {
				return toMap(readPropertiesFile(propertiesFile, getName()));
			}
		});
	}

	/**
	 * Adds an optional classpath resource using the same ClassLoader as {@link ConfigLoader}. A missing resource contributes no values.
	 */
	public ConfigLoader withClasspathResource(final @NotNull String resourceName) {
		return withClasspathResource(resourceName, ConfigLoader.class.getClassLoader());
	}

	/**
	 * Adds an optional classpath resource from the given ClassLoader. A missing resource contributes no values.
	 */
	public ConfigLoader withClasspathResource(final @NotNull String resourceName, final @NotNull ClassLoader classLoader) {
		requireNonNull(resourceName, "resourceName");
		requireNonNull(classLoader, "classLoader");
		return withSource(new ConfigSource() {
			@Override
			public String getName() {
				return "classpath:" + resourceName;
			}

			@Override
			public Map<String, ?> getProperties() {
				final InputStream inputStream = classLoader.getResourceAsStream(resourceName);
				return inputStream == null ? Collections.<String, Object>emptyMap() : toMap(readAndClose(inputStream, getName()));
			}
		});
	}

	/**
	 * Adds the current process environment. Use uppercase underscores for fixed settings. Keep the exact dotted
	 * spelling for named Mailers. An uppercase variable alone cannot identify a named pin list reliably
	 * and will stop configuration loading. For example, use {@code simplejavamail.mailers.east.smtp.tls.publickeypins}.
	 */
	public ConfigLoader withEnvironmentVariables() {
		return withEnvironmentVariables(System.getenv());
	}

	ConfigLoader withEnvironmentVariables(final Map<String, String> environment) {
		requireNonNull(environment, "environment");
		return withSource(new ConfigSource() {
			@Override
			public String getName() {
				return "environment variables";
			}

			@Override
			public Map<String, ?> getProperties() {
				final Map<String, Object> normalized = new LinkedHashMap<>();
				for (Property property : Property.values()) {
					if (property == Property.EXTRA_PROPERTIES || property == Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS || property == Property.NAMED_MAILERS) {
						continue;
					}
					final String value = environment.get(property.key().replace('.', '_').toUpperCase(Locale.ROOT));
					if (value != null) {
						normalized.put(property.key(), value);
					}
					final String lockedKey = ConfigurationLocks.lockedName(property.key());
					final String lockedValue = environment.get(lockedKey.replace('.', '_').toUpperCase(Locale.ROOT));
					if (lockedValue != null) {
						normalized.put(lockedKey, lockedValue);
					}
				}
				for (Map.Entry<String, String> entry : environment.entrySet()) {
					final String key = entry.getKey();
					if (isWildcardKey(ConfigurationLocks.ordinaryName(key)) || isRetiredSocksBridgeProperty(key) || isNamedPinVariable(key)) {
						normalized.put(entry.getKey(), entry.getValue());
					}
				}
				return normalized;
			}

			@Override
			public boolean isStrict() {
				return false;
			}
		});
	}

	/**
	 * Adds the current JVM system properties using their canonical dotted names.
	 */
	public ConfigLoader withSystemProperties() {
		return withSystemProperties(System.getProperties());
	}

	ConfigLoader withSystemProperties(final Properties systemProperties) {
		return withSource(mapSource("system properties", systemProperties, false));
	}

	/**
	 * Adds an existing immutable snapshot as a lower or higher-priority source according to its position in this loader.
	 */
	public ConfigLoader withConfig(final @NotNull SimpleJavaMailConfig config) {
		return withMap("existing SimpleJavaMailConfig", requireInternalConfig(config).asSourceMap());
	}

	/**
	 * Resolves the registered sources into a new detached immutable snapshot. Later non-blank values win within each namespace and only winning values
	 * are parsed. A {@code simplejavamail.locked.<tail>} declaration supplies the effective value of {@code simplejavamail.<tail>} regardless of ordinary
	 * source priority. Its restriction survives snapshot copying and later builder customization.
	 * <p>
	 * A blank SMTP public key pin list can indicate a missing deployment setting. The loader keeps it in the
	 * usual precedence order and rejects it if it wins, including for named Mailers and locks. Other blank
	 * values leave earlier choices in place.
	 * <p>
	 * Distinct pool-cluster aliases must resolve to different UUIDs. Keep all settings for one cluster under a single named or direct UUID alias;
	 * repeated leaves for that alias retain ordinary source ordering and lock handling.
	 *
	 * @throws IllegalArgumentException If distinct pool-cluster aliases resolve to the same UUID.
	 */
	public SimpleJavaMailConfig load() {
		final Map<String, RawValue> winners = new LinkedHashMap<>();
		long sourceOrder = 0;
		for (ConfigSource source : sources) {
			final String sourceName = requireSourceName(source.getName());
			final Map<String, ?> sourceProperties = source.getProperties();
			if (sourceProperties == null) {
				throw new IllegalArgumentException("ConfigSource " + sourceName + " returned null properties");
			}
			for (Map.Entry<String, ?> entry : new LinkedHashMap<>(sourceProperties).entrySet()) {
				final String key = entry.getKey();
				if (isNamedPinVariable(key)) {
					throw unresolvedNamedPin(key, requireSourceName(source.getPropertySourceName(key)));
				}
				if (isRetiredSocksBridgeProperty(key)) {
					throw new IllegalArgumentException("The authenticated SOCKS bridge has been removed. Remove property "
							+ escapeControlCharacters(key) + " from source " + escapeControlCharacters(requireSourceName(source.getPropertySourceName(key)))
							+ "; authenticated SOCKS connects directly to the remote proxy and no longer uses a local bridge port.");
				}
				if (!isRecognizedKey(key)) {
					if (source.isStrict()) {
						throw new IllegalStateException("Unknown Simple Java Mail property " + escapeControlCharacters(key)
								+ " from source " + escapeControlCharacters(sourceName) + ". Check the property name. "
								+ (ConfigurationLocks.isLockedName(key) ? "A locked key uses simplejavamail.locked.<existing-property-tail> "
										+ "to fix that setting for this factory's Mailers." : ""));
					}
					continue;
				}
				if (!isBlankValue(entry.getValue()) || isPinDeclaration(key)) {
					final String propertySourceName = requireSourceName(source.getPropertySourceName(key));
					winners.put(key, new RawValue(entry.getValue(), sourceName, propertySourceName, sourceOrder,
							ConfigurationLocks.isLockedName(key)));
				}
			}
			sourceOrder++;
		}
		return resolve(winners);
	}

	private static SimpleJavaMailConfig resolve(final Map<String, RawValue> winners) {
		return resolve(winners, "simplejavamail.");
	}

	private static SimpleJavaMailConfig resolve(final Map<String, RawValue> winners, final String configurationPropertyPrefix) {
		final Map<String, RawValue> effective = new LinkedHashMap<>();
		winners.forEach((key, value) -> {
			if (!value.locked && !isNamedMailerProperty(key)) {
				effective.put(key, value);
			}
		});
		winners.forEach((key, value) -> {
			if (value.locked && !isNamedMailerProperty(key)) {
				effective.put(ConfigurationLocks.ordinaryName(key), value);
			}
		});
		final Map<Property, Object> resolved = new EnumMap<>(Property.class);
		final Map<Property, String> origins = new EnumMap<>(Property.class);
		final Map<String, Object> resolvedSourceProperties = new LinkedHashMap<>();
		final List<ConfigPropertyDiagnostic> diagnostics = new ArrayList<>();

		resolveSingleValueProperties(effective, configurationPropertyPrefix, resolved, origins, resolvedSourceProperties, diagnostics);
		resolveWildcardProperties(effective, resolved, origins, resolvedSourceProperties, diagnostics);
		final Map<String, Object> lockedValues = new LinkedHashMap<>();
		final Map<String, String> lockedSources = new LinkedHashMap<>();
		effective.forEach((key, value) -> {
			if (value.locked) {
				final Object parsed = resolvedSourceProperties.remove(key);
				lockedValues.put(key, parsed);
				lockedSources.put(key, value.propertySourceName);
				resolvedSourceProperties.put(ConfigurationLocks.lockedName(key), parsed);
			}
		});

		resolveNamedMailerConfigurations(winners, resolved, resolvedSourceProperties, diagnostics, lockedValues, lockedSources);
		return new LoadedSimpleJavaMailConfig(resolved, origins, resolvedSourceProperties, new ConfigDiagnostics(diagnostics),
				new ConfigurationLocks(lockedValues, lockedSources, configurationPropertyPrefix));
	}

	/** Named definitions reuse the ordinary parser independently; the root never supplies missing values to a named Mailer. */
	private static void resolveNamedMailerConfigurations(final Map<String, RawValue> winners, final Map<Property, Object> resolved,
			final Map<String, Object> sourceProperties, final List<ConfigPropertyDiagnostic> diagnostics,
			final Map<String, Object> lockedValues, final Map<String, String> lockedSources) {
		final Map<String, Map<String, RawValue>> namedMailerProperties = collectNamedMailerProperties(winners);
		final Map<String, SimpleJavaMailConfig> namedMailerConfigurations = new LinkedHashMap<>();
		namedMailerProperties.forEach((mailerName, properties) -> {
			final SimpleJavaMailConfig namedMailerConfiguration = resolve(properties, "simplejavamail.mailers." + mailerName + ".");
			namedMailerConfigurations.put(mailerName, namedMailerConfiguration);
			copyNamedMailerSourceProperties(mailerName, namedMailerConfiguration, winners, sourceProperties, lockedValues, lockedSources);
			copyNamedMailerDiagnostics(mailerName, namedMailerConfiguration, diagnostics);
		});
		if (!namedMailerConfigurations.isEmpty()) {
			resolved.put(Property.NAMED_MAILERS, Collections.unmodifiableMap(namedMailerConfigurations));
		}
	}

	private static Map<String, Map<String, RawValue>> collectNamedMailerProperties(final Map<String, RawValue> winners) {
		final Map<String, Map<String, RawValue>> namedMailerProperties = new LinkedHashMap<>();
		winners.forEach((key, value) -> {
			final Matcher matcher = NAMED_MAILER_PROPERTY_PATTERN.matcher(ConfigurationLocks.ordinaryName(key));
			if (matcher.matches()) {
				final String ordinaryChildKey = "simplejavamail." + matcher.group("tail");
				if (ordinaryChildKey.equals(Property.SMIME_KEY_CACHE_CAPACITY.key())) {
					throw new IllegalArgumentException("Configure " + Property.SMIME_KEY_CACHE_CAPACITY.key()
							+ " on the factory root or use a separate configured factory; named Mailer '"
							+ matcher.group("name") + "' cannot replace its creating factory's S/MIME cache capacity.");
				}
				namedMailerProperties.computeIfAbsent(matcher.group("name"), unused -> new LinkedHashMap<>())
						.put(value.locked ? ConfigurationLocks.lockedName(ordinaryChildKey) : ordinaryChildKey, value);
			}
		});
		return namedMailerProperties;
	}

	private static void copyNamedMailerSourceProperties(final String mailerName, final SimpleJavaMailConfig namedMailerConfiguration,
			final Map<String, RawValue> winners,
			final Map<String, Object> sourceProperties, final Map<String, Object> lockedValues, final Map<String, String> lockedSources) {
		requireInternalConfig(namedMailerConfiguration).asSourceMap().forEach((key, value) -> {
			final String fullKey = qualifyNamedMailerProperty(mailerName, key);
			sourceProperties.put(fullKey, value);
			if (ConfigurationLocks.isLockedName(key)) {
				final String ordinary = ConfigurationLocks.ordinaryName(fullKey);
				lockedValues.put(ordinary, value);
				lockedSources.put(ordinary, winners.get(fullKey).propertySourceName);
			}
		});
	}

	private static void copyNamedMailerDiagnostics(final String mailerName, final SimpleJavaMailConfig namedMailerConfiguration,
			final List<ConfigPropertyDiagnostic> diagnostics) {
		for (ConfigDiagnosticGroup group : namedMailerConfiguration.getDiagnostics().getGroups()) {
			for (ConfigPropertyDiagnostic entry : namedMailerConfiguration.getDiagnostics().getProperties(group)) {
				diagnostics.add(new ConfigPropertyDiagnostic(group, qualifyNamedMailerProperty(mailerName, entry.getPropertyName()),
						entry.getDisplayValue(), entry.getSourceName(), entry.isRedacted()));
			}
		}
	}

	private static String qualifyNamedMailerProperty(final String mailerName, final String propertyName) {
		final String ordinary = ConfigurationLocks.ordinaryName(propertyName);
		final String qualified = "simplejavamail.mailers." + mailerName + "." + ordinary.substring("simplejavamail.".length());
		return ConfigurationLocks.isLockedName(propertyName) ? ConfigurationLocks.lockedName(qualified) : qualified;
	}

	private static boolean isNamedMailerProperty(final String propertyName) {
		return NAMED_MAILER_PROPERTY_PATTERN.matcher(ConfigurationLocks.ordinaryName(propertyName)).matches();
	}

	private static void resolveSingleValueProperties(final Map<String, RawValue> winners, final String configurationPropertyPrefix,
			final Map<Property, Object> resolved,
			final Map<Property, String> origins,
			final Map<String, Object> resolvedSourceProperties,
			final List<ConfigPropertyDiagnostic> diagnostics) {
		for (Property property : Property.values()) {
			if (property == Property.EXTRA_PROPERTIES || property == Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS || property == Property.NAMED_MAILERS) {
				continue;
			}
			final RawValue winner = winners.get(property.key());
			if (winner != null) {
				// Errors need the deployment name now. Successful diagnostics are qualified once when collected below.
				final String fullKey = configurationPropertyPrefix + property.key().substring("simplejavamail.".length());
				final Object parsedValue = PropertySchema.parse(property, winner.value, winner.displayName(fullKey), winner.propertySourceName);
				resolved.put(property, parsedValue);
				origins.put(property, winner.propertySourceName);
				resolvedSourceProperties.put(property.key(), parsedValue);
				diagnostics.add(PropertySchema.diagnostic(property, winner.displayName(property.key()), parsedValue, winner.propertySourceName));
			}
		}
	}

	private static void resolveWildcardProperties(final Map<String, RawValue> winners,
			final Map<Property, Object> resolved,
			final Map<Property, String> origins,
			final Map<String, Object> resolvedSourceProperties,
			final List<ConfigPropertyDiagnostic> diagnostics) {
		final Map<String, String> extraProperties = new LinkedHashMap<>();
		RawValue latestExtra = null;
		final Map<String, Object> clusterProperties = new LinkedHashMap<>();
		RawValue latestCluster = null;
		for (Map.Entry<String, RawValue> entry : winners.entrySet()) {
			final Matcher extraPropertyMatcher = EXTRA_PROPERTY_PATTERN.matcher(entry.getKey());
			if (extraPropertyMatcher.matches()) {
				if (!(entry.getValue().value instanceof String)) {
					throw invalidWildcardValue(entry.getKey(), entry.getValue(), "text");
				}
				extraProperties.put(extraPropertyMatcher.group("actualProperty"), (String) entry.getValue().value);
				diagnostics.add(PropertySchema.diagnostic(
						Property.EXTRA_PROPERTIES,
						entry.getValue().displayName(entry.getKey()),
						entry.getValue().value,
						entry.getValue().propertySourceName));
				resolvedSourceProperties.put(entry.getKey(), entry.getValue().value);
				latestExtra = later(latestExtra, entry.getValue());
			} else if (CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN.matcher(entry.getKey()).matches()) {
				final String propertyDescription = escapeControlCharacters(entry.getValue().displayName(entry.getKey()))
						+ " from source " + escapeControlCharacters(entry.getValue().propertySourceName);
				final Object parsedValue = parseConnectionPoolClusterProperty(entry.getKey(), entry.getValue().value, propertyDescription);
				clusterProperties.put(entry.getKey(), parsedValue);
				resolvedSourceProperties.put(entry.getKey(), parsedValue);
				diagnostics.add(PropertySchema.diagnostic(
						Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS,
						entry.getValue().displayName(entry.getKey()),
						parsedValue,
						entry.getValue().propertySourceName));
				latestCluster = later(latestCluster, entry.getValue());
			}
		}

		if (!extraProperties.isEmpty()) {
			resolved.put(Property.EXTRA_PROPERTIES, extraProperties);
			origins.put(Property.EXTRA_PROPERTIES, latestExtra.configSourceName);
		}
		if (!clusterProperties.isEmpty()) {
			resolved.put(Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS, parseConnectionPoolClusterProperties(clusterProperties));
			origins.put(Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS, latestCluster.configSourceName);
		}
	}

	private static RawValue later(@Nullable final RawValue first, final RawValue second) {
		return first == null || second.sourceOrder >= first.sourceOrder ? second : first;
	}

	private static IllegalArgumentException invalidWildcardValue(final String key, final RawValue rawValue, final String expectedType) {
		return new IllegalArgumentException("Invalid value for " + escapeControlCharacters(rawValue.displayName(key))
				+ " from source " + escapeControlCharacters(rawValue.propertySourceName) + "; expected " + expectedType
				+ ". Correct this value in its configuration source.");
	}

	private static ConfigSource mapSource(final String sourceName, final Map<?, ?> properties, final boolean strict) {
		requireNonNull(properties, "properties");
		return new ConfigSource() {
			@Override
			public String getName() {
				return sourceName;
			}

			@Override
			public Map<String, ?> getProperties() {
				final Map<String, Object> copy = new LinkedHashMap<>();
				if (properties instanceof Properties) {
					final Properties inherited = (Properties) properties;
					// Map entries omit Properties' defaults chain; capture it first, then retain direct entries and their original types below.
					inherited.stringPropertyNames().forEach(key -> copy.put(key, inherited.getProperty(key)));
				}
				for (Map.Entry<?, ?> entry : properties.entrySet()) {
					if (entry.getKey() instanceof String) {
						copy.put((String) entry.getKey(), entry.getValue());
					} else if (strict) {
						throw new IllegalStateException("Simple Java Mail property keys must be text in source " + sourceName);
					}
				}
				return copy;
			}

			@Override
			public boolean isStrict() {
				return strict;
			}
		};
	}

	private static Properties readAndClose(final InputStream inputStream, final String sourceName) {
		if (inputStream == null) {
			throw new IllegalArgumentException("InputStream was null for source " + sourceName);
		}
		final Properties properties = new Properties();
		try (InputStream stream = inputStream) {
			properties.load(stream);
			return properties;
		} catch (IOException e) {
			throw new IllegalStateException("Error reading configuration from source " + sourceName, e);
		}
	}

	private static Map<String, Object> toMap(final Properties properties) {
		final Map<String, Object> result = new LinkedHashMap<>();
		for (Map.Entry<Object, Object> entry : properties.entrySet()) {
			result.put(String.valueOf(entry.getKey()), entry.getValue());
		}
		return result;
	}

	private static String requireSourceName(final String sourceName) {
		if (sourceName == null || sourceName.trim().isEmpty()) {
			throw new IllegalArgumentException("ConfigSource name was blank");
		}
		return sourceName;
	}

	private static boolean isBlankValue(@Nullable final Object value) {
		return value == null || value instanceof String && ((String) value).trim().isEmpty();
	}

	private static final class RawValue {
		private final Object value;
		private final String configSourceName;
		private final String propertySourceName;
		private final long sourceOrder;
		private final boolean locked;

		private RawValue(final Object value, final String configSourceName, final String propertySourceName, final long sourceOrder, final boolean locked) {
			this.value = value;
			this.configSourceName = configSourceName;
			this.propertySourceName = propertySourceName;
			this.sourceOrder = sourceOrder;
			this.locked = locked;
		}

		private String displayName(final String ordinaryName) {
			return locked ? ConfigurationLocks.lockedName(ordinaryName) : ordinaryName;
		}
	}

	private static Map<UUID, ConnectionPoolClusterConfig> parseConnectionPoolClusterProperties(@NotNull final Map<String, Object> connectionPoolClusterProperties) {
		final Map<String, ConnectionPoolClusterConfig.ConnectionPoolClusterConfigBuilder> buildersByAlias = new TreeMap<>();
		final Map<String, UUID> clusterKeysByAlias = new HashMap<>();

		for (Map.Entry<String, Object> propertyKey : connectionPoolClusterProperties.entrySet()) {
			final String propertyName = propertyKey.getKey();
			final Matcher matcher = CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN.matcher(propertyName);
			if (!matcher.matches()) {
				continue;
			}
			final String clusterAlias = matcher.group("clusterAlias");
			final String clusterProperty = matcher.group("clusterProperty");
			final Object propertyValue = propertyKey.getValue();
			final ConnectionPoolClusterConfig.ConnectionPoolClusterConfigBuilder builder = buildersByAlias.computeIfAbsent(clusterAlias, ignored -> ConnectionPoolClusterConfig.builder());

			switch (clusterProperty) {
				case "clusterkey.uuid":
					clusterKeysByAlias.put(clusterAlias, (UUID) propertyValue);
					break;
				case "coresize":
					builder.coreSize((Integer) propertyValue);
					break;
				case "maxsize":
					builder.maxSize((Integer) propertyValue);
					break;
				case "claimtimeout.millis":
					builder.claimTimeout(Duration.ofMillis((Integer) propertyValue));
					break;
				case "expireafter.millis":
					builder.expireAfter(Duration.ofMillis((Integer) propertyValue));
					break;
				case "expireaftercreation.millis":
					builder.expireAfterCreation(Duration.ofMillis((Integer) propertyValue));
					break;
				case "loadbalancing.strategy":
					builder.loadBalancingStrategy((LoadBalancingStrategy) propertyValue);
					break;
				default:
					throw new IllegalStateException("Unhandled connection pool cluster property " + clusterProperty);
			}
		}

		final Map<UUID, ConnectionPoolClusterConfig> connectionPoolClusterConfigs = new HashMap<>();
		final Map<UUID, String> aliasesByClusterKey = new HashMap<>();
		for (Map.Entry<String, ConnectionPoolClusterConfig.ConnectionPoolClusterConfigBuilder> configBuilder : buildersByAlias.entrySet()) {
			final String clusterAlias = configBuilder.getKey();
			final UUID clusterKey = clusterKeysByAlias.containsKey(clusterAlias)
					? clusterKeysByAlias.get(clusterAlias)
					: parseUuid("cluster alias " + clusterAlias, clusterAlias);
			final String previousAlias = aliasesByClusterKey.putIfAbsent(clusterKey, clusterAlias);
			if (previousAlias != null) {
				throw new IllegalArgumentException("Connection pool cluster aliases '" + escapeControlCharacters(previousAlias)
						+ "' and '" + escapeControlCharacters(clusterAlias) + "' resolve to the same cluster UUID " + clusterKey
						+ ". Use one alias per cluster UUID; keep its clusterkey.uuid and settings under that alias.");
			}
			connectionPoolClusterConfigs.put(clusterKey, configBuilder.getValue().build());
		}
		return connectionPoolClusterConfigs;
	}

	private static Properties readPropertiesFile(final Path propertiesFile, final String sourceName) {
		if (propertiesFile == null) {
			throw new IllegalArgumentException("Path was null for source " + sourceName);
		}
		try {
			return readAndClose(Files.newInputStream(propertiesFile), sourceName);
		} catch (IOException e) {
			throw new IllegalStateException("Error opening configuration source " + sourceName, e);
		}
	}

	private static Object parseConnectionPoolClusterProperty(@NotNull final String propertyName, @Nullable final Object propertyValue,
			final String propertyDescription) {
		final Matcher matcher = CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN.matcher(propertyName);
		if (!matcher.matches()) {
			throw new IllegalArgumentException("Unknown connection pool cluster property " + propertyDescription);
		}
		switch (matcher.group("clusterProperty")) {
			case "clusterkey.uuid":
				return parseUuid(propertyDescription, propertyValue);
			case "coresize":
			case "maxsize":
			case "claimtimeout.millis":
			case "expireafter.millis":
			case "expireaftercreation.millis":
				return parseInteger(propertyDescription, propertyValue);
			case "loadbalancing.strategy":
				return parseLoadBalancingStrategy(propertyDescription, propertyValue);
			default:
				throw new IllegalStateException("Unhandled connection pool cluster property " + propertyDescription
						+ ". This is a library error, not a configuration value you can fix; please report it.");
		}
	}

	private static UUID parseUuid(@NotNull final String propertyName, @Nullable final Object propertyValue) {
		try {
			return UUID.fromString(SimpleConversions.convertToString(propertyValue));
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("Connection pool cluster property " + propertyName + " should be a UUID", e);
		}
	}

	@Nullable
	private static Integer parseInteger(@NotNull final String propertyName, @Nullable final Object propertyValue) {
		if (valueNullOrEmpty(propertyValue)) {
			return null;
		} else if (propertyValue instanceof Integer) {
			return (Integer) propertyValue;
		}
		try {
			return Integer.valueOf(SimpleConversions.convertToString(propertyValue));
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Connection pool cluster property " + propertyName + " should be an integer", e);
		}
	}

	@Nullable
	private static LoadBalancingStrategy parseLoadBalancingStrategy(@NotNull final String propertyName, @Nullable final Object propertyValue) {
		if (valueNullOrEmpty(propertyValue)) {
			return null;
		} else if (propertyValue instanceof LoadBalancingStrategy) {
			return (LoadBalancingStrategy) propertyValue;
		}
		try {
			return LoadBalancingStrategy.valueOf(SimpleConversions.convertToString(propertyValue));
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Connection pool cluster property " + propertyName + " should be a LoadBalancingStrategy", e);
		}
	}

}
