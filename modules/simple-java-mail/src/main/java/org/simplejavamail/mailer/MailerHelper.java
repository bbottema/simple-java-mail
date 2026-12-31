package org.simplejavamail.mailer;

import com.sanctionco.jmail.EmailValidator;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeUtility;
import lombok.val;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.EmailPopulatingBuilder;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.converter.internal.mimemessage.OutgoingHeaderRoles;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.smime.SmimeMessageProtection;
import org.simplejavamail.mailer.internal.MailerException;
import org.slf4j.Logger;

import java.util.Collection;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static jakarta.mail.Message.RecipientType.TO;
import static java.lang.Boolean.TRUE;
import static java.lang.String.format;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;
import static org.simplejavamail.internal.util.MiscUtil.valueNullOrEmpty;
import static org.slf4j.LoggerFactory.getLogger;

/**
 * If you don't need to actually connect to a server and/or send anything, then this class still provides you with some functionality
 * otherwise triggered only by a {@link org.simplejavamail.api.mailer.Mailer}.
 */
public class MailerHelper {

	private static final Logger LOGGER = getLogger(MailerHelper.class);
	private static final Pattern ENCODED_WORD_PATTERN = Pattern.compile("=\\?[^?\\s]+\\?[bBqQ]\\?[^?\\s]+\\?=");

	/**
	 * Delegates to #validate(Email, EmailValidator) with a null validator.
	 */
	public static void validate(@NotNull final Email email)
			throws MailException {
		validate(email, null);
	}

	/**
	 * Runs completeness, address and CRLF-injection validation against the supplied {@link Email}. If {@code emailValidator} is {@code null},
	 * address-format validation is skipped while encoded-word address protection remains active.
	 *
	 * @see #validateCompleteness(Email)
	 * @see #validateAddresses(Email, EmailValidator)
	 * @see #scanForInjectionAttacks(Email)
	 */
	public static void validate(@NotNull final Email email, @Nullable final EmailValidator emailValidator)
			throws MailException {
		LOGGER.debug("validating email...");

		validateCompleteness(email);
		validateAddresses(email, emailValidator);
		scanForInjectionAttacks(email);

		LOGGER.debug("...no problems found");
	}

	/**
	 * Delegate to #validateLenient(Email, EmailValidator) with a null validator.
	 */
	public static void validateLenient(@NotNull final Email email)
			throws MailException {
		validateLenient(email, null);
	}

	/**
	 * Runs the same completeness, address and CRLF-injection checks as {@link #validate(Email, EmailValidator)}, but logs findings instead of throwing
	 * them to the caller. Warnings omit addresses and message values. To inspect a validation error directly, call
	 * {@link #validate(Email, EmailValidator)} and handle the exception.
	 *
	 * @see #validateCompleteness(Email)
	 * @see #validateAddresses(Email, EmailValidator)
	 * @see #scanForInjectionAttacks(Email) 
	 */
	public static void validateLenient(@NotNull final Email email, @Nullable final EmailValidator emailValidator)
			throws MailException {
		validateWithWarnings(email, emailValidator == null ? null : emailValidator::isValid);
	}

	private static void validateWithWarnings(final Email email, @Nullable final Predicate<String> validator) {
		LOGGER.debug("validating email...");
		try {
			MailerHelper.validateCompleteness(email);
		} catch (MailCompletenessException e) {
			LOGGER.warn("encountered (and ignored) missing field: {}", e.getMessage());
		}
		try {
			checkAddresses(email, validator);
		} catch (MailInvalidAddressException invalidAddress) {
			LOGGER.warn("Ignoring an invalid address. Use strict validation to identify the affected field.");
		}
		try {
			MailerHelper.scanForInjectionAttacks(email);
		} catch (MailSuspiciousCRLFValueException suspiciousValue) {
			LOGGER.warn("Ignoring a suspected CRLF injection. Use strict validation to identify the affected field.");
		}
		LOGGER.debug("...no blocking problems found");
	}

