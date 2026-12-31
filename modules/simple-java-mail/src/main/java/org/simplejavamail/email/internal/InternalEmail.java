package org.simplejavamail.email.internal;

import org.simplejavamail.internal.smime.FactorySmimeRuntime;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetHeaders;
import jakarta.mail.internet.MimeMessage;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailInspection;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.config.EmailGovernance;
import org.simplejavamail.api.mailer.spi.ContentRequirement;
import org.simplejavamail.converter.internal.mimemessage.MimeMessageHelper;

import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.UnsupportedEncodingException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * @deprecated for internal use only. This class hides some methods from the public API that are used internally to implement the builder API.
 */
@Deprecated
@EqualsAndHashCode(callSuper = true, exclude = {"defaultsAndOverridesApplied", "submissionRestrictions", "deliveryStatusNotificationRequired", "envelopeOnlyBcc", "publicSubject", "confidentialContentState"})
@SuppressWarnings("DeprecatedIsStillUsed")
public class InternalEmail extends Email {

    private static final long serialVersionUID = 1234567L;

    @Nullable
    private InternalEmail userProvidedEmail;
    private boolean defaultsAndOverridesApplied;
    private SubmissionRestrictions submissionRestrictions = SubmissionRestrictions.none();
    // Older serialized Emails stored these separately. Only readObject reads them.
    @Deprecated private boolean deliveryStatusNotificationRequired;
    @Deprecated private Set<String> envelopeOnlyBcc;
    @NotNull
    private EmailSource emailSource;
    private ConfidentialContentState confidentialContentState;
    private String publicSubject;

    public InternalEmail(@NotNull EmailPopulatingBuilder builder) {
        this(builder, ComposedEmailSource.INSTANCE);
    }

    public InternalEmail(@NotNull final EmailPopulatingBuilder builder, final byte @NotNull [] exactEmlBytes) {
        this(builder, new ExactEmlSource(exactEmlBytes));
    }

    private InternalEmail(@NotNull final EmailPopulatingBuilder builder, @NotNull final EmailSource emailSource) {
        super(builder);
        this.emailSource = emailSource;
        if (builder instanceof InternalEmailPopulatingBuilder) {
            final InternalEmailPopulatingBuilder internal = (InternalEmailPopulatingBuilder) builder;
            this.confidentialContentState = internal.getConfidentialContentState();
            this.submissionRestrictions = internal.getSubmissionRestrictions();
            this.publicSubject = internal.getPublicSubject();
        }
    }

    /** A send can write back a generated ID. Readers choosing an ID also need the inspection from that same instant. */
    public MessageIdentity messageIdentity() {
        synchronized (identityLock) {
            return new MessageIdentity(id, getInspection());
        }
    }

    @Getter
    @RequiredArgsConstructor
    public static final class MessageIdentity {
        @Nullable private final String id;
        private final EmailInspection inspection;
    }

    Map<String, Collection<String>> headersAt(final MessageIdentity identity) {
        return headersForIdentity(identity.id);
    }

    public ConfidentialContentState getConfidentialContentState() {
        return confidentialContentState != null ? confidentialContentState : ConfidentialContentState.none();
    }

    public String getPublicSubject() { return publicSubject; }
    public org.simplejavamail.internal.email.OriginalMessageProtection getOriginalMessageProtection() {
        return getInspection() instanceof org.simplejavamail.internal.email.ReceivedEmailInspection
                ? ((org.simplejavamail.internal.email.ReceivedEmailInspection) getInspection()).getOriginalMessageProtection()
                : org.simplejavamail.internal.email.OriginalMessageProtection.UNKNOWN;
    }
    public boolean isAuthoredHeaderViewUnavailable() {
        return getInspection() instanceof org.simplejavamail.internal.email.ReceivedEmailInspection
                && ((org.simplejavamail.internal.email.ReceivedEmailInspection) getInspection()).isAuthoredHeaderViewUnavailable();
    }

    public java.util.Set<String> getExplicitHeaderNames() { return explicitHeaderNames; }
    public java.util.Set<String> getConfidentialHeaderNames() { return confidentialHeaderNames; }
    public java.util.Set<String> getCapturedReceiptGroups() { return capturedReceiptGroups; }

    @NotNull
    public static InternalEmail requireInternalEmail(@NotNull final Email email) {
        if (!(email instanceof InternalEmail)) {
            throw new IllegalArgumentException("This operation needs an Email created by Simple Java Mail's builder. "
                    + "Create or rebuild the message through mail.emailBuilder() and finish with buildEmail(). "
                    + "Directly constructed Emails and application subclasses are not supported for this operation.");
        }
        return (InternalEmail) email;
    }

    @NotNull
    public Email prepareForConversion(@NotNull final EmailGovernance emailGovernance) {
        return emailSource.prepareForConversion(this, emailGovernance);
    }

    @NotNull
    public Email prepareForSending(@NotNull final EmailGovernance emailGovernance, final boolean clientValidationWarningsOnly) {
        return emailSource.prepareForSending(this, emailGovernance, clientValidationWarningsOnly);
    }

    /** Validates the final governed email without applying ordinary templates a second time. */
    public void validateForSending(@NotNull final EmailGovernance emailGovernance, final boolean clientValidationWarningsOnly) {
        emailSource.validateForSending(this, emailGovernance, clientValidationWarningsOnly);
    }

    @NotNull
    public MimeMessage renderMimeMessage(@NotNull final Session session, final boolean processSecurity)
            throws MessagingException, UnsupportedEncodingException {
        return renderMimeMessage(session, processSecurity, FactorySmimeRuntime.isolated());
    }

