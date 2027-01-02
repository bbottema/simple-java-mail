package org.simplejavamail.mailer.internal;

import org.simplejavamail.internal.smime.FactorySmimeRuntime;

import org.simplejavamail.api.mailer.MailFailureKind;

import jakarta.mail.Address;
import jakarta.mail.Message.RecipientType;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.EqualsAndHashCode;
import lombok.ToString;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.EmailTooBigException;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.spi.DeliveryEnvelope;
import org.simplejavamail.api.mailer.spi.DeliveryRecipient;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.email.internal.InternalEmail;
import org.simplejavamail.email.internal.SubmissionRestrictions;
import org.simplejavamail.converter.internal.mimemessage.ConfidentialContentGuard;
import org.simplejavamail.internal.util.FinalizedMimeMessage;
import org.simplejavamail.internal.util.SmtpMailboxes;
import org.simplejavamail.mailer.internal.util.SessionLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import static java.lang.String.format;
import static java.util.Collections.emptyList;
import static org.simplejavamail.internal.util.InterruptedIoGuard.rethrowIfInterrupted;
import static org.simplejavamail.internal.util.MiscUtil.asInternetAddress;
import static org.simplejavamail.internal.util.MiscUtil.asInternetAddresses;
import static org.simplejavamail.mailer.internal.MailerException.INVALID_ENCODING;
import static org.simplejavamail.mailer.internal.util.MailboxAddressMapper.requireMailboxAddresses;

/**
 * So this is getting a bit complicated now, but the idea is that the email to mime message conversion is encapsulated in a closure,
 * so it can be invoked independently when sending the email through a specific Session instance later on. This is important, because
 * in case of the batch-module, we cannot know which Session will be picked for the actual sending, so we need to be able to convert the
 * email to a mime message at the time of sending using Transport, not at the time of sending in the entry MailerImpl. This guarantees
 * that both the operational connection and the emails being sent through a specific SMTP server are managed by the Mailer responsible
 * for this SMTP server configuration (data being email defaults/overrides defined on Mailer level).
 */
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder(access = AccessLevel.PRIVATE)
@EqualsAndHashCode
@ToString
public class SessionBasedEmailToMimeMessageConverter {

    private static final Logger LOGGER = LoggerFactory.getLogger(MailerImpl.class);

    static final String MIMEMESSAGE_CONVERTER_KEY = "SESSION_BASED_EMAIL_TO_MIME_MESSAGE_CONVERTER_KEY";

    private final Session session;
    private final boolean legacySmtpContentSupportEnabled;
    private final boolean transportModeLoggingOnly;
    private final EmailGovernance emailGovernance;
    @Nullable
    private final LockedSmtpConfiguration lockedSmtpConfiguration;

    public SessionBasedEmailToMimeMessageConverter(final Session session, final OperationalConfig operationalConfig, final EmailGovernance emailGovernance) {
        this(session, operationalConfig, emailGovernance, null);
    }

    public SessionBasedEmailToMimeMessageConverter(final Session session, final OperationalConfig operationalConfig,
            final EmailGovernance emailGovernance, @Nullable final LockedSmtpConfiguration lockedSmtpConfiguration) {
        this.session = session;
        this.legacySmtpContentSupportEnabled = operationalConfig.isLegacySmtpContentSupportEnabled();
        this.transportModeLoggingOnly = operationalConfig.isTransportModeLoggingOnly();
        this.emailGovernance = emailGovernance;
        this.lockedSmtpConfiguration = lockedSmtpConfiguration;
    }

    /** Preparation needs MIME policy and governance, without an executor-bearing operational configuration. */
    static SessionBasedEmailToMimeMessageConverter forPreparation(final Session session, final EmailGovernance governance,
            final boolean legacySmtpContentSupportEnabled) {
        return builder().session(session).emailGovernance(governance)
                .legacySmtpContentSupportEnabled(legacySmtpContentSupportEnabled).transportModeLoggingOnly(false).build();
    }

    public static void primeSession(Session session, OperationalConfig operationalConfig, EmailGovernance emailGovernance) {
        session.getProperties().put(MIMEMESSAGE_CONVERTER_KEY,
                new SessionBasedEmailToMimeMessageConverter(session, operationalConfig, emailGovernance));
    }