	/**
	 * Checks whether the following RFC 5322 mandatory properties are present:
	 * <ol>
	 *     <li>there are recipients</li>
	 *     <li>if there is a sender</li>
	 * </ol>
	 */
	public static void validateCompleteness(final @NotNull Email email) {
		// check for mandatory values
		if (email.getRecipients().isEmpty()) {
			throw new MailCompletenessException(MailCompletenessException.MISSING_RECIPIENT);
		} else if (email.getFromRecipient() == null) {
			throw new MailCompletenessException(MailCompletenessException.MISSING_SENDER);
		}
	}

	/**
	 * If email validator is provided, checks:
	 * <ol>
	 *     <li>from recipient</li>
	 *     <li>all TO/CC/BCC recipients</li>
	 *     <li>all typed delivery-recipient overrides</li>
	 *     <li>reply-to recipient, if provided</li>
	 *     <li>bounce-to recipient, if provided</li>
	 *     <li>disposition-notification-to recipient, if provided</li>
	 *     <li>return-receipt-to recipient, if provided</li>
	 * </ol>
	 */
	public static void validateAddresses(final @NotNull Email email, final @Nullable EmailValidator emailValidator) {
		checkAddresses(email, emailValidator == null ? null : emailValidator::isValid);
	}

	/**
	 * A draft can have a return mailbox supplied by the probe or the relay configuration.
	 * Observe every return from application validation before another address can consume an interrupt.
	 * @hidden
	 */
	@ApiStatus.Internal
	public static void validateForInspection(final Email draft, @Nullable final EmailValidator validator,
			final boolean warningsOnly, final Runnable observeInterruption) {
		final Predicate<String> observed = validator == null ? null : address -> {
			observeInterruption.run();
			try {
				return validator.isValid(address);
			} finally {
				observeInterruption.run();
			}
		};
		if (warningsOnly) {
			validateWithWarnings(draft, observed);
		} else {
			if (draft.getRecipients().isEmpty()) {
				validateCompleteness(draft);
			}
			checkAddresses(draft, observed);
			scanForInjectionAttacks(draft);
		}
	}

	private static void checkAddresses(final Email email, @Nullable final Predicate<String> emailValidator) {
		rejectEncodedWordAddress(email.getFromRecipient(), MailInvalidAddressException.INVALID_SENDER);
		for (final Recipient recipient : email.getRecipients()) {
			switch (ofNullable(recipient.getType()).orElse(TO).toString()) {
				case "Cc": rejectEncodedWordAddress(recipient, MailInvalidAddressException.INVALID_CC_RECIPIENT); break;
				case "Bcc": rejectEncodedWordAddress(recipient, MailInvalidAddressException.INVALID_BCC_RECIPIENT); break;
				case "To":
				default: rejectEncodedWordAddress(recipient, MailInvalidAddressException.INVALID_TO_RECIPIENT); break;
			}
		}
		for (final Recipient recipient : email.getOverrideReceivers()) {
			rejectEncodedWordAddress(recipient, MailInvalidAddressException.INVALID_OVERRIDE_RECIPIENT);
		}
		for (final Recipient recipient : email.getReplyToRecipients()) {
			rejectEncodedWordAddress(recipient, MailInvalidAddressException.INVALID_REPLYTO);
		}
		rejectEncodedWordAddress(email.getBounceToRecipient(), MailInvalidAddressException.INVALID_BOUNCETO);
		if (TRUE.equals(email.getUseDispositionNotificationTo())) {
			for (final Recipient destination : email.getDispositionNotificationToRecipients()) {
				rejectEncodedWordAddress(destination, MailInvalidAddressException.INVALID_DISPOSITIONNOTIFICATIONTO);
			}
		}
		if (TRUE.equals(email.getUseReturnReceiptTo())) {
			for (final Recipient destination : email.getReturnReceiptToRecipients()) {
				rejectEncodedWordAddress(destination, MailInvalidAddressException.INVALID_RETURNRECEIPTTO);
			}
		}
		if (emailValidator != null) {
			validateAddress(emailValidator, email.getFromRecipient(), MailInvalidAddressException.INVALID_SENDER);
			for (final Recipient recipient : email.getRecipients()) {
				switch (ofNullable(recipient.getType()).orElse(TO).toString()) {
					case "Cc": validateAddress(emailValidator, recipient, MailInvalidAddressException.INVALID_CC_RECIPIENT); break;
					case "Bcc": validateAddress(emailValidator, recipient, MailInvalidAddressException.INVALID_BCC_RECIPIENT); break;
					case "To":
					default: validateAddress(emailValidator, recipient, MailInvalidAddressException.INVALID_TO_RECIPIENT); break;
				}
			}
			for (final Recipient recipient : email.getOverrideReceivers()) {
				validateAddress(emailValidator, recipient, MailInvalidAddressException.INVALID_OVERRIDE_RECIPIENT);
			}
			for (final Recipient recipient : email.getReplyToRecipients()) {
				validateAddress(emailValidator, recipient, MailInvalidAddressException.INVALID_REPLYTO);
			}
			validateAddress(emailValidator, email.getBounceToRecipient(), MailInvalidAddressException.INVALID_BOUNCETO);
			if (TRUE.equals(email.getUseDispositionNotificationTo())) {
				for (final Recipient destination : email.getDispositionNotificationToRecipients()) {
					validateAddress(emailValidator, destination, MailInvalidAddressException.INVALID_DISPOSITIONNOTIFICATIONTO);
				}
			}
			if (TRUE.equals(email.getUseReturnReceiptTo())) {
				for (final Recipient destination : email.getReturnReceiptToRecipients()) {
					validateAddress(emailValidator, destination, MailInvalidAddressException.INVALID_RETURNRECEIPTTO);
				}
			}
		}
	}