    @NotNull
    public MimeMessage renderMimeMessage(@NotNull final Session session, final boolean processSecurity,
            @NotNull final FactorySmimeRuntime smimeRuntime) throws MessagingException, UnsupportedEncodingException {
        return emailSource.renderMimeMessage(this, session, processSecurity, smimeRuntime);
    }

    @NotNull
    public ContentRequirement determineContentRequirement() {
        return emailSource.determineContentRequirement(this);
    }

    public boolean isExactEml() {
        return emailSource instanceof ExactEmlSource;
    }

    /** @see Email#getDeliveryEnvelope() */
    @Override
    @Nullable
    public SmtpDeliveryEnvelope getDeliveryEnvelope() {
        if (!isExactEml()) {
            return null;
        }
        final Recipient sender = getBounceToRecipient();
        return deliveryEnvelope(sender == null ? null : sender.getAddress(), getOverrideReceivers());
    }

    /** Exact input supplies its own addresses. Rehearsal supplies the addresses resolved from the rendered message. */
    @NotNull
    public SmtpDeliveryEnvelope deliveryEnvelope(@Nullable final String sender, final List<Recipient> recipients) {
        final SmtpDeliveryOptions.Builder options = SmtpDeliveryOptions.builder()
                .withDeliveryStatusNotification(getDeliveryStatusNotification());
        if (isTlsRequiredForOnwardDelivery()) {
            options.withTlsRequiredForOnwardDelivery();
        }
        if (getSendingToAcceptedRecipients() != null) {
            options.withSendingToAcceptedRecipients(getSendingToAcceptedRecipients());
        }
        final SmtpDeliveryEnvelope.Builder envelope = SmtpDeliveryEnvelope.builder()
                .withRecipients(recipients)
                .withSmtpDeliveryOptions(options.build())
                .withDeliveryStatusNotificationRequired(isDeliveryStatusNotificationRequired());
        if (sender != null) {
            envelope.withSender(sender);
        }
        return envelope.build();
    }

    public SubmissionRestrictions getSubmissionRestrictions() {
        return submissionRestrictions;
    }

    public Set<String> getEnvelopeOnlyBcc() {
        return submissionRestrictions.envelopeOnlyBcc();
    }

    /** Detached original headers for lock verification; stops before the body without copying or changing the preserved bytes. */
    @NotNull
    public InternetHeaders readExactHeaders() throws MessagingException {
        if (!isExactEml()) {
            throw new IllegalStateException("Only exact EML has preserved original headers to inspect");
        }
        return ((ExactEmlSource) emailSource).readHeaders();
    }

    /** A probe and a send must interpret the original From header using the same destination settings. */
    @Nullable
    public String messageFrom(final Session session) throws MessagingException {
        if (isExactEml()) {
            return ((ExactEmlSource) emailSource).readSender(session);
        }
        return MimeMessageHelper.resolveFromHeader(this, session);
    }

    /** Copies resolved envelope metadata without replacing the source that owns preserved MIME bytes. */
    public InternalEmail copyPreservingSource(@NotNull final EmailPopulatingBuilder builder) {
        final InternalEmail copy = new InternalEmail(builder, emailSource);
        copy.userProvidedEmail = userProvidedEmail;
        return copy;
    }

    /** @see Email#isDeliveryStatusNotificationRequired() */
    @Override
    public boolean isDeliveryStatusNotificationRequired() {
        return submissionRestrictions.requiresNotification();
    }

    /**
     * Restores the composed strategy for Emails serialized before source strategies were introduced.
     */
    private void readObject(final ObjectInputStream input) throws IOException, ClassNotFoundException {
        input.defaultReadObject();
        if (submissionRestrictions == null) {
            submissionRestrictions = SubmissionRestrictions.fromLegacyFields(deliveryStatusNotificationRequired,
                    envelopeOnlyBcc == null ? Set.of() : envelopeOnlyBcc);
            deliveryStatusNotificationRequired = false;
            envelopeOnlyBcc = null;
        }
        if (emailSource == null) {
            emailSource = ComposedEmailSource.INSTANCE;
        }
    }

    /**
     * @deprecated Don't use this method. This method is used internally to set the reference to the original email when a copy is made to which all defaults and overrides
     * are applied. When sending the email, however, we still need a reference to the original email to be able to update the message id. userProvidedEmail can be set to
     * null in some junit tests.
     */
    public void setUserProvidedEmail(@Nullable final Email userProvidedEmail) {
        this.userProvidedEmail = userProvidedEmail == null ? null : requireInternalEmail(userProvidedEmail);
    }

    /**
     * @deprecated Don't use this method, refer to {@link EmailPopulatingBuilder#fixingMessageId(String)} instead. This method is used internally to
     * update the message id once a mail has been sent.
     */
    public void updateId(@NotNull final String id) {
        synchronized (identityLock) {
            if (!id.equals(this.id)) {
                recordGeneratedMessageId();
                this.id = id;
            }
        }
        // Never hold one Email's lock while updating another.
        if (this.userProvidedEmail != null) {
            this.userProvidedEmail.updateId(id);
        }
    }

    public void markAsDefaultsAndOverridesApplied() {
        this.defaultsAndOverridesApplied = true;
    }

    public void verifyDefaultsAndOverridesApplied() {
        if (!defaultsAndOverridesApplied) {
            throw new IllegalStateException("Email was not marked as complete. This is a bug in Simple Java Mail. Please report this issue.");
        }
    }
}
