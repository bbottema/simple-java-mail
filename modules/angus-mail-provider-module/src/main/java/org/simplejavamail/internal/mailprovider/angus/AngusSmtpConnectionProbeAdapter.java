package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.spi.SmtpConnectionProbeAdapter;
import org.simplejavamail.internal.util.ProbeSessionSetup;

import java.util.Properties;

/** Uses a dedicated Angus subclass to observe connection setup without changing the transport used for sending. */
public final class AngusSmtpConnectionProbeAdapter implements SmtpConnectionProbeAdapter {
    /** @see SmtpConnectionProbeAdapter#supportsProvider(Provider) */
    @Override
    public boolean supportsProvider(@NotNull final Provider provider) {
        return AngusMailTransportLifecycleAdapter.usesStandardSmtpTransport(provider);
    }

    /** @see SmtpConnectionProbeAdapter#probe(Session, boolean, Connector) */
    @Override
    @NotNull
    public SmtpConnectionReport probe(@NotNull final Session session, final boolean authenticate, @NotNull final Connector connector) {
        try (var interruption = ProbeInterruption.attach(connector)) {
            final AngusProbeTransport transport = createTransport(session, authenticate, interruption);
            try {
                transport.connectForProbe(connector);
            } catch (MessagingException | RuntimeException failure) {
                transport.recordFailure(failure);
            } finally {
                transport.closeProbe();
            }
            return transport.report();
        }
    }

    /** @see SmtpConnectionProbeAdapter#supportsServerPublicKeyPinning() */
    @Override public boolean supportsServerPublicKeyPinning() { return AngusVerifierSupport.isSupported(); }

    /** @see SmtpConnectionProbeAdapter#supportsRecipientProbe() */
    @Override public boolean supportsRecipientProbe() { return true; }

    /** @see SmtpConnectionProbeAdapter#probeRecipients */
    @Override
    public SmtpRecipientProbeReport probeRecipients(final Session session, final boolean authenticate, final Connector connector,
            final SmtpDeliveryEnvelope envelope, @Nullable final String messageFrom, final boolean legacySmtpContentSupport) {
        try (var interruption = ProbeInterruption.attach(connector)) {
            final AngusProbeTransport transport = createTransport(session, authenticate, interruption);
            return new AngusRecipientProbe(transport, envelope, legacySmtpContentSupport).check(session, messageFrom, connector);
        }
    }

    private static AngusProbeTransport createTransport(final Session session, final boolean authenticate, final ProbeInterruption interruption) {
        try {
            final Properties properties = session.getProperties();
            final String configured = interruption.read(() -> session.getProperty("mail.transport.protocol"));
            final String protocol = configured == null ? "smtp" : configured;
            final String prefix = "mail." + protocol;
            isolateSocketFactories(properties, prefix, interruption);
            AngusWriteTimeoutScheduler.isolateProbe(properties, prefix, interruption);
            return new AngusProbeTransport(session, protocol, authenticate, interruption);
        } catch (RuntimeException failure) {
            // Neither the connector nor any SMTP command has run yet.
            throw new ProbeSessionSetup.Failure(failure);
        }
    }

    /** Each managed factory needs the probe's settings and its own interruption record. */
    private static void isolateSocketFactories(final Properties properties, final String prefix, final ProbeInterruption interruption) {
        final String ordinary = prefix + ".socketFactory";
        final Object sendFactory = interruption.read(() -> properties.get(ordinary));
        if (sendFactory instanceof AngusSocketFactory) {
            final var rebound = ((AngusSocketFactory) sendFactory).rebind(properties, interruption);
            interruption.replace(properties, ordinary, sendFactory, rebound);
        }
        isolateTlsFactory(properties, ordinary, sendFactory, interruption);
        final String ssl = prefix + ".ssl.socketFactory";
        isolateTlsFactory(properties, ssl, interruption.read(() -> properties.get(ssl)), interruption);
        final String physical = ordinary + ".transport";
        final Object transportFactory = interruption.read(() -> properties.get(physical));
        if (transportFactory instanceof AngusSocketFactory) {
            final var rebound = ((AngusSocketFactory) transportFactory).forProbe(properties, interruption);
            interruption.replace(properties, physical, transportFactory, rebound);
        }
    }

    private static void isolateTlsFactory(final Properties properties, final String key, final Object configured,
            final ProbeInterruption interruption) {
        if (configured instanceof AngusSslSocketFactory) {
            final var privateFactory = ((AngusSslSocketFactory) configured).forProbe(interruption);
            interruption.replace(properties, key, configured, privateFactory);
        }
    }
}