	private static void rejectEncodedWordAddress(@Nullable Recipient recipient, @NotNull String errorTemplate) {
		if (recipient != null && ENCODED_WORD_PATTERN.matcher(recipient.getAddress()).find()) {
			throw new MailInvalidAddressException(format(errorTemplate, recipient.getAddress()));
		}
	}

	private static void validateAddress(@NotNull final Predicate<String> emailValidator, @Nullable final Recipient recipient,
			@NotNull final String errorTemplate) {
		if (recipient != null && !emailValidator.test(recipient.getAddress())) {
			throw new MailInvalidAddressException(format(errorTemplate, recipient.getAddress()));
		}
	}

	/**
	 * Checks the following headers for suspicious content (newlines and characters):
	 * <ol>
	 *     <li>subject</li>
	 *     <li>message ID</li>
	 *     <li>generic headers selected for output or explicitly supplied by the caller</li>
	 *     <li>every attachment name, content ID, nested datasource name and description</li>
	 *     <li>every embedded image name, content ID, nested datasource name and description</li>
	 *     <li>from recipient name and address</li>
	 *     <li>every replyTo recipient name and address, if provided</li>
	 *     <li>bounceTo recipient name and address, if provided</li>
	 *     <li>every TO/CC/BCC recipient name and address</li>
	 *     <li>every typed delivery-recipient override name and address</li>
	 *     <li>disposition-notification-to recipient name and address, if provided</li>
	 *     <li>return-receipt-to recipient name and address, if provided</li>
	 * </ol>
	 * Fixed DSN envelope identifiers (ENVID) have separate injection protection: their immutable configuration rejects control characters and
	 * non-ASCII input, and the bundled Angus adapter encodes spaces, plus signs and equals signs before adding the identifier to an SMTP command.
	 * This method does not repeat that validation. Making client-validation findings non-blocking does not disable ENVID validation or encoding.
	 *
	 * @see #scanForInjectionAttack
	 * @see org.simplejavamail.api.email.config.SmtpDeliveryOptions.Builder#fixingEnvelopeId(String)
	 */
	public static void scanForInjectionAttacks(final @NotNull Email email) {
		scanForInjectionAttack(email.getSubject(), "email.subject");
		final String messageId = email.getId();
		scanForInjectionAttack(messageId != null ? MimeUtility.unfold(messageId) : null, "email.header.[Message-ID]");
		for (final Map.Entry<String, Collection<String>> headerEntry : email.getHeaders().entrySet()) {
			if (!OutgoingHeaderRoles.shouldScanGenericHeader(email, headerEntry.getKey())) continue;
			scanForInjectionAttack(headerEntry.getKey(), "email.header.headerName");
			for (final String headerValue : headerEntry.getValue()) {
				scanForInjectionAttack(headerValue != null ? MimeUtility.unfold(headerValue) : "", format("email.header.[%s]", headerEntry.getKey()));
			}
		}
		for (final AttachmentResource attachment : email.getAttachments()) {
			scanForInjectionAttack(attachment.getName(), "email.attachment.name");
			scanForInjectionAttack(attachment.getContentId(), "email.attachment.contentId");
			scanForInjectionAttack(attachment.getDataSource().getName(), "email.attachment.datasource.name");
			scanForInjectionAttack(attachment.getDescription(), "email.attachment.description");
		}
		for (final AttachmentResource embeddedImage : email.getEmbeddedImages()) {
			scanForInjectionAttack(embeddedImage.getName(), "email.embeddedImage.name");
			scanForInjectionAttack(embeddedImage.getContentId(), "email.embeddedImage.contentId");
			scanForInjectionAttack(embeddedImage.getDataSource().getName(), "email.embeddedImage.datasource.name");
			scanForInjectionAttack(embeddedImage.getDescription(), "email.embeddedImage.description");
		}
		if (!valueNullOrEmpty(email.getFromRecipient())) {
			scanForInjectionAttack(email.getFromRecipient().getName(), "email.fromRecipient.name");
			scanForInjectionAttack(email.getFromRecipient().getAddress(), "email.fromRecipient.address");
		}
		for (final Recipient recipient : email.getReplyToRecipients()) {
			scanForInjectionAttack(recipient.getName(), "email.replyToRecipient.name");
			scanForInjectionAttack(recipient.getAddress(), "email.replyToRecipient.address");
		}
		if (!valueNullOrEmpty(email.getBounceToRecipient())) {
			scanForInjectionAttack(email.getBounceToRecipient().getName(), "email.bounceToRecipient.name");
			scanForInjectionAttack(email.getBounceToRecipient().getAddress(), "email.bounceToRecipient.address");
		}
		for (final Recipient destination : email.getDispositionNotificationToRecipients()) {
			scanForInjectionAttack(destination.getName(), "email.dispositionNotificationTo.name");
			scanForInjectionAttack(destination.getAddress(), "email.dispositionNotificationTo.address");
		}
		for (final Recipient destination : email.getReturnReceiptToRecipients()) {
			scanForInjectionAttack(destination.getName(), "email.returnReceiptTo.name");
			scanForInjectionAttack(destination.getAddress(), "email.returnReceiptTo.address");
		}
		for (final Recipient recipient : email.getRecipients()) {
			scanForInjectionAttack(recipient.getName(), "email.recipient.name");
			scanForInjectionAttack(recipient.getAddress(), "email.recipient.address");
		}
		for (final Recipient recipient : email.getOverrideReceivers()) {
			scanForInjectionAttack(recipient.getName(), "email.overrideReceiver.name");
			scanForInjectionAttack(recipient.getAddress(), "email.overrideReceiver.address");
		}
	}

