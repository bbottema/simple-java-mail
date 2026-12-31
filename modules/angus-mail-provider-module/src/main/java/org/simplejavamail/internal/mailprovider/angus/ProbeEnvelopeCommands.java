package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.Address;
import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.internal.util.SmtpProbeReports;

import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.joining;
import static org.simplejavamail.internal.mailprovider.angus.AngusContentNegotiation.containsNonAscii;

/** Prepare only envelope parameters that can be established without reading or uploading a message. */
final class ProbeEnvelopeCommands {
    private final SmtpDeliveryEnvelope envelope;
    private final String sender;
    private final boolean managed;
    @Nullable private final String submitter;
    private final boolean smtpUtf8;
    private final boolean dsn;
    private final DeliveryStatusNotification notification;
    @Nullable private final String returnOption;
    @Nullable private final String defaultNotifications;

    ProbeEnvelopeCommands(final Session session, final AngusProbeTransport transport, final SmtpDeliveryEnvelope envelope,
            @Nullable final String messageFrom, final boolean legacySmtpContentSupport) throws Unavailable {
        this.envelope = envelope;
        final String protocol = session.getProperty("mail.transport.protocol");
        transport.observeInterruption();
        managed = usesManagedTransport(session, protocol);
        transport.observeInterruption();
        sender = resolveSender(session, protocol, envelope.getSender(), messageFrom, transport);
        transport.observeInterruption();
        validateMailboxes();
        submitter = transport.supportsExtension("AUTH") ? AngusContentNegotiation.resolveSubmitter(session, protocol, null) : null;
        transport.observeInterruption();
        smtpUtf8 = resolveUtf8(session, transport, legacySmtpContentSupport);
        transport.observeInterruption();
        dsn = AngusMailTransportAdapter.supportsUsableDsn(transport);
        notification = envelope.getSmtpDeliveryOptions().getDeliveryStatusNotification();
        verifyMailExtension(session, protocol);
        transport.observeInterruption();
        verifyCapabilities(session, protocol, transport);
        transport.observeInterruption();
        // As on a send, a message can override one Session default and inherit the other.
        final String prefix = "mail." + protocol + ".dsn.";
        try {
            returnOption = resolveReturnOption(session.getProperty(prefix + "ret"));
            transport.observeInterruption();
            defaultNotifications = resolveNotifications(session.getProperty(prefix + "notify"));
        } catch (IllegalArgumentException invalid) {
            throw new Unavailable("Check the configured " + prefix + "ret and " + prefix + "notify values.");
        }
    }

    /** The probe itself always has a dedicated transport. Check the provider selected for the actual send. */
    private static boolean usesManagedTransport(final Session session, final String protocol) throws Unavailable {
        try {
            return ManagedAngusTransport.class.getName().equals(session.getProvider(protocol).getClassName());
        } catch (NoSuchProviderException missing) {
            throw new Unavailable("Check the SMTP provider configured for this Session.");
        }
    }

    @Nullable
    private String resolveReturnOption(@Nullable final String configured) {
        if (notification != null && notification.getReturnOption() != null) {
            return notification.getReturnOption().getSmtpValue();
        }
        if (!dsn || configured == null) {
            return null;
        }
        // Angus appends these Session defaults verbatim. Only typed Email settings accept friendly aliases.
        if (!configured.matches("(?i)FULL|HDRS")) {
            throw new IllegalArgumentException("Expected FULL or HDRS");
        }
        return configured;
    }

    @Nullable
    private String resolveNotifications(@Nullable final String configured) {
        if (notification != null && !notification.getNotifyOptions().isEmpty()) {
            return formatNotifications(notification.getNotifyOptions());
        }
        if (!dsn || configured == null) {
            return null;
        }
        final Set<NotifyOption> options = EnumSet.noneOf(NotifyOption.class);
        for (String token : configured.split(",", -1)) {
            if (!token.matches("[a-zA-Z]+") || !options.add(NotifyOption.valueOf(token.toUpperCase(Locale.ROOT)))) {
                throw new IllegalArgumentException("Expected distinct SMTP notification options");
            }
        }
        if (options.contains(NotifyOption.NEVER) && options.size() > 1) {
            throw new IllegalArgumentException("NEVER must stand alone");
        }
        return configured;
    }

