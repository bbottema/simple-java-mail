package org.simplejavamail.internal.config;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.config.ConfigLoader.Property;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static java.util.regex.Pattern.compile;
import static org.simplejavamail.internal.util.StringUtil.escapeControlCharacters;

/** Internal property-name grammar shared by source loading and process-boundary adapters. */
@ApiStatus.Internal
public final class ConfigurationPropertyNames {

	/** Recognizes extra properties loaded directly into the Jakarta Mail Session under their original suffix. */
	public static final Pattern EXTRA_PROPERTY_PATTERN = compile("^simplejavamail\\.extraproperties\\.(?<actualProperty>.*)");
	public static final Pattern CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN = compile(
			"^simplejavamail\\.defaults\\.connectionpool\\.clusters\\.(?<clusterAlias>[^.]+)\\.(?<clusterProperty>"
					+ "clusterkey\\.uuid|coresize|maxsize|claimtimeout\\.millis|expireafter\\.millis|expireaftercreation\\.millis|loadbalancing\\.strategy)$");
	public static final Pattern NAMED_MAILER_PROPERTY_PATTERN = compile("^simplejavamail\\.mailers\\.(?<name>[A-Za-z0-9_-]+)\\.(?<tail>.+)$");

	/** Recognizes the removed bridge setting at source boundaries, including environment and Spring relaxed spellings. */
	public static boolean isRetiredSocksBridgeProperty(@Nullable final String key) {
		if (key == null) {
			return false;
		}
		String normalized = key.toLowerCase(Locale.ROOT).replace("-", "");
		if (normalized.startsWith("simplejavamail_")) {
			return normalized.matches("simplejavamail_(?:locked_)?(?:mailers_[a-z0-9_]+_)?proxy_socks5bridge_port");
		}
		return normalized.matches("simplejavamail\\.(?:locked\\.)?(?:mailers\\.[^.]+\\.)?proxy\\.socks5bridge\\.port");
	}

	private static final Pattern NAMED_PIN_VARIABLE = compile(
			"(?i)^simplejavamail_(?:locked_)?mailers_[a-z0-9_-]+_smtp_tls_publickeypins$");

	/** Unlike a fixed property, a named Mailer needs its literal name before a source can resolve aliases. */
	public static boolean isNamedPinVariable(@Nullable final String name) {
		return name != null && NAMED_PIN_VARIABLE.matcher(name).matches();
	}

	/** Check the external names before a loader or a daemon can filter out unsupported spellings. */
	public static void checkNamedPinVariables(final Iterable<String> names, final String source) {
		for (String key : names) {
			if (isNamedPinVariable(key)) { throw unresolvedNamedPin(key, source); }
		}
	}

	/** Only the rejected declaration's name and source may cross the CLI process boundary. */
	public static final class UnresolvedNamedPin extends IllegalArgumentException {
		private static final long serialVersionUID = 1L;

		private UnresolvedNamedPin(final String message) {
			super(message);
		}
	}

	public static UnresolvedNamedPin unresolvedNamedPin(final String key, final String source) {
		final String prefix = key.toLowerCase(Locale.ROOT).startsWith("simplejavamail_locked_")
				? "simplejavamail.locked.mailers." : "simplejavamail.mailers.";
		return new UnresolvedNamedPin("Cannot determine the Mailer name in " + escapeControlCharacters(key) + " from "
				+ escapeControlCharacters(source)
				+ ". Declare " + prefix + "<name>.smtp.tls.publickeypins using the exact Mailer name. "
				+ "For example, in Spring properties use " + prefix + "east.smtp.tls.publickeypins=${EAST_PINS} "
				+ "and supply the pins in EAST_PINS.");
	}

	/** A blank pin declaration must not silently turn off a required check. Validate the winning input. */
	public static boolean isPinDeclaration(final String key) {
		final String ordinary = ConfigurationLocks.ordinaryName(key);
		final Matcher named = NAMED_MAILER_PROPERTY_PATTERN.matcher(ordinary);
		return Property.SMTP_TLS_PUBLIC_KEY_PINS.key().equals(named.matches() ? "simplejavamail." + named.group("tail") : ordinary);
	}

	private ConfigurationPropertyNames() {
	}

	public static boolean isRecognizedKey(@Nullable final String key) {
		if (key == null) {
			return false;
		}
		final String ordinaryKey = ConfigurationLocks.ordinaryName(key);
		for (Property property : Property.values()) {
			if (property != Property.EXTRA_PROPERTIES
					&& property != Property.DEFAULT_CONNECTIONPOOL_CLUSTER_CONFIGS
					&& property != Property.NAMED_MAILERS
					&& property.key().equals(ordinaryKey)) {
				return true;
			}
		}
		return isWildcardKey(ordinaryKey);
	}

	/** Accepts an ordinary canonical name, with any outer locked namespace already removed. */
	public static boolean isWildcardKey(final String key) {
		final Matcher namedMailerProperty = NAMED_MAILER_PROPERTY_PATTERN.matcher(key);
		if (namedMailerProperty.matches()) {
			final String propertyTail = namedMailerProperty.group("tail");
			final boolean isNestedNamedMailerDefinition = propertyTail.startsWith("mailers.");
			final boolean isNestedLockNamespace = propertyTail.startsWith("locked.");
			return !isNestedNamedMailerDefinition && !isNestedLockNamespace && isRecognizedKey("simplejavamail." + propertyTail);
		}
		return EXTRA_PROPERTY_PATTERN.matcher(key).matches() || CONNECTIONPOOL_CLUSTER_PROPERTY_PATTERN.matcher(key).matches();
	}
}
