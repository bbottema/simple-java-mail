package org.simplejavamail.internal.mailprovider.angus;

import jakarta.mail.Address;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.mailer.spi.DeliveryRecipient;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.internal.configresolution.ConfigurationOrigin;
import org.simplejavamail.internal.configresolution.ConfigurationSetting;
import org.simplejavamail.internal.util.SmtpMailboxes;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Collections.emptySet;
import static java.util.stream.Collectors.joining;

/**
 * Adds recipient DSN parameters at the managed command hook; Angus still owns its RCPT loop, replies and partial-send behavior.
 * Angus builds its exception command strings before this hook, so protocol debug output (not those strings) shows the augmented wire parameters.
 */
final class AngusRecipientCommands {

    private static final String RECIPIENT_COMMAND_PREFIX = "RCPT TO:<";
    // RFC 3461 section 4.2 bounds the entire ORCPT parameter, including "ORCPT=".
    private static final int MAX_ORCPT_LENGTH = 500;
    private final List<Set<NotifyOption>> recipientNotifyOptions;
    private final boolean supportsUtf8RecipientCommands;

    private AngusRecipientCommands(final List<Set<NotifyOption>> recipientNotifyOptions, final boolean supportsUtf8RecipientCommands) {
        this.recipientNotifyOptions = List.copyOf(recipientNotifyOptions);
        this.supportsUtf8RecipientCommands = supportsUtf8RecipientCommands;
    }

    @Nullable
    static AngusRecipientCommands prepare(final SMTPTransport transport, final PreparedMail mail, final boolean supportsDsn)
            throws MailTransportCompatibilityException {
        return prepare(transport, mail, supportsDsn, resolveRecipients(mail.getRecipients()));
    }

    @Nullable
    static AngusRecipientCommands prepare(final SMTPTransport transport, final PreparedMail mail, final boolean supportsDsn,
            final SmtpMailboxes.Resolved resolved) throws MailTransportCompatibilityException {
        final boolean canSetOptions = transport instanceof ManagedAngusTransport && supportsDsn;
        if (!canSetOptions && !mail.getDeliveryEnvelope().hasRecipientNotifyOptions()) {
            return null;
        }
        final Address[] recipients = mail.getRecipients();
        final List<DeliveryRecipient> recipientPolicies = mail.getDeliveryEnvelope().getRecipientOptions();
        validateRecipientPolicyOrder(recipients, recipientPolicies);
        final List<Set<NotifyOption>> options = recipientOptions(resolved, recipientPolicies);
        // A preference attached to an empty group never reaches an RCPT command.
        if (!canSetOptions) {
            if (options.stream().anyMatch(preference -> !preference.isEmpty())) {
                throw unsupportedRecipientNotifications(transport, resolved.addresses());
            }
            return null;
        }
        return new AngusRecipientCommands(options, ((ManagedAngusTransport) transport).supportsUtf8RecipientCommands());
    }

    /** Explicit recipient preferences must be supported; automatic ORCPT is optional and may be omitted instead. */
    private static MailTransportCompatibilityException unsupportedRecipientNotifications(final SMTPTransport transport, final Address[] recipients) {
        if (!(transport instanceof ManagedAngusTransport)) {
            return new MailTransportCompatibilityException("This transport cannot apply recipient-specific delivery-notification settings. "
                    + "They require Simple Java Mail's managed Angus transport; a caller-owned Session can bypass it. "
                    + "Create the Mailer with withSMTPServer(...) without supplying a Session, "
                    + "or remove the recipient-specific settings and use best-effort Email-level settings instead. No message was submitted.",
                    recipients);
        }
        return new MailTransportCompatibilityException("This SMTP connection does not advertise usable DSN support, so your recipient-specific "
                + "notification settings cannot be sent. Use a server with DSN support, or remove the recipient-specific settings "
                + "if sending without those notification requests is acceptable. No message was submitted.", recipients);
    }

    /**
     * Normal preparation already pairs these lists. Reject inconsistent SPI input rather than applying a preference to the wrong recipient.
     * Compare occurrences in order: duplicate addresses may intentionally have different preferences. Never reorder or deduplicate them.
     */
    private static void validateRecipientPolicyOrder(final Address[] recipients, final List<DeliveryRecipient> recipientPolicies)
            throws MailTransportCompatibilityException {
        if (recipientPolicies.isEmpty()) {
            return;
        }
        if (recipientPolicies.size() != recipients.length) {
            throw mismatchedRecipients(recipients);
        }
        for (int index = 0; index < recipients.length; index++) {
            final Address recipient = recipients[index];
            final String address = recipient instanceof InternetAddress ? ((InternetAddress) recipient).getAddress() : recipient.toString();
            if (!recipientPolicies.get(index).getAddress().equals(address)) {
                throw mismatchedRecipients(recipients);
            }
        }
    }

    private static MailTransportCompatibilityException mismatchedRecipients(final Address[] recipients) {
        return new MailTransportCompatibilityException("The prepared recipient settings do not match the delivery recipients. "
                + "If your integration constructs PreparedMail, give DeliveryEnvelope one DeliveryRecipient per entry in PreparedMail.getRecipients(), "
                + "with matching addresses in the same order, including duplicates. Otherwise, please report this as a Simple Java Mail bug. "
                + "No message was submitted.", recipients);
    }

