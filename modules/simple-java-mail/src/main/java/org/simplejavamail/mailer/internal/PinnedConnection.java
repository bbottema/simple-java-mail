package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader.Property;
import org.simplejavamail.internal.config.ConfigurationLocks;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;

import javax.net.ssl.HostnameVerifier;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

/** The final SMTP settings must require a verified TLS connection before a public key can be checked. */
final class PinnedConnection {
    private static final String[] SETUP_SUFFIXES = {".ssl.enable", ".socketFactory.fallback", ".socketFactory.transport",
            ".socketFactory.transport.class", ".pipelining", ".ssl.engineFactory"};

    private final Session destination;
    private final String protocol;
    private final TransportStrategy strategy;
    private final Map<String, Object> original = new LinkedHashMap<>();
    private final Map<String, Object> installed = new LinkedHashMap<>();
    private final Map<String, Object> setup = new LinkedHashMap<>();
    private final String provider;

    PinnedConnection(final Session session, final Properties effective, final MailerSessionSettings settings,
            final ConfigurationLocks locks, final boolean authenticatedProxy) {
        destination = session;
        protocol = verifyTlsSettings(effective, SessionPropertyReader.DIRECT);
        strategy = strategy(protocol);
        final Properties hooks = factorySettings(effective, authenticatedProxy);
        provider = configureHooks(effective, settings, hooks, locks, authenticatedProxy);
        rememberInstallation(effective, hooks);
    }

    private void rememberInstallation(final Properties effective, final Properties hooks) {
        final String verifier = verifierKey(strategy);
        if (!(hooks.get(verifier) instanceof HostnameVerifier) || hooks.get(verifier) == effective.get(verifier)) {
            throw new IllegalArgumentException("The selected SMTP provider did not install its server public key pin check.");
        }
        for (String key : hookNames(strategy)) {
            if (effective.get(key) == hooks.get(key)) {
                setup.put(key, effective.get(key));
            } else {
                original.put(key, effective.get(key));
                installed.put(key, hooks.get(key));
            }
        }
    }

    private static TransportStrategy strategy(final String protocol) {
        return "smtps".equals(protocol) ? TransportStrategy.SMTPS : TransportStrategy.SMTP;
    }

    private static String verifierKey(final TransportStrategy strategy) {
        return strategy.propertyNameCheckServerIdentity().replace("checkserveridentity", "hostnameverifier");
    }

    private static String[] hookNames(final TransportStrategy strategy) {
        final String tlsFactory = strategy.propertyNameSSLSocketFactory();
        return new String[]{verifierKey(strategy), tlsFactory.replace(".ssl.", "."), tlsFactory};
    }

    /** Send only the active protocol's factory and verification settings to the adapter. */
    private Properties factorySettings(final Properties effective, final boolean authenticatedProxy) {
        final Properties hooks = new Properties();
        final String prefix = "mail." + protocol;
        for (String key : hookNames(strategy)) {
            if (effective.get(key) != null) { hooks.put(key, effective.get(key)); }
            final String type = effective.getProperty(key + ".class");
            if (type != null) { hooks.setProperty(key + ".class", type); }
            setup.put(key + ".class", type);
        }
        for (String suffix : SETUP_SUFFIXES) {
            final String key = prefix + suffix;
            final Object visible = ConnectionPropertyValues.visibleValue(effective, key);
            if (visible != null) { hooks.put(key, visible); }
            // Authenticated SOCKS installs a per-Session transport decorator during application.
            if (!authenticatedProxy || !suffix.equals(".socketFactory.transport")) { setup.put(key, visible); }
        }
        return hooks;
    }

    private String configureHooks(final Properties effective, final MailerSessionSettings settings, final Properties hooks,
            final ConfigurationLocks locks, final boolean authenticatedProxy) {
        try {
            return MailTransportLifecycleResolver.configureServerPublicKeyPinning(destination, effective,
                    settings.getServerPublicKeyPins(), hooks, authenticatedProxy);
        } catch (MailTransportLifecycleResolver.IncompatibleSocketFallback failure) {
            final String property = "simplejavamail.extraproperties." + failure.getPropertyName();
            if (locks.getValues().containsKey(property)) {
                throw locks.conflict(property, "Ask the configuration owner to set " + failure.getPropertyName()
                        + " to false. Retrying through another socket factory can hide a rejected relay key.");
            }
            final String source = settings.getPinningSources().get(failure.getPropertyName());
            if (source == null) { throw failure; }
            throw new IllegalArgumentException(failure.getMessage() + " Check " + source + ".", failure);
        }
    }

    void addTo(final Map<Object, Object> writes) {
        writes.putAll(installed);
    }

    /** Verify the exact installed object before using this destination, without running a handshake. */
    void verify(final Session session, final SessionPropertyReader reader) {
        final Properties live = session.getProperties();
        if (!protocol.equals(verifyTlsSettings(live, reader)) || !hooksIntact(live, reader)
                || !provider.equals(reader.read(() -> MailTransportLifecycleResolver.configuredProviderClass(session, protocol)))) {
            throw new IllegalArgumentException("The selected Session's server public key pin check or SMTP provider changed. "
                    + "Restore its original settings or build a new Mailer with the required pins.");
        }
    }

    private boolean hooksIntact(final Properties live, final SessionPropertyReader reader) {
        for (Map.Entry<String, Object> hook : installed.entrySet()) {
            if (reader.read(() -> live.get(hook.getKey())) != hook.getValue()) { return false; }
        }
        for (Map.Entry<String, Object> setting : setup.entrySet()) {
            final Object current = ConnectionPropertyValues.visibleValue(live, setting.getKey(), reader);
            if (!sameSetting(setting.getValue(), current)) { return false; }
        }
        return true;
    }