    private static String resolveSender(final Session session, final String protocol, final String supplied,
            final String messageFrom, final AngusProbeTransport transport) throws Unavailable {
        if (supplied != null) {
            return supplied;
        }
        final String configured = AngusContentNegotiation.sessionEnvelopeSender(session, protocol);
        transport.observeInterruption();
        if (configured != null) {
            // Angus accepts a complete reverse path in this setting. Validate its single mailbox before adding brackets.
            return configured.startsWith("<") && configured.endsWith(">") ? configured.substring(1, configured.length() - 1) : configured;
        }
        if (messageFrom != null) {
            return messageFrom;
        }
        final String local = session.getProperty("mail.from");
        if (local != null && !local.isBlank()) {
            // The local address is a header-style address. Do not let Jakarta Mail guess one from the machine name.
            validateAddressText(local);
            return parseMailbox(local).getAddress();
        }
        throw new Unavailable(SmtpProbeReports.MISSING_SENDER);
    }

    private void validateMailboxes() throws Unavailable {
        validateMailbox(sender);
        if (envelope.getRecipients().isEmpty()) {
            throw new Unavailable("Supply at least one recipient to check.");
        }
        for (Recipient recipient : envelope.getRecipients()) {
            validateMailbox(recipient.getAddress());
        }
    }

    /** Reject display names, extra parameters and line breaks before any address is written to the connection. */
    private static void validateMailbox(final String address) throws Unavailable {
        validateAddressText(address);
        if (!address.equals(parseMailbox(address).getAddress())) {
            throw invalidMailbox();
        }
    }

    private static void validateAddressText(final String address) throws Unavailable {
        if (address.isBlank() || !UTF_8.newEncoder().canEncode(address) || address.codePoints().anyMatch(Character::isISOControl)) {
            throw invalidMailbox();
        }
    }

    private static InternetAddress parseMailbox(final String address) throws Unavailable {
        try {
            final InternetAddress parsed = new InternetAddress(address, true);
            if (parsed.isGroup()) {
                throw invalidMailbox();
            }
            return parsed;
        } catch (AddressException invalid) {
            throw invalidMailbox();
        }
    }

    private static Unavailable invalidMailbox() {
        return new Unavailable("Supply one valid mailbox per sender and recipient, without display names or control characters.");
    }

    private boolean resolveUtf8(final Session session, final AngusProbeTransport transport,
            final boolean legacySmtpContentSupport) throws Unavailable {
        final boolean negotiated = AngusContentNegotiation.transportAddsSmtpUtf8(transport, session);
        transport.observeInterruption();
        final boolean internationalSubmitter = containsNonAscii(submitter);
        if (internationalSubmitter && (!negotiated || !UTF_8.newEncoder().canEncode(submitter))) {
            throw new Unavailable("Check the configured SMTP submitter. An international submitter requires valid UTF-8 and SMTPUTF8 support.");
        }
        final boolean internationalMailbox = containsNonAscii(sender)
                || envelope.getRecipients().stream().anyMatch(r -> containsNonAscii(r.getAddress()));
        if (internationalMailbox && !negotiated) {
            if (!AngusContentNegotiation.permitsUtf8Content(transport, legacySmtpContentSupport)) {
                throw new Unavailable("This relay does not advertise SMTPUTF8. Use a relay that supports the international address.");
            }
            if (!AngusContentNegotiation.utf8CommandEncodingEnabled(transport, session)) {
                throw new Unavailable("This Session cannot encode the international address. Enable mail.mime.allowutf8 before creating the Mailer.");
            }
        }
        // Legacy permission allows the address alone. Declaring SMTPUTF8 and adding international ORCPT still require negotiation.
        return negotiated && (!managed || internationalSubmitter || internationalMailbox);
    }

    /** Do not forward arbitrary raw parameters or silently test a different envelope. */
    private void verifyMailExtension(final Session session, final String protocol) throws Unavailable {
        final String property = "mail." + protocol + ".mailextension";
        final String extension = session.getProperty(property);
        if (extension == null || extension.isBlank()) {
            return;
        }
        if (notification != null && notification.getEnvelopeId() != null && AngusMailTransportAdapter.containsEnvelopeIdentifier(extension)) {
            throw new Unavailable("The envelope identifier is configured twice. Remove ENVID from " + property + " and keep the fixed identifier.");
        }
        throw new Unavailable("The probe cannot reproduce raw MAIL parameters. Remove " + property + " and use SMTP delivery options.");
    }