    static void primeSession(final Session session, final OperationalConfig operationalConfig, final EmailGovernance emailGovernance,
            final LockedSmtpConfiguration lockedSmtpConfiguration) {
        session.getProperties().put(MIMEMESSAGE_CONVERTER_KEY,
                new SessionBasedEmailToMimeMessageConverter(session, operationalConfig, emailGovernance, lockedSmtpConfiguration));
    }

    /** A caller-owned Session must not silently replace the owner used to check another Mailer's locks. */
    static void verifySessionCanBeConfigured(final Session session, final boolean incomingLocks) {
        final SessionBasedEmailToMimeMessageConverter existing = context(session);
        if (existing == null) {
            return;
        }
        final boolean existingLocks = existing.lockedSmtpConfiguration != null && existing.lockedSmtpConfiguration.hasLocks();
        if (incomingLocks || existingLocks) {
            final String affectedMailer = incomingLocks && existingLocks ? "Both Mailers have locked configuration "
                    : incomingLocks ? "The Mailer you are building has locked configuration " : "The existing Mailer has locked configuration ";
            throw new IllegalArgumentException("You supplied a Session that is already used by another Mailer. " + affectedMailer
                    + "(settings fixed by simplejavamail.locked.* properties). "
                    + "Building another Mailer around the same Session would replace the retained configuration used to check those locks. "
                    + "Simple Java Mail therefore cannot share this Session between these Mailers. Reuse the existing Mailer, "
                    + "or call this factory's mailerBuilder() without a Session so the new Mailer gets a separate one.");
        }
    }

    static void verifySelectedSession(final Session origin, final Session selected) {
        verifySelectedSession(origin, selected, SessionPropertyReader.DIRECT);
    }

    static void verifySelectedSession(final Session origin, final Session selected, final SessionPropertyReader reader) {
        final SessionBasedEmailToMimeMessageConverter owner = reader.read(() -> context(origin));
        final SessionBasedEmailToMimeMessageConverter destination = reader.read(() -> context(selected));
        if (destination != null && destination.lockedSmtpConfiguration != null) {
            destination.lockedSmtpConfiguration.verifySelected(destination.lockedSmtpConfiguration, selected, reader);
        }
        if (owner == null || owner.lockedSmtpConfiguration == null || !owner.lockedSmtpConfiguration.hasLocks()) {
            return;
        }
        if (destination == null || destination.lockedSmtpConfiguration == null) {
            throw new IllegalArgumentException("The Mailer you are sending through has locked settings "
                    + "(values fixed by simplejavamail.locked.* properties), but the Session selected from its pool has no retained Mailer configuration. "
                    + "Simple Java Mail cannot check that connection against this Mailer's locks. "
                    + "Register the participating connections through Simple Java Mail Mailers, "
                    + "or put independently managed connections in a separate pool cluster.");
        }
        owner.lockedSmtpConfiguration.verifySelected(destination.lockedSmtpConfiguration, selected, reader);
    }

    static Email applySelectedMessageLocks(final Session selected, final Email email) {
        final SessionBasedEmailToMimeMessageConverter destination = context(selected);
        return destination != null && destination.emailGovernance instanceof EmailGovernanceImpl
                ? ((EmailGovernanceImpl) destination.emailGovernance).applyLocksToPreparedEmail(email) : email;
    }

    private static SessionBasedEmailToMimeMessageConverter context(final Session session) {
        return (SessionBasedEmailToMimeMessageConverter) session.getProperties().get(MIMEMESSAGE_CONVERTER_KEY);
    }

    public static void unprimeSession(@NotNull Session session) {
        removeSendingContext(session.getProperties());
    }

    static void removeSendingContext(final Properties properties) {
        final Object context = properties.remove(MIMEMESSAGE_CONVERTER_KEY);
        if (context instanceof SessionBasedEmailToMimeMessageConverter) {
            final LockedSmtpConfiguration destination = ((SessionBasedEmailToMimeMessageConverter) context).lockedSmtpConfiguration;
            if (destination != null) { destination.detachPinning(properties); }
        }
    }