    private static boolean sameSetting(final Object expected, final Object actual) {
        return expected == actual || (expected instanceof String || expected instanceof Boolean) && expected.equals(actual);
    }

    /** Defer replenishment on a changed Session. A foreground operation explains the conflicting setting. */
    boolean allowsBackgroundSetup() {
        try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
            verify(destination, SessionPropertyReader.DIRECT);
            return true;
        } catch (IllegalArgumentException changedSettings) {
            return false;
        }
    }

    /** Unwrap only our installation. A caller may have already replaced the property. */
    void detach(final Properties properties) {
        installed.forEach((key, hook) -> {
            if (properties.get(key) == hook) {
                final Object previous = original.get(key);
                if (previous == null) { properties.remove(key); }
                else { properties.put(key, previous); }
            }
        });
    }

    static void verifyDeployment(final Properties properties, final ConfigurationLocks locks, final Map<String, String> sources) {
        final String protocol = properties.getProperty("mail.transport.protocol");
        if ("smtp".equals(protocol) || "smtps".equals(protocol)) {
            final TransportStrategy strategy = strategy(protocol);
            if (!requiresTls(properties, strategy, SessionPropertyReader.DIRECT)) {
                // Opportunistic TLS controls the offer, never the requirement to upgrade.
                requireCompatibleLock(locks, sources, "mail." + protocol + ".starttls.required", Property.TRANSPORT_STRATEGY);
            }
            if (!enabled(properties, strategy.propertyNameCheckServerIdentity(), true, SessionPropertyReader.DIRECT)) {
                requireCompatibleLock(locks, sources, strategy.propertyNameCheckServerIdentity(), Property.DEFAULT_VERIFY_SERVER_IDENTITY);
            }
            if (properties.getProperty(strategy.propertyNameSSLTrust()) != null) {
                // A lock that disables trust-all still allows a separate list of trusted hosts.
                final boolean lockedWildcard = Boolean.TRUE.equals(locks.getValues().get(Property.DEFAULT_TRUST_ALL_HOSTS.key()));
                requireCompatibleLock(locks, sources, strategy.propertyNameSSLTrust(),
                        lockedWildcard ? Property.DEFAULT_TRUST_ALL_HOSTS : Property.DEFAULT_TRUSTED_HOSTS);
            }
        }
        verifyTlsSettings(properties, SessionPropertyReader.DIRECT);
    }

    private static void requireCompatibleLock(final ConfigurationLocks locks, final Map<String, String> sources,
            final String key, final Property property) {
        final String message = "Ask the configuration owner to reconcile this setting with public key pinning. "
                + "Pins require mandatory TLS, certificate validation and hostname verification.";
        final String raw = "simplejavamail.extraproperties." + key;
        if (locks.getValues().containsKey(raw)) { throw locks.conflict(raw, message); }
        if (locks.contains(property)) { throw locks.conflict(property, message); }
        if (sources.containsKey(key)) {
            throw new IllegalArgumentException(requirement(key) + " Check " + sources.get(key) + ".");
        }
    }

    private static String requirement(final String key) {
        if (key.endsWith(".starttls.required")) {
            return "Server public key pinning requires encryption. Choose SMTP_TLS or SMTPS "
                    + "or require STARTTLS on the supplied Session. Opportunistic SMTP can continue in plaintext.";
        }
        if (key.endsWith(".ssl.checkserveridentity")) {
            return "Server public key pinning requires hostname verification. Enable verifyingServerIdentity(true) and check " + key + ".";
        }
        return "Server public key pinning requires certificate validation. Remove the trust exception in "
                + key + " or the TLS builder and configure the issuing authority in your trust store.";
    }

    static String verifyTlsSettings(final Properties properties, final SessionPropertyReader reader) {
        final String protocol = reader.read(() -> properties.getProperty("mail.transport.protocol"));
        if (!"smtp".equals(protocol) && !"smtps".equals(protocol)) {
            throw new IllegalArgumentException("Server public key pinning requires an explicit mail.transport.protocol of smtp or smtps.");
        }
        final TransportStrategy strategy = strategy(protocol);
        if (!requiresTls(properties, strategy, reader)) {
            throw new IllegalArgumentException(requirement("mail." + protocol + ".starttls.required"));
        }
        if (!enabled(properties, strategy.propertyNameCheckServerIdentity(), true, reader)) {
            throw new IllegalArgumentException(requirement(strategy.propertyNameCheckServerIdentity()));
        }
        final String trust = strategy.propertyNameSSLTrust();
        if (reader.read(() -> properties.getProperty(trust)) != null) {
            throw new IllegalArgumentException(requirement(trust));
        }
        return protocol;
    }

    private static boolean requiresTls(final Properties properties, final TransportStrategy strategy, final SessionPropertyReader reader) {
        if (strategy == TransportStrategy.SMTPS) { return true; }
        final String prefix = strategy.propertyNameHost().replace(".host", ".");
        return enabled(properties, prefix + "ssl.enable", false, reader)
                || enabled(properties, prefix + "starttls.required", false, reader);
    }

    private static boolean enabled(final Properties properties, final String key, final boolean fallback, final SessionPropertyReader reader) {
        final Object value = ConnectionPropertyValues.visibleValue(properties, key, reader);
        return value == null ? fallback : Boolean.TRUE.equals(value) || value instanceof String && "true".equalsIgnoreCase((String) value);
    }
}