    private void verifyCapabilities(final Session session, final String protocol, final AngusProbeTransport transport) throws Unavailable {
        final boolean individualNotifications = envelope.getRecipients().stream()
                .anyMatch(r -> !r.getDeliveryStatusNotificationNotifyOptions().isEmpty());
        if (individualNotifications && !managed) {
            throw new Unavailable("The selected transport cannot apply recipient-specific notifications. "
                    + "Use the managed Angus transport or set shared delivery notifications on the Email.");
        }
        if (!dsn && (individualNotifications || envelope.isDeliveryStatusNotificationRequired()
                || notification != null && notification.getEnvelopeId() != null)) {
            throw new Unavailable("The relay must advertise DSN to check the required delivery notifications.");
        }
        // Angus can still append shared RET and NOTIFY on a malformed DSN advertisement.
        // A successful check without those parameters would test a different envelope.
        if (!dsn && transport.supportsExtension("DSN") && hasSharedDsnOptions(session, protocol, transport)) {
            throw new Unavailable("The relay's DSN advertisement is malformed. The configured delivery notifications cannot be checked reliably.");
        }
        if (envelope.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()) {
            try {
                AngusMailTransportAdapter.verifyRequireTlsConnection(transport, session, protocol, new Address[0], transport::observeInterruption);
            } catch (MailTransportCompatibilityException unavailable) {
                throw new Unavailable("REQUIRETLS needs a verified TLS connection and a relay that advertises REQUIRETLS.");
            }
        }
    }

    private boolean hasSharedDsnOptions(final Session session, final String protocol, final AngusProbeTransport transport) {
        final String prefix = "mail." + protocol + ".dsn.";
        if (notification != null && (notification.getReturnOption() != null || !notification.getNotifyOptions().isEmpty())) {
            return true;
        }
        final String configured = session.getProperty(prefix + "ret");
        transport.observeInterruption();
        return configured != null || session.getProperty(prefix + "notify") != null;
    }

    String sender() { return sender; }

    String mailFrom() {
        final StringBuilder command = new StringBuilder("MAIL FROM:<").append(sender).append('>');
        if (smtpUtf8) {
            command.append(" SMTPUTF8");
        }
        if (dsn && returnOption != null) {
            command.append(" RET=").append(returnOption);
        }
        if (submitter != null) {
            command.append(" AUTH=").append(AngusProbeTransport.encodeSubmitter(submitter, smtpUtf8));
        }
        if (envelope.getSmtpDeliveryOptions().isTlsRequiredForOnwardDelivery()) {
            command.append(" REQUIRETLS");
        }
        if (dsn && notification != null && notification.getEnvelopeId() != null) {
            command.append(" ENVID=").append(ManagedAngusTransport.encodeXtext(notification.getEnvelopeId()));
        }
        return command.toString();
    }

    String rcptTo(final int index) {
        final Recipient recipient = envelope.getRecipients().get(index);
        final String command = "RCPT TO:<" + recipient.getAddress() + ">";
        if (!dsn) {
            return command;
        }
        final Set<NotifyOption> individual = recipient.getDeliveryStatusNotificationNotifyOptions();
        final String options = individual.isEmpty() ? defaultNotifications : formatNotifications(individual);
        final String notify = options == null ? "" : " NOTIFY=" + options;
        final String original = managed ? AngusRecipientCommands.originalRecipientParameter(recipient.getAddress(), smtpUtf8) : null;
        return command + notify + (original == null ? "" : " " + original);
    }

    private static String formatNotifications(final Set<NotifyOption> options) {
        return options.stream().sorted().map(Enum::name).collect(joining(","));
    }

    /** Only safe explanations from local checks can be retained in the report. */
    static final class Unavailable extends Exception {
        private static final long serialVersionUID = 1L;
        Unavailable(final String reason) { super(reason); }
    }
}