	/**
	 * @param value      Value checked for suspicious newline characters "\n", "\r" and the URL-encoded newline "%0A" (as acknowledged by SMTP servers).
	 * @param valueLabel The name of the field being checked, used for reporting exceptions.
	 *
	 * @see <a href="https://web.archive.org/web/20160331233647/http://www.cakesolutions.net/teamblogs/2008/05/08/email-header-injection-security">Email Header Injection security</a>
	 * @see <a href="https://security.stackexchange.com/a/54100/110048">StackExchange - What threats come from CRLF in email generation?</a>
	 * @see <a href="https://archive.ph/NuETu">OWASP - Testing for IMAP SMTP Injection</a>
	 * @see <a href="https://archive.ph/uReuD">CWE-93: Improper Neutralization of CRLF Sequences ('CRLF Injection')</a>
	 */
	public static void scanForInjectionAttack(final @Nullable String value, final String valueLabel) {
		if (value != null && (value.contains("\n") || value.contains("\r") || value.contains("%0A"))) {
			final String s = value.replaceAll("\n", "\\\\n").replaceAll("\r", "\\\\r");
			throw new MailSuspiciousCRLFValueException(format(MailSuspiciousCRLFValueException.INJECTION_SUSPECTED, valueLabel, s));
		}
	}

