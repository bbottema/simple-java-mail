package org.simplejavamail.springsupport;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.config.ConfigLoader.Property;
import org.simplejavamail.config.ConfigSource;
import org.simplejavamail.internal.config.ConfigurationLocks;
import org.simplejavamail.internal.config.ConfigurationPropertyNames;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static org.simplejavamail.internal.config.ConfigurationPropertyNames.isRetiredSocksBridgeProperty;
import static org.simplejavamail.internal.util.StringUtil.escapeControlCharacters;

/**
 * Adapts one Spring Environment to a Simple Java Mail configuration source without taking property precedence away from Spring.
 */
final class SpringEnvironmentConfigSource implements ConfigSource {

	private static final String EXTRA_PROPERTIES_PREFIX = "simplejavamail.extraproperties.";
	private static final String CONNECTIONPOOL_CLUSTERS_PREFIX = "simplejavamail.defaults.connectionpool.clusters.";
	private static final String NAMED_MAILERS_PREFIX = "simplejavamail.mailers.";

	private static final Map<String, String[]> COMPATIBILITY_ALIASES = compatibilityAliases();

	private final ConfigurableEnvironment environment;

	SpringEnvironmentConfigSource(@NotNull final ConfigurableEnvironment environment) {
		this.environment = environment;
	}

	@Override
	public String getName() {
		return "Spring Environment";
	}

	@Override
	public Map<String, ?> getProperties() {
		final Map<String, Object> resolvedProperties = new LinkedHashMap<>();

		addRetiredPropertiesTo(resolvedProperties);
		addSingleValuePropertiesTo(resolvedProperties);
		addWildcardPropertiesTo(resolvedProperties);

		return resolvedProperties;
	}

	@Override
	public String getPropertySourceName(final String propertyName) {
		final String underlyingSourceName = isWildcardPropertyName(propertyName) && !isNamedMailerProperty(propertyName)
				? findUnderlyingPropertySourceName(propertyName)
				: findSingleValuePropertySourceName(propertyName);
		return underlyingSourceName != null ? underlyingSourceName : getName();
	}

	/** Removed settings are rejected by presence; resolving an obsolete placeholder must not hide the migration guidance. */
	private void addRetiredPropertiesTo(final Map<String, Object> resolvedProperties) {
		for (PropertySource<?> source : environment.getPropertySources()) {
			if (isBootConfigurationPropertiesAggregator(source)) {
				continue;
			}
			for (String rootKey : new String[] { "simplejavamail.proxy.socks5bridge.port", "simplejavamail.locked.proxy.socks5bridge.port" }) {
				if (source.getProperty(rootKey) != null) {
					resolvedProperties.put(rootKey, "");
				}
			}
			if (source instanceof EnumerablePropertySource) {
				for (String key : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
					if (isRetiredSocksBridgeProperty(key)) {
						resolvedProperties.put(key, "");
					}
				}
			}
		}
	}

	private void addSingleValuePropertiesTo(final Map<String, Object> resolvedProperties) {
		for (Property property : Property.values()) {
			if (isWildcardProperty(property)) {
				continue;
			}
			addSingleValuePropertyTo(property.key(), resolvedProperties);
			addSingleValuePropertyTo(ConfigurationLocks.lockedName(property.key()), resolvedProperties);
		}
	}

	private void addSingleValuePropertyTo(final String key, final Map<String, Object> resolvedProperties) {
		final String resolvedValue = resolveSingleValueProperty(key);
		if (resolvedValue != null) {
			resolvedProperties.put(key, resolvedValue);
		}
	}

	private static boolean isWildcardProperty(final Property property) {
		return property == Property.EXTRA_PROPERTIES
				|| property == Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS
				|| property == Property.NAMED_MAILERS;
	}

	@Nullable
	private String resolveSingleValueProperty(final String canonicalKey) {
		for (String lookupName : lookupNamesFor(canonicalKey)) {
			final String value = environment.getProperty(lookupName);
			if (value != null) {
				return value;
			}
		}
		return null;
	}

	private void addWildcardPropertiesTo(final Map<String, Object> resolvedProperties) {
		final Map<String, PropertySource<?>> pinVariables = new LinkedHashMap<>();
		final Map<String, PropertySource<?>> declarations = new LinkedHashMap<>();
		boolean boot = false;
		for (PropertySource<?> source : environment.getPropertySources()) {
			if (isBootConfigurationPropertiesAggregator(source)) {
				boot = true;
			} else if (source instanceof EnumerablePropertySource) {
				for (String key : ((EnumerablePropertySource<?>) source).getPropertyNames()) {
					if (ConfigurationPropertyNames.isNamedPinVariable(key)) {
						pinVariables.putIfAbsent(key, source);
					} else if (isWildcardPropertyName(key) && !isRetiredSocksBridgeProperty(key)) {
						declarations.putIfAbsent(canonicalizeNamedMailerProperty(key), source);
					}
				}
			}
		}

		requireUnambiguousNamedPins(declarations, pinVariables, boot);
		for (String key : declarations.keySet()) {
			final String resolved = isNamedMailerProperty(key) ? resolveSingleValueProperty(key) : environment.getProperty(key);
			if (resolved != null) {
				resolvedProperties.put(key, resolved);
			}
		}
	}

