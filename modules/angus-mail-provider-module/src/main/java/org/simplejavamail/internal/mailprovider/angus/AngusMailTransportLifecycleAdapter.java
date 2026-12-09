package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.spi.MailTransportProgress;
import org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.api.internal.authenticatedsockssupport.common.AuthenticatedSocksSocketProvider;
import org.simplejavamail.internal.util.AuthenticatedSocksSessionConfiguration;

import java.util.Optional;
import java.util.Properties;

import static org.simplejavamail.api.mailer.MailerGenericBuilder.DEFAULT_SMTP_PIPELINING;

/** Installs owned Angus resources and protocol handling; application factories retain their TLS decisions. */
public final class AngusMailTransportLifecycleAdapter implements MailTransportLifecycleAdapter, AuthenticatedSocksSessionConfiguration {

    /** @see MailTransportLifecycleAdapter#supportsProvider(Provider) */
    @Override
    public boolean supportsProvider(@NotNull final Provider provider) {
        return provider.getClassName().equals("org.eclipse.angus.mail.smtp.SMTPTransport")
                || provider.getClassName().equals("org.eclipse.angus.mail.smtp.SMTPSSLTransport")
                || provider.getClassName().equals(ManagedAngusTransport.class.getName());
    }

    @Override
    public boolean supportsDirectAuthenticatedSocks(final Provider provider) {
        final String protocol = provider.getProtocol();
        final String className = provider.getClassName();
        final boolean standardProtocol = protocol.equals("smtp") || protocol.equals("smtps");
        return provider.getType() == Provider.Type.TRANSPORT && standardProtocol
                && (className.equals(ManagedAngusTransport.class.getName())
                || protocol.equals("smtp") && className.equals("org.eclipse.angus.mail.smtp.SMTPTransport")
                || protocol.equals("smtps") && className.equals("org.eclipse.angus.mail.smtp.SMTPSSLTransport"))
                && AngusTransportSocketSupport.isSupported();
    }

    @Override
    public void configureAuthenticatedSocks(final Session session, final String protocol, final AuthenticatedSocksSocketProvider provider) {
        final String prefix = "mail." + protocol;
        AngusSocketFactories.configureAuthenticatedSocks(session.getProperties(), prefix, provider);
    }

    /** @see MailTransportLifecycleAdapter#configureOwnedSession(Session, String) */
    @Override
    public void configureOwnedSession(@NotNull final Session session, @NotNull final String protocol) {
        final String prefix = "mail." + protocol;
        final Properties properties = session.getProperties();
        // Initialize once, before MIME or transports exist. Protocol handling does not require ownership of the application's socket factory.
        // containsKey preserves explicit Boolean values; getProperty also sees inherited defaults.
        if (!properties.containsKey("mail.mime.allowutf8") && properties.getProperty("mail.mime.allowutf8") == null) {
            properties.setProperty("mail.mime.allowutf8", "true");
        }
        if ("smtp".equals(protocol) || "smtps".equals(protocol)) {
            final String pipelining = ("smtps".equals(protocol) ? TransportStrategy.SMTPS : TransportStrategy.SMTP).propertyNamePipelining();
            if (!properties.containsKey(pipelining) && properties.getProperty(pipelining) == null) {
                properties.setProperty(pipelining, Boolean.toString(DEFAULT_SMTP_PIPELINING));
            }
        }
        AngusSocketFactories.configure(properties, prefix, MailTransportLifecycleResolver.ownedSocksEndpoint(session, protocol));
        AngusWriteTimeoutScheduler.configure(properties, prefix);
        final Provider provider = new Provider(Provider.Type.TRANSPORT, protocol,
                ManagedAngusTransport.class.getName(), "Simple Java Mail", null);
        session.addProvider(provider);
        try {
            session.setProvider(provider);
        } catch (NoSuchProviderException failure) {
            throw new IllegalStateException("Couldn't select transport '" + provider.getClassName() + "' for protocol '" + protocol
                    + "' after registering it. Please report this with the cause and your Simple Java Mail, Jakarta Mail and Angus versions.", failure);
        }
    }

    /** @see MailTransportLifecycleAdapter#createAbortAction(Transport) */
    @Override
    @NotNull
    public Optional<Runnable> createAbortAction(@NotNull final Transport transport) {
        if (transport instanceof ManagedAngusTransport && ((ManagedAngusTransport) transport).hasTrackedSocketConfiguration()) {
            return Optional.of(((ManagedAngusTransport) transport)::abortConnection);
        }
        return Optional.empty();
    }

    /** @see MailTransportLifecycleAdapter#observeConnectionSetup(Transport, MailTransportProgress) */
    @Override
    @Nullable
    public ConnectionProgressRegistration observeConnectionSetup(@NotNull final Transport transport, @NotNull final MailTransportProgress progress) {
        return transport instanceof ManagedAngusTransport ? ((ManagedAngusTransport) transport).observeConnectionSetup(progress) : null;
    }
}
