package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import lombok.AccessLevel;
import lombok.Builder;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.config.ServerConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.api.mailer.config.ProxyConfig;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SessionDebugConfig;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;

import java.util.Properties;
import java.util.Map;
import java.util.function.Supplier;

import static org.simplejavamail.internal.config.ConfigurationSnapshot.locksOf;

/** Only successful connection validation can create the plan accepted by Mailer construction. */
@Builder(access = AccessLevel.PRIVATE)
final class ValidatedConnectionPlan {
    @Nullable private final Session targetSession;
    private final MailerSessionSettings settings;
    @Nullable private final ServerConfig serverConfig;
    private final SessionConfigurationChanges changes;
    private final Properties baseline;
    private final SessionDebugConfig debugBaseline;
    private final boolean authenticatedSocks;
    @Nullable private final PinnedConnection suppliedPinning;
    private final Properties effectiveProperties;

    static ValidatedConnectionPlan validate(final ResolvedConnection resolved, final MailerSessionSettings settings,
            @Nullable final MailerRegularBuilderImpl regularBuilder) {
        ConnectionConfigurationResolver.validateDeclarations(resolved);
        return validateRequirements(resolved, settings, regularBuilder == null ? null : regularBuilder.buildServerConfig(settings));
    }

    static ValidatedConnectionPlan validateResolved(final ResolvedConnection resolved, final MailerSessionSettings settings,
            final CapturedMailerInputs inputs) {
        ConnectionConfigurationResolver.validateDeclarations(resolved);
        return validateRequirements(resolved, settings, ResolvedMailerConfiguration.resolveServer(inputs, settings));
    }

    private static ValidatedConnectionPlan validateRequirements(final ResolvedConnection resolved, final MailerSessionSettings settings,
            @Nullable final ServerConfig serverConfig) {
        final CapturedConnectionInputs inputs = resolved.inputs;
        final LockedSmtpConnectionRequirements requirements = new LockedSmtpConnectionRequirements(
                inputs.getConfig(), resolved.proxy, settings.isTrustAllSSLHost(), inputs.getStrategy());
        requirements.verifyAdditionalProperties(inputs.copyAdditionalProperties());
        requirements.verifyExplicitConnectionChoices(resolved.explicitOverrides);
        if (inputs.getTargetSession() != null) {
            requirements.verifyCallerOwnedSession(inputs.copySessionProperties(), settings.getTransportStrategy());
            verifyConstructionOnlySettings(inputs.copySessionProperties(), settings.copyEffectiveProperties());
        }
        LockedSmtpConnectionRequirements.verifyCustomSocketFactory(locksOf(inputs.getConfig()), settings.copyEffectiveProperties(), inputs.getStrategy());
        Supplier<String> provider = null;
        if (inputs.isSmtpActive()) {
            final TransportStrategy authenticationStrategy = inputs.getTargetSession() == null ? inputs.getStrategy() : null;
            provider = OAuth2AccessTokenResolver.validateConfiguration(settings.copyEffectiveProperties(), new Properties(),
                    authenticationStrategy, inputs.getTokenProvider());
            if (resolved.proxy.requiresProxy() && resolved.proxy.requiresAuthentication()) {
                ModuleLoader.loadAuthenticatedSocksModule();
            }
        }
        return create(inputs.getConfig(), inputs.getTargetSession(), inputs.copyAdditionalProperties(), settings, serverConfig, resolved.proxy,
                provider, inputs.copySessionProperties(), inputs.getDebugBaseline());
    }

    /** Internal injection constructors supply completed facts, without inventing a builder declaration history. */
    static ValidatedConnectionPlan validateApplication(final SimpleJavaMailConfig config, @Nullable final ServerConfig server,
            final ProxyConfig proxy, @Nullable final Session targetSession, final Properties baseline, final OperationalConfig operational,
            final MailerSessionSettings settings, final boolean ownsSession) {
        final TransportStrategy strategy = settings.getTransportStrategy();
        final LockedSmtpConnectionRequirements requirements = new LockedSmtpConnectionRequirements(config, proxy,
                operational.isTrustAllSSLHost(), strategy);
        requirements.verifyAdditionalProperties(operational.getProperties());
        if (!ownsSession) { requirements.verifyCallerOwnedSession(baseline, strategy); }
        final Properties effective = settings.finalProperties(baseline, operational.getProperties());
        if (!ownsSession) { verifyConstructionOnlySettings(baseline, effective); }
        LockedSmtpConnectionRequirements.verifyCustomSocketFactory(locksOf(config), effective, strategy);
        Supplier<String> provider = null;
        if (operational.getCustomMailer() == null) {
            if (ownsSession) {
                MailerImpl.validateMandatoryStartTls(strategy, operational.getProperties());
                MailerImpl.validateImplicitTlsOAuth2Protocol(strategy, operational.getProperties());
            }
            provider = OAuth2AccessTokenResolver.validateConfiguration(effective, new Properties(),
                    ownsSession ? strategy : null, operational.getOAuth2AccessTokenProvider());
            if (proxy.requiresProxy() && proxy.requiresAuthentication()) { ModuleLoader.loadAuthenticatedSocksModule(); }
        }
        return create(config, targetSession, operational.getProperties(), settings, server, proxy, provider, baseline,
                MailerSessionSettings.debugBaseline(targetSession));
    }