	private void requireUnambiguousNamedPins(final Map<String, PropertySource<?>> declarations,
			final Map<String, PropertySource<?>> variables, final boolean boot) {
		// Keep diagnostics independent of file order, without reordering Spring's sources or lookups.
		final Map<String, PropertySource<?>> pins = new TreeMap<>();
		declarations.forEach((key, source) -> {
			if (ConfigurationPropertyNames.isPinDeclaration(key)) {
				pins.put(key, source);
			}
		});
		// A lower-priority source may declare the name for an environment variable.
		variables.forEach((variable, source) -> requireDeclaredMailer(variable, source, pins.keySet(), boot));
		if (boot && pins.size() > 1) {
			BootLookup.requireDistinctPins(environment, pins);
		}
	}

	private static void requireDeclaredMailer(final String variable, final PropertySource<?> source,
			final Set<String> declarations, final boolean boot) {
		// Isolate the spelling. Testing the whole source would also find unrelated dotted names in the same file.
		final PropertySource<?> isolated = nameMarkers(source, Map.of(variable, variable));
		final long matches = declarations.stream()
				.filter(key -> isolated.containsProperty(key) || boot && BootLookup.recognizes(isolated, key)).count();
		if (matches != 1) {
			throw ConfigurationPropertyNames.unresolvedNamedPin(variable, source.getName());
		}
	}

	private static PropertySource<?> nameMarkers(final PropertySource<?> source, final Map<String, Object> names) {
		return source instanceof SystemEnvironmentPropertySource
				? new SystemEnvironmentPropertySource(source.getName(), names) : new MapPropertySource(source.getName(), names);
	}

	/** Loaded only when Boot attached its aggregate. Plain Spring needs no Boot classes. */
	private static final class BootLookup {
		private static void requireDistinctPins(final ConfigurableEnvironment environment, final Map<String, PropertySource<?>> declarations) {
			final Map<ConfigurationPropertyName, String> requests = new LinkedHashMap<>();
			for (String key : declarations.keySet()) {
				// Boot can reuse the same lookup for two valid names such as east-west and eastwest.
				final var request = ConfigurationPropertyName.ofIfValid(key);
				if (request != null) {
					final String previous = requests.putIfAbsent(request, key);
					if (previous != null) {
						throw ambiguousPins(previous, key, declarations);
					}
				}
			}

			// A mixed-case or underscore spelling is looked up literally but can also win another Mailer's Boot lookup.
			final Map<EnumerablePropertySource<?>, ConfigurationPropertySource> markers = new IdentityHashMap<>();
			requests.forEach((request, key) -> {
				final PropertySource<?> source = winner(environment, key);
				if (source instanceof EnumerablePropertySource) {
					final var names = markers.computeIfAbsent((EnumerablePropertySource<?>) source, BootLookup::pinNames);
					final var match = names.getConfigurationProperty(request);
					final String owner = match == null ? null : (String) match.getValue();
					if (owner != null && !key.equals(owner) && declarations.containsKey(owner)) {
						throw ambiguousPins(key, owner, declarations);
					}
				}
			});
		}

		/** A JSON document or YAML anchor can give independent properties the same origin. Ask Boot which name it used. */
		private static ConfigurationPropertySource pinNames(final EnumerablePropertySource<?> source) {
			final Map<String, Object> names = new LinkedHashMap<>();
			for (String key : source.getPropertyNames()) {
				if ((ConfigurationPropertyNames.isPinDeclaration(key) || ConfigurationPropertyNames.isNamedPinVariable(key))
						&& source.getProperty(key) != null) {
					names.put(key, key);
				}
			}
			return ConfigurationPropertySource.from(nameMarkers(source, names));
		}

		private static IllegalArgumentException ambiguousPins(final String first, final String second,
				final Map<String, PropertySource<?>> declarations) {
			return new IllegalArgumentException("Spring Boot maps " + first + " (from "
					+ escapeControlCharacters(declarations.get(first).getName()) + ") and " + second + " (from "
					+ escapeControlCharacters(declarations.get(second).getName()) + ") to the same pin setting. "
					+ "Use distinct Mailer names that Spring can resolve separately, such as east and west.");
		}

