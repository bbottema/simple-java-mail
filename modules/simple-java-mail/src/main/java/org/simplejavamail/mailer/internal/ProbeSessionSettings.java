package org.simplejavamail.mailer.internal;

import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.internal.util.SmtpProbeReports;
import org.simplejavamail.mailer.internal.SmtpProbeRequest.Interruption;

import javax.net.ssl.HostnameVerifier;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;

/** Facts that the private probe Session must preserve through copying and provider setup. */
final class ProbeSessionSettings {
    // Angus reads text with getProperty, provider objects with get, and flags and ports through PropUtil.
    // These have different semantics when a caller supplies defaults or a custom Properties implementation.
    private static final String[] PROBE_TEXT = {".ssl.protocols", ".ssl.ciphersuites", ".ssl.trust", ".ssl.hostnameverifier.class",
            ".ssl.socketFactory.class", ".socketFactory.class", ".socketFactory.transport.class", ".proxy.host", ".socks.host",
            ".localaddress"};
    private static final String[] PROBE_OBJECTS = {".ssl.hostnameverifier", ".ssl.socketFactory", ".socketFactory",
            ".socketFactory.transport", ".ssl.engineFactory", ".executor.writetimeout"};
    private static final String[] PROBE_SETTINGS = {".ssl.enable", ".starttls.enable", ".starttls.required",
            ".ssl.checkserveridentity", ".socketFactory.fallback", ".pipelining", ".usesocketchannels",
            ".socketFactory.port", ".ssl.socketFactory.port", ".proxy.port", ".socks.port", ".localport"};

    private final String protocol;
    private final Provider.Type type;
    private final String providerClass;
    private final String host;
    private final int port;
    private final boolean pinned;
    private final Interruption interruption;
    private final Map<String, String> text = new LinkedHashMap<>();
    private final Map<String, Object> objects = new LinkedHashMap<>();
    private final Map<String, Object> flagsAndPorts = new LinkedHashMap<>();

    ProbeSessionSettings(Session source, Provider provider, boolean pinned, Interruption interruption) {
        this.interruption = interruption;
        this.pinned = pinned;
        protocol = interruption.read(provider::getProtocol);
        type = interruption.read(provider::getType);
        providerClass = interruption.read(provider::getClassName);
        host = SmtpProbeReports.configuredHost(source, protocol, interruption::observe);
        port = SmtpProbeReports.configuredPort(source, protocol, interruption::observe);
        if ("smtp".equals(protocol) || "smtps".equals(protocol)) {
            captureSettings(source.getProperties());
        }
    }

    void reportEndpoint(SmtpConnectionReport.SmtpConnectionReportBuilder report) {
        report.protocol(protocol).host(host).port(port);
    }

    private void captureSettings(Properties source) {
        String prefix = "mail." + protocol;
        for (String suffix : PROBE_TEXT) {
            String key = prefix + suffix;
            text.put(key, interruption.read(() -> source.getProperty(key)));
        }
        for (String suffix : PROBE_OBJECTS) {
            String key = prefix + suffix;
            objects.put(key, interruption.read(() -> source.get(key)));
        }
        for (String suffix : PROBE_SETTINGS) {
            String key = prefix + suffix;
            flagsAndPorts.put(key, ConnectionPropertyValues.visibleValue(source, key, interruption::read));
        }
    }

    /** Accept only an intentional decoration of the captured instance, never an unrelated substitution. */
    void replacing(String key, @Nullable Object original, Object replacement) {
        if (!objects.containsKey(key) || objects.get(key) != original) { throw changed(key); }
        objects.put(key, replacement);
    }

    void verify(Session copy) {
        verifyDestination(copy);
        var properties = copy.getProperties();
        if (pinned) {
            PinnedConnection.verifyTlsSettings(properties, interruption::read);
            if (!(objects.get("mail." + protocol + ".ssl.hostnameverifier") instanceof HostnameVerifier)) {
                throw changed("the relay key check");
            }
        }
        text.forEach((key, expected) -> {
            if (!Objects.equals(expected, interruption.read(() -> properties.getProperty(key)))) { throw changed(key); }
        });
        objects.forEach((key, expected) -> {
            if (expected != interruption.read(() -> properties.get(key))) { throw changed(key); }
        });
        flagsAndPorts.forEach((key, expected) -> requireSameSetting(properties, key, expected));
    }

    private void verifyDestination(Session copy) {
        if (!protocol.equals(interruption.read(() -> copy.getProperty("mail.transport.protocol")))) {
            throw changed("mail.transport.protocol");
        }
        String selector = "mail." + protocol + ".class";
        // An unknown selector can silently fall back to the protocol map in Jakarta Mail.
        if (!providerClass.equals(interruption.read(() -> copy.getProperty(selector)))) { throw changed(selector); }
        final Provider selected;
        try {
            selected = copy.getProvider(protocol);
        } catch (NoSuchProviderException unavailable) {
            throw changed(selector);
        } finally {
            interruption.observe();
        }
        if (type != interruption.read(selected::getType) || !protocol.equals(interruption.read(selected::getProtocol))
                || !providerClass.equals(interruption.read(selected::getClassName))) { throw changed(selector); }
        if (!host.equals(SmtpProbeReports.configuredHost(copy, protocol, interruption::observe))) { throw changed("host"); }
        if (port != SmtpProbeReports.configuredPort(copy, protocol, interruption::observe)) { throw changed("port"); }
    }

    private void requireSameSetting(Properties properties, String key, @Nullable Object expected) {
        Object current = ConnectionPropertyValues.visibleValue(properties, key, interruption::read);
        if (expected == current) { return; }
        if ((expected instanceof Boolean || expected instanceof String) && expected.equals(current)) { return; }
        if (key.endsWith("port")) {
            Integer number = ConnectionPropertyValues.integerValue(expected);
            if (number != null && number.equals(ConnectionPropertyValues.integerValue(current))) { return; }
        }
        throw changed(key);
    }

    private static IllegalArgumentException changed(String key) {
        return new IllegalArgumentException("The private probe Session could not retain " + key + ". "
                + "Check that copying your Session properties preserves the SMTP connection settings.");
    }
}