    @NotNull
    public static MimeMessage convertAndLogMimeMessage(Session session, final Email email) throws MessagingException {
        try {
            val mimeMessageConverter = (SessionBasedEmailToMimeMessageConverter) session.getProperties().get(MIMEMESSAGE_CONVERTER_KEY);
            val mimeMessage = mimeMessageConverter.convertAndLogMimeMessage(email, selectedRuntime(session));
            mimeMessageConverter.validateMaximumEmailSize(mimeMessage);
            return mimeMessage;
        } catch (MessagingException failure) {
            throw new MailerException(MailFailureKind.PREPARATION,
                    "Unable to prepare the email's MIME content; check its content, encoding and attachment sources.", failure);
        }
    }

    @NotNull
    MailRehearsal rehearseMimeMessage(final Email email, final boolean processSecurityAndValidateSize, final FactorySmimeRuntime smimeRuntime)
            throws MessagingException {
        if (!processSecurityAndValidateSize) ConfidentialContentGuard.verifyBasePreview(email);
        val mimeMessage = convertMimeMessage(email, session, processSecurityAndValidateSize, smimeRuntime);
        ConfidentialContentGuard.verifyFinalOutput(email, mimeMessage, false);
        final byte[] emlBytes = serializeMimeMessage(mimeMessage);
        if (processSecurityAndValidateSize) {
            validateMaximumEmailSize(emlBytes.length);
        }
        final PreparedMail preparedMail = prepareMail(email, mimeMessage);
        final Address[] recipients = preparedMail.getRecipients();
        // The typed envelope expands groups together with their preferences. Mixed destinations only have the address view.
        final boolean mixedDestinations = hasNonSmtpRecipients(recipients);
        return MailRehearsalImpl.builder()
            .effectiveEmail(email)
            .emlBytes(emlBytes)
            .emailId(mimeMessage.getMessageID())
            .envelopeSender(preparedMail.getDeliveryEnvelope().getEnvelopeFrom())
            .envelopeRecipients(requireMailboxAddresses(mixedDestinations ? SmtpMailboxes.expand(recipients) : recipients))
            .nonSmtpRecipients(mixedDestinations)
            .recipientOptions(preparedMail.getDeliveryEnvelope().getRecipientOptions())
            .maximumEmailSize(emailGovernance.getMaximumEmailSize())
            .fullRehearsal(processSecurityAndValidateSize)
            .build();
    }

    @NotNull
    public static PreparedMail convertAndLogPreparedMail(Session session, final Email email) throws MessagingException {
        final MimeMessage mimeMessage = convertAndLogMimeMessage(session, email);
        final SessionBasedEmailToMimeMessageConverter converter =
                (SessionBasedEmailToMimeMessageConverter) session.getProperties().get(MIMEMESSAGE_CONVERTER_KEY);
        return converter.prepareMail(email, mimeMessage);
    }

    /** Rehearsal and sending share local envelope validation; only the provider can check negotiated server capabilities. */
    @NotNull
    private PreparedMail prepareMail(final Email email, final MimeMessage mimeMessage) throws MessagingException {
        final Address[] recipients = resolveEnvelopeRecipients(email, mimeMessage);
        return PreparedMail.builder()
            .withMimeMessage(mimeMessage)
            .withRecipients(recipients)
            .withDeliveryEnvelope(DeliveryEnvelope.builder()
                .withEnvelopeFrom(resolveEnvelopeSender(email))
                .withDeliveryStatusNotification(email.getDeliveryStatusNotification())
                .withRecipientOptions(resolveDeliveryRecipients(email, recipients))
                .withTlsRequiredForOnwardDelivery(email.isTlsRequiredForOnwardDelivery())
                .withDeliveryStatusNotificationRequired(email.isDeliveryStatusNotificationRequired())
                .withSendingToAcceptedRecipients(email.getSendingToAcceptedRecipients())
                .build())
            .withContentRequirement(InternalEmail.requireInternalEmail(email).determineContentRequirement())
            .withLegacySmtpContentSupportEnabled(legacySmtpContentSupportEnabled)
            .build();
    }