	/**
	 * Finalizes and signs the supplied MIME message using the Email's DKIM configuration and From identity.
	 * Signing completes during this call. The returned message retains the finalized signed bytes for repeated writes;
	 * send or write that returned value, because the supplied message does not receive the DKIM signature.
	 * The Email supplies already selected signing choices, without applying Mailer defaults or overrides.
	 * The optional DKIM module must be available on the runtime classpath.
	 *
	 * @param messageToSign The MIME message to finalize and sign.
	 * @param emailContainingSigningDetails The Email containing the DKIM configuration and From identity.
	 * @return A new message retaining the finalized signed bytes.
	 * @see org.simplejavamail.internal.modules.DKIMModule#signMessageWithDKIM(Email, MimeMessage, DkimConfig, Recipient)
	 */
	@SuppressWarnings("unused")
	public static MimeMessage signMessageWithDKIM(@NotNull final MimeMessage messageToSign, @NotNull final Email emailContainingSigningDetails) {
		val dkimConfig = requireNonNull(emailContainingSigningDetails.getDkimConfig(), "email.dkimConfig");
		val fromRecipient = requireNonNull(emailContainingSigningDetails.getFromRecipient(), "email.fromRecipient");
		return ModuleLoader.loadDKIMModule().signMessageWithDKIM(emailContainingSigningDetails, messageToSign, dkimConfig, fromRecipient);
	}

	/**
	 * Depending on the Email configuration, signs and then encrypts message (both steps optional), using the S/MIME module.
	 * The supplied {@code messageToProtect} remains the content and applicable-header input, including application changes;
	 * it is not rebuilt from the Email. Message-ID follows the Email's configured choice as described below.
	 * The Email supplies already selected S/MIME configuration, without applying Mailer
	 * defaults or overrides. This helper does not apply DKIM or OpenPGP choices.
	 * <p>
	 * Signing and encryption are independently optional. Recipient-level TO/CC/BCC certificates trigger encryption and take
	 * precedence over the Email-level certificate, which remains the fallback for recipients without their own certificate.
	 * Encryption algorithms come from the Email-level configuration when present, otherwise the S/MIME module's defaults apply.
	 * Each transformed stage is finalized before further protection, retaining stable bytes for repeated writes.
	 * <p>
	 * For active protection, a nonempty {@link Email#getId()} supplies the result's fixed Message-ID; otherwise a new ID is generated.
	 * An existing Message-ID on {@code messageToProtect} alone does not request reuse. To retain it deliberately, configure
	 * {@link EmailPopulatingBuilder#fixingMessageId(String) fixingMessageId(messageToProtect.getMessageID())} on the Email builder.
	 * Conversion and copying can already carry an ID onto an Email, so a configured value need not come from a direct setter call.
	 * Use {@link EmailPopulatingBuilder#clearId()} on a copied builder when a new identity is intended. Repeated writes retain the finalized result's ID.
	 * <p>
	 * With no S/MIME signing or encryption request, returns the same message instance without reading or finalizing its content
	 * or loading the optional module, including retaining its existing Message-ID. Requested protection requires the S/MIME module on the runtime classpath.
	 *
	 * @return The finalized protected message, or the supplied instance when no S/MIME operation was requested.
	 * @throws MailException With kind {@link MailFailureKind#PREPARATION} if MIME finalization fails; the original cause is retained.
	 *         Missing-module and cryptographic failures retain their existing exception types.
	 * @see org.simplejavamail.internal.modules.SMIMEModule#signMessageWithSmime(Session, Email, MimeMessage, SmimeSigningConfig)
	 * @see org.simplejavamail.internal.modules.SMIMEModule#encryptMessageWithSmime(Session, Email, MimeMessage, SmimeEncryptionConfig)
	 * @see org.simplejavamail.internal.modules.SMIMEModule#encryptMessageWithSmimeForRecipients(Session, Email, MimeMessage, Collection, String, String)
	 */
	@SuppressWarnings("unused")
	public static MimeMessage signAndOrEncryptMessageWithSmime(@NotNull final Session session, @NotNull final MimeMessage messageToProtect, @NotNull final Email emailContainingSmimeDetails) {
		try {
			return SmimeMessageProtection.apply(session, messageToProtect, emailContainingSmimeDetails);
		} catch (MessagingException e) {
			throw new MailerException(MailFailureKind.PREPARATION, "Unable to finalize S/MIME protected message", e);
		}
	}
}
