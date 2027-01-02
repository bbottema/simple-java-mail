package org.simplejavamail.internal.config;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.config.ConfigLoader.Property;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import static org.simplejavamail.internal.util.StringUtil.escapeControlCharacters;

/** Internal, immutable restrictions shared by the configuration owners of one factory. */
@ApiStatus.Internal
public final class ConfigurationLocks {

	private static final String PREFIX = "simplejavamail.locked.";
	private final Map<String, Object> values;
	private final Map<String, String> sources;
	private final String displayPropertyPrefix;

	/** Named definitions compare ordinary schema keys but identify the full named property in user-facing errors. */
	public ConfigurationLocks(final Map<String, Object> values, final Map<String, String> sources, final String displayPropertyPrefix) {
		this.values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
		this.sources = Collections.unmodifiableMap(new LinkedHashMap<>(sources));
		this.displayPropertyPrefix = displayPropertyPrefix;
	}

	/** Converts a canonical ordinary property name to its locked counterpart. */
	public static String lockedName(final String propertyName) {
		return PREFIX + propertyName.substring("simplejavamail.".length());
	}

	/** Returns the ordinary schema key for either namespace. */
	public static String ordinaryName(final String propertyName) {
		return isLockedName(propertyName) ? "simplejavamail." + propertyName.substring(PREFIX.length()) : propertyName;
	}

	public static boolean isLockedName(@Nullable final String propertyName) {
		return propertyName != null && propertyName.startsWith(PREFIX);
	}

	public boolean isEmpty() {
		return values.isEmpty();
	}

	public boolean contains(final Property property) {
		return values.containsKey(property.key());
	}

	/** Raw internal values; callers must not log this map. Concrete wildcard children keep their ordinary canonical keys. */
	@NotNull
	public Map<String, Object> getValues() {
		return values;
	}

	/** Checks a final effective choice, including a null/reset choice. Error text never includes either value. */
	public void verify(final Property property, @Nullable final Object actualValue) {
		verify(property.key(), actualValue);
	}

	public void verify(final String propertyName, @Nullable final Object actualValue) {
		verify(propertyName, actualValue, "The supplied setting differs from the locked value. "
				+ "Remove the conflicting customization or reset, use the locked value, or change this lock in its configuration source.");
	}

	/** Keeps comparison and redaction shared while identifying the configuration owner whose choice conflicts. */
	public void verify(final Property property, @Nullable final Object actualValue, final String explanation) {
		verify(property.key(), actualValue, explanation);
	}

	private void verify(final String propertyName, @Nullable final Object actualValue, final String explanation) {
		if (values.containsKey(propertyName) && !Objects.deepEquals(values.get(propertyName), actualValue)) {
			throw conflict(propertyName, explanation);
		}
	}

	/** Creates a secret-safe error for a restriction that the selected path cannot satisfy. */
	public IllegalArgumentException conflict(final Property property, final String remedy) {
		return conflict(property.key(), remedy);
	}

	public IllegalArgumentException conflict(final String propertyName, final String remedy) {
		final String lockedProperty = fullLockedPropertyName(propertyName);
		return new Conflict(lockedProperty, "Configuration property " + lockedProperty
				+ " is locked by " + escapeControlCharacters(sources.get(propertyName))
				+ ". This key uses simplejavamail.locked.*, so its setting is fixed within this factory's configured objects and operations. "
				+ "Ordinary properties, builder calls, Email settings and conversion options cannot override it. " + remedy);
	}

	/** Diagnostics can identify the setting without quoting the configuration source or parsing exception text. */
	@ApiStatus.Internal
	public static final class Conflict extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;
		private final String lockedPropertyName;

		private Conflict(final String lockedPropertyName, final String message) {
			super(message);
			this.lockedPropertyName = lockedPropertyName;
		}

		@NotNull
		public String getLockedPropertyName() {
			return lockedPropertyName;
		}
	}

	/** Named Mailer definitions store ordinary schema keys, but errors must identify the property the user actually configured. */
	public String fullLockedPropertyName(final Property property) {
		return fullLockedPropertyName(property.key());
	}

	private String fullLockedPropertyName(final String ordinaryPropertyName) {
		return lockedName(fullPropertyName(ordinaryPropertyName));
	}

	/** Display the original named definition even when diagnosing an ordinary, unlocked choice. */
	public String fullPropertyName(final String ordinaryPropertyName) {
		return escapeControlCharacters(displayPropertyPrefix + ordinaryPropertyName.substring("simplejavamail.".length()));
	}
}