    /** Duplicate recipient occurrences remain distinct and follow the exact order used for SMTP RCPT commands. */
    private static List<DeliveryRecipient> resolveDeliveryRecipients(final Email email, final Address[] envelopeRecipients)
            throws MessagingException {
        final List<Recipient> emailRecipients = emailRecipientsInEnvelopeOrder(email);
        if (!hasRecipientNotificationPreferences(emailRecipients)) {
            // Providers still need unambiguous groups when no per-recipient preferences were supplied.
            for (Address recipient : envelopeRecipients) {
                SmtpMailboxes.groupMembers(recipient);
            }
            return emptyList();
        }
        requireMatchingRecipientOccurrences(emailRecipients, envelopeRecipients);
        return bindNotificationPreferencesToEnvelope(emailRecipients, envelopeRecipients);
    }

    /** Jakarta Mail returns header recipients in TO, CC, BCC order; explicit envelope overrides retain their caller order. */
    static List<Recipient> emailRecipientsInEnvelopeOrder(final Email email) {
        if (!email.getOverrideReceivers().isEmpty()) {
            return new ArrayList<>(email.getOverrideReceivers());
        }
        final List<Recipient> recipients = new ArrayList<>();
        for (final RecipientType type : new RecipientType[]{RecipientType.TO, RecipientType.CC, RecipientType.BCC}) {
            for (final Recipient recipient : email.getRecipients()) {
                if (type.equals(recipient.getType())) {
                    recipients.add(recipient);
                }
            }
        }
        return recipients;
    }

    private static boolean hasRecipientNotificationPreferences(final List<Recipient> emailRecipients) {
        return emailRecipients.stream().anyMatch(recipient -> !recipient.getDeliveryStatusNotificationNotifyOptions().isEmpty());
    }

    private static void requireMatchingRecipientOccurrences(final List<Recipient> emailRecipients, final Address[] envelopeRecipients)
            throws MailTransportCompatibilityException {
        if (emailRecipients.size() != envelopeRecipients.length) {
            throw new MailTransportCompatibilityException("The final SMTP recipient list has " + envelopeRecipients.length
                    + " entries, but the Email recipient list has " + emailRecipients.size()
                    + ". Simple Java Mail cannot safely match the per-recipient notification settings. "
                    + "Use SMTP mailbox recipients and remove non-SMTP destinations such as Newsgroups, "
                    + "or use withOverrideReceivers(...) to set a separate SMTP delivery list. No message was submitted.", envelopeRecipients);
        }
    }

    private static List<DeliveryRecipient> bindNotificationPreferencesToEnvelope(final List<Recipient> emailRecipients,
            final Address[] envelopeRecipients) throws AddressException {
        final List<DeliveryRecipient> deliveryRecipients = new ArrayList<>();
        for (int index = 0; index < emailRecipients.size(); index++) {
            // Header parsing may normalize mailbox spelling. Bind the policy to the resulting envelope, not the earlier input string.
            final Address address = envelopeRecipients[index];
            final String mailbox = address instanceof InternetAddress ? ((InternetAddress) address).getAddress() : address.toString();
            // Keep the group's position in the SPI list. Only actual mailboxes can require DSN support.
            final InternetAddress[] members = SmtpMailboxes.groupMembers(address);
            deliveryRecipients.add(new DeliveryRecipient(mailbox, members != null && members.length == 0
                    ? emptyList() : emailRecipients.get(index).getDeliveryStatusNotificationNotifyOptions()));
        }
        return deliveryRecipients;
    }

    /** A custom sender can request the same envelope as a rehearsal, using the message already prepared for this call. */
    @NotNull
    public static SmtpDeliveryEnvelope resolveDeliveryEnvelope(final Email email, final MimeMessage message) {
        try {
            return deliveryEnvelope(email, resolveEnvelopeRecipients(email, message));
        } catch (MessagingException failure) {
            rethrowIfInterrupted(failure);
            throw new IllegalArgumentException("Cannot resolve the SMTP delivery envelope. Check the prepared addresses "
                    + "and their notification preferences, or supply explicit delivery addresses with withOverrideReceivers(...).", failure);
        }
    }