    /** The SPI pairs preferences with the original addresses. Only the transport uses one entry per RCPT. */
    private static List<Set<NotifyOption>> recipientOptions(final SmtpMailboxes.Resolved resolved,
            final List<DeliveryRecipient> recipientPolicies) {
        final List<Set<NotifyOption>> options = new ArrayList<>(resolved.addresses().length);
        for (int index = 0; index < resolved.addresses().length; index++) {
            options.add(recipientPolicies.isEmpty() ? emptySet() : recipientPolicies.get(resolved.sourceIndex(index)).getNotifyOptions());
        }
        return options;
    }

    static SmtpMailboxes.Resolved resolveRecipients(final Address[] addresses) throws MailTransportCompatibilityException {
        try {
            return SmtpMailboxes.resolve(addresses);
        } catch (AddressException invalidGroup) {
            throw unresolvableGroup(addresses);
        }
    }

    private static MailTransportCompatibilityException unresolvableGroup(final Address[] recipients) {
        return new MailTransportCompatibilityException("Cannot resolve the SMTP address group. "
                + "Supply the individual mailboxes. No message was submitted.", recipients);
    }

    String applyToRecipientCommand(final String command, final int recipientIndex) throws MessagingException {
        if (recipientIndex >= recipientNotifyOptions.size()) {
            throw new MessagingException("Angus produced more SMTP recipient commands than expected, so Simple Java Mail stopped this send. "
                    + "Please report this provider-integration problem with your Simple Java Mail and Angus versions.");
        }
        final int addressEnd = requireRecipientAddressEnd(command);
        final String parameters = applyRecipientNotifyOverride(command.substring(addressEnd + 1), recipientNotifyOptions.get(recipientIndex));
        final String originalRecipient = originalRecipientParameter(command.substring(RECIPIENT_COMMAND_PREFIX.length(), addressEnd),
                supportsUtf8RecipientCommands);
        return command.substring(0, addressEnd + 1) + parameters + (originalRecipient == null ? "" : " " + originalRecipient);
    }

    private static int requireRecipientAddressEnd(final String command) throws MessagingException {
        final int addressEnd = command.lastIndexOf('>');
        if (!command.startsWith(RECIPIENT_COMMAND_PREFIX) || addressEnd < RECIPIENT_COMMAND_PREFIX.length()) {
            throw new MessagingException("Angus produced an SMTP recipient command in a format Simple Java Mail cannot safely update. "
                    + "This send was stopped. Please report this provider-integration problem with your Simple Java Mail and Angus versions.");
        }
        return addressEnd;
    }

    /**
     * Angus resolves one Email/Session NOTIFY value before its recipient loop and appends it to every RCPT command.
     * Replace that shared value only for an explicit recipient preference, before the command reaches the connection.
     * An absent preference leaves Angus's fallback unchanged; Angus still owns the loop and response handling.
     */
    private static String applyRecipientNotifyOverride(final String parameters, final Set<NotifyOption> options) {
        final ConfigurationSetting<String> setting = ConfigurationSetting.of("angus.recipient", "notify-parameters");
        final String recipientParameters = options.isEmpty() ? null
                : parameters.replaceFirst("(?i) NOTIFY=[^ ]+", "")
                        + " NOTIFY=" + options.stream().sorted().map(Enum::name).collect(joining(","));
        return AngusConfigurationResolver.resolve(setting, List.of(
                AngusConfigurationResolver.declaration(setting, ConfigurationOrigin.Kind.SUBMITTED, "recipient NOTIFY preference", recipientParameters),
                AngusConfigurationResolver.declaration(setting, ConfigurationOrigin.Kind.DEFAULT, "Angus-selected Email/Session NOTIFY", parameters)))
                .valueOrNull();
    }

    /**
     * RFC 3461 xtext for ASCII mailboxes, RFC 6533 unitext when Angus can send internationalized addresses.
     * Omit automatic metadata if its address cannot be represented safely or its parameter exceeds 500 octets; never truncate an address.
     */
    @Nullable
    static String originalRecipientParameter(final String address, final boolean supportsUtf8RecipientCommands) {
        if (containsUnsafeAddressCharacters(address)) {
            return null;
        }
        final boolean internationalized = address.chars().anyMatch(character -> character > 127);
        if (internationalized && !supportsUtf8RecipientCommands) {
            return null;
        }
        final String parameter = internationalized
                ? "ORCPT=utf-8;" + encodeUnitext(address)
                : "ORCPT=rfc822;" + ManagedAngusTransport.encodeXtext(address);
        return parameter.getBytes(UTF_8).length <= MAX_ORCPT_LENGTH ? parameter : null;
    }

    private static boolean containsUnsafeAddressCharacters(final String address) {
        // codePoints combines valid surrogate pairs; a remaining surrogate means malformed Unicode input.
        return address.codePoints().anyMatch(character -> character < ' ' || character == 127
                || character >= Character.MIN_SURROGATE && character <= Character.MAX_SURROGATE);
    }

    /**
     * RFC 6533 section 3.1 uses Unicode escapes for ORCPT=utf-8, not the byte escapes produced by Angus's xtext encoder.
     * With unsafe characters already rejected, only these four ASCII characters need escaping; preserve native UTF-8.
     */
    private static String encodeUnitext(final String address) {
        // Escape original backslashes first so the escapes introduced afterward are not escaped again.
        return address.replace("\\", "\\x{5C}")
                .replace(" ", "\\x{20}")
                .replace("+", "\\x{2B}")
                .replace("=", "\\x{3D}");
    }
}
