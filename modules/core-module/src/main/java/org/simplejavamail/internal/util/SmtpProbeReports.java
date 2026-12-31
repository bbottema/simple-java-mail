package org.simplejavamail.internal.util;

import jakarta.mail.Session;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;

import java.net.SocketTimeoutException;
import java.time.Instant;
import java.util.List;

/** Shared report initialization and safe failure descriptions; never copies a provider exception message. */
public final class SmtpProbeReports {
    /** The CLI supplies the equivalent option when it renders this built-in diagnostic. */
    public static final String MISSING_SENDER = "Cannot determine the return mailbox. Use withEnvelopeSender(...) or supply an Email with a sender.";

    private SmtpProbeReports() {
    }

    public static SmtpConnectionReport.SmtpConnectionReportBuilder begin(final Session session, final boolean authenticate) {
        return begin(session, authenticate, () -> { });
    }

    /** Each lookup on a supplied Session can run application code, including the fallback lookup. */
    public static SmtpConnectionReport.SmtpConnectionReportBuilder begin(final Session session, final boolean authenticate,
            final Runnable afterLookup) {
        final String protocol = session.getProperty("mail.transport.protocol");
        afterLookup.run();
        if (protocol == null) {
            return SmtpConnectionReport.builder().host("unknown").port(-1).protocol("unknown")
                    .startedAt(Instant.now()).authenticationRequested(authenticate).warnings(List.of());
        }
        return SmtpConnectionReport.builder().host(configuredHost(session, protocol, afterLookup))
                .port(configuredPort(session, protocol, afterLookup)).protocol(protocol)
                .startedAt(Instant.now()).authenticationRequested(authenticate).warnings(List.of());
    }

    /** Resolve the same logical relay for route previews and connection reports. */
    public static String configuredHost(final Session session, final String protocol, final Runnable afterLookup) {
        final String host = session.getProperty("mail." + protocol + ".host");
        afterLookup.run();
        if (host != null) {
            return host;
        }
        final String fallback = session.getProperties().getProperty("mail.host", "localhost");
        afterLookup.run();
        return fallback;
    }

    /** Use the provider's default port only for protocols with a known default. */
    public static int configuredPort(final Session session, final String protocol, final Runnable afterLookup) {
        final Object sslEnabled = setting(session, "mail." + protocol + ".ssl.enable", afterLookup);
        final boolean implicitTls = protocol.equals("smtps") || Boolean.TRUE.equals(sslEnabled) || "true".equalsIgnoreCase(sslEnabled instanceof String ? (String) sslEnabled : null);
        final int defaultPort = protocol.equals("smtp") || protocol.equals("smtps") ? (implicitTls ? 465 : 25) : -1;
        final String propertyName = "mail." + protocol + ".port";
        final Object value = setting(session, propertyName, afterLookup);
        int port = defaultPort;
        if (value instanceof Integer) {
            port = (Integer) value;
        } else if (value instanceof String) {
            final String text = (String) value;
            try {
                port = text.startsWith("0x") ? Integer.parseInt(text.substring(2), 16) : Integer.parseInt(text);
            } catch (NumberFormatException invalidPort) {
                // Retain the protocol default for a value Angus cannot interpret.
            }
        }
        return port == -1 ? defaultPort : port;
    }

    /** Like Angus PropUtil, a direct opaque value masks inherited String defaults. */
    private static Object setting(final Session session, final String name, final Runnable afterLookup) {
        final Object direct = session.getProperties().get(name);
        afterLookup.run();
        if (direct != null) {
            return direct;
        }
        final String inherited = session.getProperty(name);
        afterLookup.run();
        return inherited;
    }

    public static String describeFailure(final SmtpConnectionPhase phase, final Throwable failure) {
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof SocketTimeoutException) {
                return "The connection timed out during " + phase + ". Check the endpoint and proxy, and the configured connection/read timeouts.";
            }
        }
        switch (phase) {
            case AUTHENTICATION: return "Authentication did not complete. Check the credentials or token provider and the server's advertised AUTH mechanisms.";
            case STARTTLS: return "STARTTLS did not complete. Check whether the server offers TLS, its certificate and hostname, and your trust settings.";
            case GREETING: return "The server did not provide an accepted SMTP greeting. Check the endpoint, port and SMTP versus implicit-TLS configuration.";
            case EHLO: return "SMTP capability discovery failed. Check the server's EHLO/HELO support and the connection's TLS settings.";
            case CLOSE: return "The dedicated probe connection could not close normally. The earlier connection facts are retained.";
            case CONNECT: return "Could not open the SMTP connection. Check the host, port, proxy and, for implicit TLS, the certificate and trust settings.";
            default: return "Could not prepare the SMTP probe. Check the selected provider and the Session's connection settings.";
        }
    }
}