    static SmtpDeliveryEnvelope deliveryEnvelope(final Email email, final Address[] recipients) throws MessagingException {
        if (hasNonSmtpRecipients(recipients)) {
            throw new NonSmtpDestination();
        }
        return MailRehearsalImpl.deliveryEnvelope(email, resolveEnvelopeSender(email),
                requireMailboxAddresses(recipients), resolveDeliveryRecipients(email, recipients));
    }

    static final class NonSmtpDestination extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        static final String DESCRIPTION = "The prepared message includes a non-SMTP destination such as a newsgroup (Newsgroups). "
                + "Use withOverrideReceivers(...) to supply the intended SMTP addresses before sending.";

        private NonSmtpDestination() {
            super(DESCRIPTION);
        }
    }

    private static boolean hasNonSmtpRecipients(final Address[] recipients) {
        return Arrays.stream(recipients).anyMatch(address -> !(address instanceof InternetAddress));
    }

    /** Selects only the prepared recipient view, without binding SMTP options or reading content again. */
    @NotNull
    public static Address[] resolveEnvelopeRecipients(@NotNull final Email email, @NotNull final MimeMessage mimeMessage)
            throws MessagingException {
        if (!email.getOverrideReceivers().isEmpty()) {
            return asInternetAddresses(email.getOverrideReceivers(), StandardCharsets.UTF_8).toArray(new Address[0]);
        }
        return resolveHeaderRecipients(email, mimeMessage);
    }

    /** A local header projection and the finished message omit and restore the same private copies. */
    static Address[] resolveHeaderRecipients(final Email email, final MimeMessage mimeMessage) throws MessagingException {
        final InternalEmail governed = InternalEmail.requireInternalEmail(email);
        final Address[] prepared = recipientsOrEmpty(mimeMessage);
        if (governed.getEnvelopeOnlyBcc().isEmpty()) {
            return prepared;
        }
        return restoreHiddenArchives(governed, mimeMessage, prepared);
    }

    /** Protection may have changed a header. Keep the final MIME recipients and insert only the omitted Bcc occurrences. */
    private static Address[] restoreHiddenArchives(final InternalEmail email, final MimeMessage message,
            final Address[] prepared) throws MessagingException {
        final List<Address> envelope = new ArrayList<>(Arrays.asList(prepared));
        final Set<String> hidden = email.getEnvelopeOnlyBcc();
        int position = recipientCount(message, RecipientType.TO) + recipientCount(message, RecipientType.CC);
        final int visibleBcc = recipientCount(message, RecipientType.BCC);
        int consumed = 0;
        for (final Recipient recipient : email.getBccRecipients()) {
            if (hidden.contains(SubmissionRestrictions.mailboxKey(recipient))) {
                // This copy bypassed the MIME header parser that normally removes surrounding whitespace.
                final InternetAddress address = asInternetAddress(recipient, StandardCharsets.UTF_8);
                address.setAddress(address.getAddress().strip());
                envelope.add(position++, address);
            } else if (consumed < visibleBcc) {
                consumed++;
                position++;
            }
        }
        return envelope.toArray(new Address[0]);
    }

    private static int recipientCount(final MimeMessage message, final RecipientType type) throws MessagingException {
        final Address[] recipients = message.getRecipients(type);
        return recipients == null ? 0 : recipients.length;
    }

    @Nullable
    private static String resolveEnvelopeSender(@NotNull final Email email) {
        return email.getBounceToRecipient() == null
                ? null
                : email.getBounceToRecipient().getAddress();
    }

    @NotNull
    private static Address[] recipientsOrEmpty(@NotNull final MimeMessage message) throws MessagingException {
        final Address[] recipients = message.getAllRecipients();
        return recipients == null ? new Address[0] : recipients;
    }

    private static long calculateEmailSize(MimeMessage mimeMessage) throws MessagingException {
        if (mimeMessage instanceof FinalizedMimeMessage) {
            return ((FinalizedMimeMessage) mimeMessage).getSerializedSize();
        }
        final CountingOutputStream counter = new CountingOutputStream();
        try {
            mimeMessage.writeTo(counter);
            return counter.getCount();
        } catch (IOException e) {
            throw new MailerException(MailFailureKind.PREPARATION, "Error trying to calculate email size", e);
        }
    }

    private void validateMaximumEmailSize(final MimeMessage mimeMessage) throws MessagingException {
        if (emailGovernance.getMaximumEmailSize() != null) {
            validateMaximumEmailSize(calculateEmailSize(mimeMessage));
        }
    }

    private void validateMaximumEmailSize(final long emailSize) {
        if (emailGovernance.getMaximumEmailSize() != null && emailSize > emailGovernance.getMaximumEmailSize()) {
            throw new EmailTooBigException(emailSize, emailGovernance.getMaximumEmailSize());
        }
    }

    private static byte @NotNull [] serializeMimeMessage(@NotNull final MimeMessage mimeMessage) throws MessagingException {
        if (mimeMessage instanceof FinalizedMimeMessage) {
            return ((FinalizedMimeMessage) mimeMessage).getSerializedBytes();
        }
        try {
            final ByteArrayOutputStream output = new ByteArrayOutputStream();
            mimeMessage.writeTo(output);
            return output.toByteArray();
        } catch (IOException e) {
            throw new MessagingException("Unable to render the rehearsed email as EML", e);
        }
    }

    private static final class CountingOutputStream extends OutputStream {
        private long count;

        @Override
        public void write(final int value) {
            count++;
        }

        @Override
        public void write(final byte[] bytes, final int offset, final int length) {
            count += length;
        }

        private long getCount() {
            return count;
        }
    }

    @NotNull
    private MimeMessage convertAndLogMimeMessage(final Email email, final FactorySmimeRuntime smimeRuntime) throws MessagingException {
        val message = convertMimeMessage(email, session, true, smimeRuntime);

        SessionLogger.logSession(session, "mail");

        if (message.getMessageID() != null) {
            //noinspection deprecation
            InternalEmail.requireInternalEmail(email).updateId(message.getMessageID());
        }

        logEmail(message, transportModeLoggingOnly, email);
        return message;
    }

    /** Existing Session ownership identifies the actual selected Mailer; capacity is never inferred from raw properties. */
    private static FactorySmimeRuntime selectedRuntime(final Session session) {
        final MailerImpl owner = MailerImpl.selectedOwnerOrNull(session);
        if (owner != null) return owner.smimeRuntime();
        final SessionBasedEmailToMimeMessageConverter converter = context(session);
        return converter != null && converter.emailGovernance instanceof EmailGovernanceImpl
                ? new FactorySmimeRuntime(((EmailGovernanceImpl) converter.emailGovernance).configuration())
                : FactorySmimeRuntime.isolated();
    }

    private static MimeMessage convertMimeMessage(final Email email, final Session session, final boolean processSecurity, final FactorySmimeRuntime smimeRuntime) throws MessagingException {
        try {
            return InternalEmail.requireInternalEmail(email).renderMimeMessage(session, processSecurity, smimeRuntime);
        } catch (UnsupportedEncodingException e) {
            LOGGER.trace("Failed to send email {}\n{}", email.getId(), email);
            throw new MailerException(MailFailureKind.PREPARATION, format(INVALID_ENCODING, email.getId()), e);
        }
    }

    private static void logEmail(final MimeMessage message, final boolean transportModeLoggingOnly, final Email email) throws MessagingException {
        if (transportModeLoggingOnly) {
            if (LOGGER.isInfoEnabled()) {
                LOGGER.info("\n\nEmail: {}\n", email);
                LOGGER.info("\n\nMimeMessage: {}\n", new String(serializeMimeMessage(message), StandardCharsets.UTF_8));
            }
        } else {
            if (LOGGER.isTraceEnabled()) {
                LOGGER.trace("\t\nEmail: {}", email);
                LOGGER.trace("\t\nMimeMessage: {}\n", new String(serializeMimeMessage(message), StandardCharsets.UTF_8));
            }
        }
    }
}