		private static boolean recognizes(final PropertySource<?> isolated, final String key) {
			final var name = ConfigurationPropertyName.ofIfValid(key);
			return name != null && ConfigurationPropertySource.from(isolated).getConfigurationProperty(name) != null;
		}

		@Nullable
		private static PropertySource<?> winner(final ConfigurableEnvironment environment, final String key) {
			final var name = ConfigurationPropertyName.ofIfValid(key);
			if (name == null) { return null; }
			for (var candidate : ConfigurationPropertySources.get(environment)) {
				if (candidate.getConfigurationProperty(name) != null) {
					final Object source = candidate.getUnderlyingSource();
					return source instanceof PropertySource ? (PropertySource<?>) source : null;
				}
			}
			return null;
		}
	}

	private static boolean isWildcardPropertyName(final String propertyName) {
		final String ordinaryName = ConfigurationLocks.ordinaryName(propertyName);
		return ordinaryName.startsWith(EXTRA_PROPERTIES_PREFIX) || ordinaryName.startsWith(CONNECTIONPOOL_CLUSTERS_PREFIX)
				|| ordinaryName.startsWith(NAMED_MAILERS_PREFIX);
	}

	private static String[] aliasesFor(final String canonicalKey) {
		if (ConfigurationLocks.isLockedName(canonicalKey)) {
			return Arrays.stream(aliasesFor(ConfigurationLocks.ordinaryName(canonicalKey)))
					.map(ConfigurationLocks::lockedName).toArray(String[]::new);
		}
		if (isNamedMailerProperty(canonicalKey)) {
			return aliasesForNamedMailer(canonicalKey);
		}
		final String[] explicitAliases = COMPATIBILITY_ALIASES.get(canonicalKey);
		if (explicitAliases != null) {
			return explicitAliases;
		}
		if (canonicalKey.indexOf('_') >= 0) {
			return new String[] { canonicalKey.replace('_', '-') };
		}
		return new String[0];
	}

	private static String[] aliasesForNamedMailer(final String canonicalKey) {
		final int namedMailerNameEnd = canonicalKey.indexOf('.', NAMED_MAILERS_PREFIX.length());
		if (namedMailerNameEnd < 0) {
			return new String[0];
		}
		final String namedMailerPrefix = canonicalKey.substring(0, namedMailerNameEnd + 1);
		final String rootPropertyName = "simplejavamail." + canonicalKey.substring(namedMailerNameEnd + 1);
		return Arrays.stream(aliasesFor(rootPropertyName))
				.map(alias -> namedMailerPrefix + alias.substring("simplejavamail.".length()))
				.toArray(String[]::new);
	}

	private static boolean isNamedMailerProperty(final String key) {
		return ConfigurationLocks.ordinaryName(key).startsWith(NAMED_MAILERS_PREFIX);
	}

	/** Named definitions use the root property's canonical spelling and compatibility aliases. */
	private static String canonicalizeNamedMailerProperty(final String key) {
		if (ConfigurationLocks.isLockedName(key)) {
			return ConfigurationLocks.lockedName(canonicalizeNamedMailerProperty(ConfigurationLocks.ordinaryName(key)));
		}
		if (!isNamedMailerProperty(key)) {
			return key;
		}
		final int namedMailerNameEnd = key.indexOf('.', NAMED_MAILERS_PREFIX.length());
		if (namedMailerNameEnd < 0) {
			return key;
		}
		final String namedMailerPrefix = key.substring(0, namedMailerNameEnd + 1);
		final String rootPropertyName = "simplejavamail." + key.substring(namedMailerNameEnd + 1);
		for (Property property : Property.values()) {
			if (Arrays.asList(lookupNamesFor(property.key())).contains(rootPropertyName)) {
				return namedMailerPrefix + property.key().substring("simplejavamail.".length());
			}
		}
		return key;
	}

	private static String[] lookupNamesFor(final String canonicalKey) {
		final String[] aliases = aliasesFor(canonicalKey);
		final String[] lookupNames = new String[aliases.length + 1];
		lookupNames[0] = canonicalKey;
		System.arraycopy(aliases, 0, lookupNames, 1, aliases.length);
		return lookupNames;
	}

	@Nullable
	private String findSingleValuePropertySourceName(final String canonicalKey) {
		for (String lookupName : lookupNamesFor(canonicalKey)) {
			final String sourceName = findUnderlyingPropertySourceName(lookupName);
			if (sourceName != null) {
				return sourceName;
			}
		}
		return null;
	}

