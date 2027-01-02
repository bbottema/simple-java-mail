package org.simplejavamail.config;

import java.util.Map;

/**
 * Supplies one named set of raw Simple Java Mail configuration values to {@link ConfigLoader}.
 * <p>
 * A loader asks each source for its values once per {@link ConfigLoader#load()} call and immediately detaches the returned map. Sources are applied in
 * registration order. A later blank value normally leaves an earlier setting in place. A blank SMTP public key pin list can mean a missing
 * deployment value, so the loader rejects it if it wins. A source may return a fresh view when settings change between loads.
 */
public interface ConfigSource {

	/**
	 * @return A stable, non-blank name used to report where a resolved value came from.
	 */
	String getName();

	/**
	 * @return Raw values keyed by the canonical {@link ConfigLoader.Property#key()} names, including supported wildcard namespace keys.
	 */
	Map<String, ?> getProperties();

	/**
	 * Returns the diagnostic source name for one property. Most sources represent one origin and can use the default {@link #getName()} result. Composite
	 * sources, such as a Spring Environment adapter, can override this method to identify the underlying source that supplied the property.
	 *
	 * @param propertyName The canonical concrete property name returned by {@link #getProperties()}.
	 * @return A stable, non-blank name used to report where this property came from.
	 */
	default String getPropertySourceName(final String propertyName) {
		return getName();
	}

	/**
	 * Strict sources reject unknown keys. Process-wide environment and system-property sources are non-strict because most of their entries belong to other
	 * software.
	 *
	 * @return Whether unknown keys should make loading fail.
	 */
	default boolean isStrict() {
		return true;
	}
}
