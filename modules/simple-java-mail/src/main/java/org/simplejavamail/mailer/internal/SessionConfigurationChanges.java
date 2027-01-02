package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.api.mailer.config.ProxyConfig;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;

import java.io.PrintStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP;

/** Validated physical changes and their per-attempt restoration state share one description. */
final class SessionConfigurationChanges {
    private static final Object ABSENT = new Object();
    private final Map<Object, Object> properties;
    private final boolean applyDebugOutput;
    private final boolean applyDebugEnabled;
    @Nullable private final ProxyConfig authenticatedProxy;

    private SessionConfigurationChanges(final Map<Object, Object> properties, final MailerSessionSettings settings, final ProxyConfig proxy) {
        this.properties = Collections.unmodifiableMap(properties);
        this.applyDebugOutput = settings.shouldApplyDebugOutput();
        this.applyDebugEnabled = settings.shouldApplyDebugEnabled();
        this.authenticatedProxy = settings.getCustomMailer() == null && proxy.requiresProxy() && proxy.requiresAuthentication() ? proxy : null;
    }

    /**
     * Describes initial proxy properties in the resolved SMTP/SMTPS namespace; internal calls without a strategy keep the SMTP fallback.
     * Authenticated routing retains the remote endpoint. Its transport factory participates in the same captured change set,
     * so a late construction failure restores the application's delegate and opaque property identities.
     */
    static SessionConfigurationChanges describe(final MailerSessionSettings settings, final Properties additional,
            final ProxyConfig proxy, @Nullable final Supplier<String> provider, final Properties effective) {
        final Map<Object, Object> properties = new LinkedHashMap<>();
        properties.putAll(additional);
        properties.putAll(settings.getConnectionOverrides());
        if (settings.getShadowedFactoryClassProperty() != null) { properties.put(settings.getShadowedFactoryClassProperty(), null); }
        if (settings.getCustomMailer() == null && proxy.requiresProxy()) {
            final TransportStrategy strategy = proxy.requiresAuthentication()
                    ? ("smtps".equals(effective.getProperty("mail.transport.protocol")) ? TransportStrategy.SMTPS : SMTP)
                    : settings.getTransportStrategy() == null ? SMTP : settings.getTransportStrategy();
            if (settings.getProxyConfig() == null) {
                properties.put(strategy.propertyNameSocksHost(), proxy.getRemoteProxyHost());
                properties.put(strategy.propertyNameSocksPort(), String.valueOf(proxy.getRemoteProxyPort()));
            }
            if (proxy.requiresAuthentication()) {
                properties.put(strategy.propertyNameSocksHost(), proxy.getRemoteProxyHost());
                properties.put(strategy.propertyNameSocksPort(), String.valueOf(proxy.getRemoteProxyPort()));
                final String transportFactory = strategy.propertyNameSocksHost().replace(".socks.host", ".socketFactory.transport");
                // Record the delegate slot even when absent: the direct decorator writes it later in this same application.
                properties.putIfAbsent(transportFactory, MailerSessionSettings.propertyValue(effective, transportFactory));
            }
        }
        if (provider != null) { properties.put(OAUTH2_TOKEN_PROVIDER_PROPERTY, provider); }
        // The context value is assembled from this attempt's completed runtime facts before application.
        properties.put(SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY, null);
        return new SessionConfigurationChanges(properties, settings, proxy);
    }

    Applied capture(final Session session, final boolean restoreCallerState, @Nullable final PinnedConnection pinning) {
        final Map<Object, Object> writes;
        if (pinning == null) {
            writes = properties;
        } else {
            // Include every provider hook in rollback. Detached MIME preparation keeps the application settings.
            writes = new LinkedHashMap<>(properties);
            pinning.addTo(writes);
        }
        return new Applied(session, restoreCallerState, writes);
    }

    /** Projects the validated changes onto owned MIME properties without a sending converter, owner or live Session writes. */
    Properties propertiesForPreparation(final Properties baseline) {
        final Properties target = SessionPropertyObservation.snapshot(baseline);
        properties.forEach((key, value) -> {
            if (!SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY.equals(key) && !MailerImpl.SESSION_OWNER.equals(key)) {
                if (value == null) { target.remove(key); }
                else { target.put(key, value); }
            }
        });
        target.remove(SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY);
        target.remove(MailerImpl.SESSION_OWNER);
        return target;
    }

    final class Applied {
        private final Session session;
        private final Map<Object, Object> writes;
        private final boolean restoreCallerState;
        private final Map<Object, Object> original = new LinkedHashMap<>();
        private final boolean debug;
        private final PrintStream debugOut;
        private int attemptedProperties;
        private boolean debugOutputAttempted;
        private boolean debugEnabledAttempted;

        private Applied(final Session session, final boolean restoreCallerState, final Map<Object, Object> writes) {
            this.writes = writes;
            this.session = session;
            this.restoreCallerState = restoreCallerState;
            this.debug = session.getDebug();
            this.debugOut = session.getDebugOut();
            if (restoreCallerState) {
                final Properties target = session.getProperties();
                for (Object key : writes.keySet()) {
                    original.put(key, target.containsKey(key) ? target.get(key) : ABSENT);
                }
            }
        }

        void apply(final SessionDebugConfig debugConfig, final SessionBasedEmailToMimeMessageConverter converter) {
            if (applyDebugOutput) {
                final PrintStream output = debugConfig.getPrinter() != null ? debugConfig.getPrinter()
                        : debugConfig.getOutput() != null ? SessionDebugOutputResolver.resolve(debugConfig.getOutput()) : null;
                if (output != null) { debugOutputAttempted = true; session.setDebugOut(output); }
            }
            if (applyDebugEnabled) { debugEnabledAttempted = true; session.setDebug(Boolean.TRUE.equals(debugConfig.getEnabled())); }
            final Properties target = session.getProperties();
            writes.forEach((key, value) -> {
                attemptedProperties++;
                if (SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY.equals(key)) { target.put(key, converter); }
                else if (value == null) { target.remove(key); }
                else { target.put(key, value); }
            });
            if (authenticatedProxy != null) {
                MailTransportLifecycleResolver.configureAuthenticatedSocks(session,
                        ModuleLoader.loadAuthenticatedSocksModule().createSocketProvider(authenticatedProxy));
            }
        }

        boolean restore(final Throwable failure) {
            if (!restoreCallerState) { return true; }
            boolean restored = true;
            int remaining = attemptedProperties;
            for (Map.Entry<Object, Object> entry : original.entrySet()) {
                if (remaining-- == 0) { break; }
                try {
                    if (entry.getValue() == ABSENT) { session.getProperties().remove(entry.getKey()); }
                    else { session.getProperties().put(entry.getKey(), entry.getValue()); }
                } catch (Throwable cleanup) {
                    if (failure != cleanup) { failure.addSuppressed(cleanup); }
                    restored = false;
                }
            }
            try {
                if (debugOutputAttempted && session.getDebugOut() != debugOut) { session.setDebugOut(debugOut); }
            } catch (Throwable cleanup) {
                if (failure != cleanup) { failure.addSuppressed(cleanup); }
                restored = false;
            }
            try {
                if (debugEnabledAttempted && session.getDebug() != debug) { session.setDebug(debug); }
            } catch (Throwable cleanup) {
                if (failure != cleanup) { failure.addSuppressed(cleanup); }
                restored = false;
            }
            return restored;
        }
    }
}