	/**
	 * Spring Boot places a synthetic aggregate first in the Environment. It resolves relaxed names but hides the real source, so provenance is located in
	 * the underlying Spring sources and only applies relaxed-name matching when that aggregate is present.
	 */
	@Nullable
	private String findUnderlyingPropertySourceName(final String propertyName) {
		if (isNamedMailerProperty(propertyName) && ConfigurationPropertyNames.isPinDeclaration(propertyName)) {
			return findNamedPinSource(propertyName);
		}
		final boolean bootRelaxedNamesAreAvailable = hasBootConfigurationPropertiesAggregator();
		for (PropertySource<?> propertySource : environment.getPropertySources()) {
			if (isBootConfigurationPropertiesAggregator(propertySource)) {
				continue;
			}
			if (propertySource.getProperty(propertyName) != null) {
				return propertySource.getName();
			}
			if (bootRelaxedNamesAreAvailable
					&& propertySource instanceof EnumerablePropertySource
					&& containsRelaxedPropertyName((EnumerablePropertySource<?>) propertySource, propertyName)) {
				return propertySource.getName();
			}
		}
		return null;
	}

	/** A relaxed match for one Mailer cannot be used to attribute another Mailer's exact spelling. */
	@Nullable
	private String findNamedPinSource(final String key) {
		for (PropertySource<?> source : environment.getPropertySources()) {
			if (isBootConfigurationPropertiesAggregator(source)) {
				final var winner = BootLookup.winner(environment, key);
				if (winner != null) { return winner.getName(); }
			} else if (source.getProperty(key) != null) {
				return source.getName();
			}
		}
		return null;
	}

	private boolean hasBootConfigurationPropertiesAggregator() {
		for (PropertySource<?> propertySource : environment.getPropertySources()) {
			if (isBootConfigurationPropertiesAggregator(propertySource)) {
				return true;
			}
		}
		return false;
	}

	private static boolean containsRelaxedPropertyName(final EnumerablePropertySource<?> propertySource,
			final String requestedPropertyName) {
		final String normalizedRequestedName = normalizePropertyName(requestedPropertyName);
		for (String candidatePropertyName : propertySource.getPropertyNames()) {
			if (normalizedRequestedName.equals(normalizePropertyName(candidatePropertyName))
					&& propertySource.getProperty(candidatePropertyName) != null) {
				return true;
			}
		}
		return false;
	}

	private static String normalizePropertyName(final String propertyName) {
		final StringBuilder normalizedName = new StringBuilder(propertyName.length());
		for (int characterIndex = 0; characterIndex < propertyName.length(); characterIndex++) {
			final char character = propertyName.charAt(characterIndex);
			if (Character.isLetterOrDigit(character)) {
				normalizedName.append(Character.toLowerCase(character));
			}
		}
		return normalizedName.toString();
	}

	private static boolean isBootConfigurationPropertiesAggregator(final PropertySource<?> propertySource) {
		return "configurationProperties".equals(propertySource.getName())
				&& "org.springframework.boot.context.properties.source.ConfigurationPropertySourcesPropertySource"
				.equals(propertySource.getClass().getName());
	}

	private static Map<String, String[]> compatibilityAliases() {
		final Map<String, String[]> aliases = new LinkedHashMap<>();
		aliases.put(Property.JAVAXMAIL_DEBUG_OUTPUT.key(), new String[] { "simplejavamail.javaxmail.debug-out" });
		aliases.put(Property.CUSTOM_SSLFACTORY_CLASS.key(), new String[] { "simplejavamail.custom.sslfactory.clazz" });
		aliases.put(Property.DEFAULT_POOL_KEEP_ALIVE_TIME.key(), new String[] { "simplejavamail.defaults.poolsize-more.keepalivetime" });
		aliases.put(Property.SMIME_SIGNING_KEYSTORE_PASSWORD.key(), new String[] { "simplejavamail.smime.signing.keystore-password" });
		aliases.put(Property.SMIME_SIGNING_KEY_ALIAS.key(), new String[] { "simplejavamail.smime.signing.key-alias" });
		aliases.put(Property.SMIME_SIGNING_KEY_PASSWORD.key(), new String[] { "simplejavamail.smime.signing.key-password" });
		aliases.put(Property.DKIM_PRIVATE_KEY_FILE_OR_DATA.key(), new String[] { "simplejavamail.dkim.signing.private-key-file-or-data" });
		aliases.put(Property.DKIM_SIGNING_DOMAIN.key(), new String[] { "simplejavamail.dkim.signing.signing-domain" });
		aliases.put(Property.DKIM_EXCLUDED_HEADERS_FROM_DEFAULT_SIGNING_LIST.key(),
				new String[] { "simplejavamail.dkim.signing.excluded-headers-from-default-signing-list" });
		return Collections.unmodifiableMap(aliases);
	}
}