    private static ValidatedConnectionPlan create(final SimpleJavaMailConfig config, @Nullable final Session target, final Properties additional,
            final MailerSessionSettings settings, @Nullable final ServerConfig server, final ProxyConfig proxy,
            @Nullable final Supplier<String> provider, final Properties baseline, final SessionDebugConfig debug) {
        final Properties effective = settings.finalProperties(baseline, additional);
        if (!settings.getServerPublicKeyPins().isEmpty()) {
            if (settings.getCustomMailer() != null) {
                throw new IllegalArgumentException("CustomMailer owns delivery. To enforce server public key pins, use an SMTP Mailer.");
            }
            PinnedConnection.verifyDeployment(effective, locksOf(config), settings.getPinningSources());
        }
        final boolean authenticated = settings.getCustomMailer() == null && proxy.requiresProxy() && proxy.requiresAuthentication();
        if (authenticated) {
            requireSocksProtocol(effective);
            if (target != null) { verifyAuthenticatedSocksProvider(target, effective); }
        }
        if (target != null) {
            LockedSmtpConnectionRequirements.verifyEngineOwnership(locksOf(config), target, effective);
        }
        final PinnedConnection pinning = target == null || settings.getServerPublicKeyPins().isEmpty()
                ? null : new PinnedConnection(target, effective, settings, locksOf(config), authenticated);
        return ValidatedConnectionPlan.builder().targetSession(target).settings(settings).serverConfig(server)
                .suppliedPinning(pinning)
                .changes(SessionConfigurationChanges.describe(settings, additional, proxy, provider, effective))
                .baseline(baseline).debugBaseline(debug).authenticatedSocks(authenticated).effectiveProperties(effective).build();
    }

    /** Inspect the one real owned Session only after it exists; planning never constructs a disposable Session. */
    void verifyAuthenticatedSocksProvider(final Session session) {
        if (authenticatedSocks) { verifyAuthenticatedSocksProvider(session, effectiveProperties); }
    }

    private static void requireSocksProtocol(final Properties effective) {
        final String protocol = effective.getProperty("mail.transport.protocol");
        if (!"smtp".equals(protocol) && !"smtps".equals(protocol)) {
            throw new IllegalArgumentException("Authenticated SOCKS requires an explicit mail.transport.protocol of smtp or smtps. "
                    + "Declare the protocol on the supplied Session or through withProperty(...).");
        }
    }

    private static void verifyAuthenticatedSocksProvider(final Session session, final Properties effective) {
        if (!MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(session, effective)) {
            throw new IllegalArgumentException("Authenticated SOCKS requires an Angus mail provider with transport socket support. "
                    + "Use a compatible Angus version and its lifecycle adapter; this provider cannot authenticate the configured SOCKS proxy.");
        }
    }

    /** Refuse a stale candidate without re-resolving choices or comparing opaque application values. */
    void verifyClaimedBaseline(final Session session) {
        if (targetSession == null) { return; }
        final Properties current = session.getProperties();
        for (Map.Entry<Object, Object> entry : baseline.entrySet()) {
            if (!MailerImpl.SESSION_OWNER.equals(entry.getKey()) && (!current.containsKey(entry.getKey())
                    || !sameValue(entry.getValue(), current.get(entry.getKey())))) { changedBaseline(); }
        }
        for (Object key : current.keySet()) {
            if (!MailerImpl.SESSION_OWNER.equals(key) && !baseline.containsKey(key)) { changedBaseline(); }
        }
        for (String key : baseline.stringPropertyNames()) {
            if (!MailerImpl.SESSION_OWNER.equals(key) && !sameValue(baseline.getProperty(key), current.getProperty(key))) { changedBaseline(); }
        }
        for (String key : current.stringPropertyNames()) {
            if (!MailerImpl.SESSION_OWNER.equals(key) && !sameValue(baseline.getProperty(key), current.getProperty(key))) { changedBaseline(); }
        }
        if (session.getDebug() != Boolean.TRUE.equals(debugBaseline.getEnabled())
                || session.getDebugOut() != debugBaseline.getPrinter()) { changedBaseline(); }
    }

    private static boolean sameValue(@Nullable final Object expected, @Nullable final Object current) {
        return expected == current || expected instanceof String && current instanceof String && expected.equals(current);
    }

    private static void changedBaseline() {
        throw new IllegalArgumentException("The supplied Session changed while this Mailer was being built. "
                + "No configuration was applied; retry the build after the previous change has finished.");
    }

    /** Jakarta Mail creates this queue in Session's constructor, but service-scoped queues are created later. */
    private static void verifyConstructionOnlySettings(final Properties baseline, final Properties effective) {
        if ("session".equalsIgnoreCase(effective.getProperty("mail.event.scope"))
                && baseline.get("mail.event.executor") != effective.get("mail.event.executor")) {
            throw new IllegalArgumentException("Cannot change mail.event.executor for Session-scoped events after the supplied Session was created. "
                    + "Configure mail.event.executor on the Properties passed to Session.getInstance(...), or let Simple Java Mail create the Session. "
                    + "ALLOW_EXPLICIT_OVERRIDES cannot replace an existing Session event queue.");
        }
    }

    @Nullable
    PinnedConnection suppliedPinning() { return suppliedPinning; }

    MailerSessionSettings settings() { return settings; }
    @Nullable Session targetSession() { return targetSession; }
    @Nullable ServerConfig serverConfig() { return serverConfig; }
    SessionConfigurationChanges changes() { return changes; }
}
