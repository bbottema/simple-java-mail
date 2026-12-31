package org.simplejavamail.api.email;

import org.simplejavamail.internal.email.EmailInspection;
import org.simplejavamail.internal.email.EmailInspectionBuilder;
import java.util.Collections;

import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.email.config.EmailTemplateOptions;
import org.simplejavamail.api.email.config.ContentEncodingConfig;
import jakarta.activation.DataSource;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.DkimConfig;
import org.simplejavamail.api.email.config.OpenPgpEncryptionConfig;
import org.simplejavamail.api.email.config.OpenPgpSigningConfig;
import org.simplejavamail.api.email.config.SmimeEncryptionConfig;
import org.simplejavamail.api.email.config.SmimeSigningConfig;
import org.simplejavamail.api.email.EmailProperty;
import org.simplejavamail.internal.util.MiscUtil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InvalidObjectException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.text.SimpleDateFormat;
import java.time.Instant;
import java.util.Collection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TimeZone;

import static jakarta.mail.Message.RecipientType.BCC;
import static jakarta.mail.Message.RecipientType.CC;
import static jakarta.mail.Message.RecipientType.TO;
import static java.lang.Boolean.TRUE;
import static java.lang.String.format;
import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;
import static java.util.stream.Collectors.toList;
import static org.simplejavamail.internal.config.EmailPropertySerialization.publicSelectors;
import static org.simplejavamail.internal.config.EmailPropertySerialization.serializedSelectors;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;

/**
 * Email message with all necessary data for an effective mailing action, including attachments etc.
 * Exclusively created through the email builder API obtained from a configured {@code SimpleJavaMail} factory.
 * Collection structure and dates are detached from their builder. Stored message collections are unmodifiable;
 * filtered To/Cc/Bcc lists are independent copies whose changes do not affect this Email.
 * A visible recipient with no supplied role is interpreted as To, including when restoring supported older snapshots.
 * This does not change the supplied Recipient or the roles of From, Reply-To and envelope-only recipients.
 * Attachment data sources and forwarded MIME messages remain borrowed: building an Email does not read or freeze their content.
 * Equality compares selected represented message values; see {@link #equals(Object)} for its purpose and limits.
 *
 * <h2>Java serialization</h2>
 * Since 9.2.0, Java serialization produces a send-ready snapshot. Attachment and embedded-image data is read into
 * byte-backed resources; a forwarded {@link MimeMessage} is stored in RFC 822 form; and {@link SmimeSigningConfig} is retained. Since 10.0.0,
 * {@link OpenPgpSigningConfig} and {@link OpenPgpEncryptionConfig} are retained too, including their key and algorithm preferences. Deserialized
 * resources are read-only, and the concrete {@link DataSource} implementations and the forwarded message's original {@link Session} are not retained.
 * Any lazy or remote data source is therefore consumed while the {@code Email} is serialized, and serialization fails if its data cannot be read.
 *
 * <p>The serialized form can contain message content, credentials, S/MIME private keys and passwords, and OpenPGP secret key rings and passphrases.
 * Protect it accordingly; automatic rendering hides known secrets but serialization retains them. Encryption-only OpenPGP configuration contains
 * recipient public key rings and the cipher preference. Earlier snapshots that omitted OpenPGP configuration remain readable with that state absent;
 * data that was never stored cannot be recovered. Exact protected EML retains its authoritative bytes and is not protected again on restoration.
 * Streams created before
 * 9.2.0 remain readable for ordinary message fields, but those versions never stored attachment data, forwarded MIME content or S/MIME signing
 * configuration. Accessing missing legacy attachment data fails with an exception that identifies the pre-9.2.0 format.</p>
 */
@SuppressWarnings("SameParameterValue")
public class Email implements Serializable {

    /**
     * Coordinates generated IDs with their inspection facts and serialized snapshots.
     * @hidden
     */
    @ApiStatus.Internal
    protected transient Object identityLock = new Object();

    private EmailSourceData sourceData = EmailInspection.empty();
    private List<EmailProblem> problems = Collections.emptyList();
    private volatile org.simplejavamail.api.email.EmailInspection selectionInspection;
    /** @hidden */
    @ApiStatus.Internal
    protected Set<String> explicitHeaderNames = Collections.emptySet();
    /** @hidden */
    @ApiStatus.Internal
    protected Set<String> confidentialHeaderNames = Collections.emptySet();
    /** @hidden */
    @ApiStatus.Internal
    protected Set<String> capturedReceiptGroups = Collections.emptySet();

    /**
     * Immutable explanations of the current selected values, received protection processing and complete retained input.
     * This passive view performs no parsing, reads or cryptography. Older snapshots without captured history report unknown facts.
     * Original input remains historical after edits; a replaced value does not inherit its old protection claims.
     */
    @NotNull
    public org.simplejavamail.api.email.EmailInspection getInspection() {
        return selectionInspection != null ? selectionInspection
                : org.simplejavamail.internal.email.ReceivedEmailInspection.unknown(attachments == null ? 0 : attachments.size(), embeddedImages == null ? 0 : embeddedImages.size());
    }

    /**
     * Records an actual outgoing identity generated by rendering, without attributing it to received input.
     * @hidden
     */
    @ApiStatus.Internal
    protected void recordGeneratedMessageId() {
        selectionInspection = org.simplejavamail.internal.email.ReceivedEmailInspection.copyOf(getInspection(), attachments.size(), embeddedImages.size())
                .toBuilder().id(org.simplejavamail.internal.email.ValueInspectionImpl.builder()
                        .origin(ValueOrigin.DERIVED).derivation(ValueDerivation.NONE).availability(ValueAvailability.PRESENT).build()).build();
    }

    /**
     * Received source structure, metadata and selectively retained originals, independent of composed outgoing headers. The immutable result is never null; fresh composition and
     * older serialized values without captured evidence return an empty snapshot. Ordinary copies retain the original snapshot even
     * when their represented fields or Message-ID are edited. Completion preserves historical input and updates current-value associations
     * for values actually replaced by defaults or overrides.
     * Expected transformations can retain originals without a processing problem, such as RTF converted to HTML. Canonical-equivalent
     * decoding does not require a second payload. This getter performs no external content reads or protection processing.
     */
    @NotNull
    public EmailSourceData getSourceData() {
        return sourceData != null ? sourceData : EmailInspection.empty();
    }

    /**
     * Immutable historical processing observations recorded while producing this Email. The list is never null; an empty list is not a
     * validity certificate. Each entry retains its original input identity and operation through copying and serialization. Later edits
     * do not rewrite those origins or imply that the edited content still has the original defect. Locations qualify findings from
     * represented inner content. This is not live validation, an attachment-read log or a send result; outgoing validation remains separate.
     */
    @NotNull
    public List<EmailProblem> getProblems() {
        return problems != null ? problems : Collections.emptyList();
    }

	private static final long serialVersionUID = 1234567L;
	private static final int SERIALIZATION_FORMAT_VERSION = 1;
	private final int serializationFormatVersion;

	/**
	 * @see EmailTemplateOptions.Builder#ignoringDefaults(boolean)
	 */
	private final boolean ignoreDefaults;

	/**
	 * @see EmailTemplateOptions.Builder#ignoringOverrides(boolean)
	 */
	private final boolean ignoreOverrides;

	/**
	 * @see EmailTemplateOptions.Builder#dontApplyDefaultValueFor(EmailProperty...)
	 */
	private final Set<? extends Enum<?>> propertiesNotToApplyDefaultValueFor;
	private transient Set<EmailProperty> defaultSuppression;

	/**
	 * @see EmailTemplateOptions.Builder#dontApplyOverrideValueFor(EmailProperty...)
	 */
	private final Set<? extends Enum<?>> propertiesNotToApplyOverrideValueFor;
	private transient Set<EmailProperty> overrideSuppression;

	/**
	 * @see EmailPopulatingBuilder#fixingMessageId(String)
	 */
	protected volatile String id;
	
	/**
	 * @see EmailPopulatingBuilder#from(Recipient)
	 */
	private final Recipient fromRecipient;
	
	/**
	 * @see EmailPopulatingBuilder#withReplyTo(Recipient)
	 */
	@NotNull
	private List<Recipient> replyToRecipients;

	/**
	 * @see EmailPopulatingBuilder#withBounceTo(Recipient)
	 */
	private final Recipient bounceToRecipient;
	
	/**
	 * @see EmailPopulatingBuilder#withPlainText(String)
	 */
	private final String text;
	
	/**
	 * @see EmailPopulatingBuilder#withHTMLText(String)
	 */
	private final String textHTML;
	
	/**
	 * @see EmailPopulatingBuilder#withCalendarText(CalendarMethod, String)
	 */
	private final CalendarMethod calendarMethod;

	/**
	 * @see EmailPopulatingBuilder#withCalendarText(CalendarMethod, String)
	 */
	private final String textCalendar;

	/**
	 * @see ContentEncodingConfig.Builder#withContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	private final ContentTransferEncoding contentTransferEncoding;

	/**
	 * @see ContentEncodingConfig.Builder#withPlainTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	private final ContentTransferEncoding plainTextContentTransferEncoding;

	/**
	 * @see ContentEncodingConfig.Builder#withHTMLTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	private final ContentTransferEncoding htmlTextContentTransferEncoding;

	/**
	 * @see ContentEncodingConfig.Builder#withCalendarTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	private final ContentTransferEncoding calendarTextContentTransferEncoding;

	/**
	 * @see EmailPopulatingBuilder#withSubject(String)
	 */
	private final String subject;
	
	/**
	 * @see EmailPopulatingBuilder#withRecipients(Recipient...)
	 * @see EmailPopulatingBuilder#withRecipients(Collection)
	 */
	@NotNull
	private List<Recipient> recipients;
	
	/**
	 * @see EmailPopulatingBuilder#withEmbeddedImage(String, DataSource)
	 */
	@NotNull
	private List<AttachmentResource> embeddedImages;

	/**
	 * @see EmailPopulatingBuilder#withAttachment(String, DataSource)
	 */
	@NotNull
	private List<AttachmentResource> attachments;


	/**
	 * @see EmailPopulatingBuilder#withHeader(String, Object)
	 * @see EmailStartingBuilder#replyingTo(MimeMessage, boolean, String)
	 */
	@NotNull
	private Map<String, Collection<String>> headers;
	
	/**
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo()
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo(Recipient)
	 */
	@Nullable
	private final Boolean useDispositionNotificationTo;
	
	/**
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo()
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo(Recipient)
	 */
	// Retained only for reading/writing supported legacy singleton snapshots.
	private final Recipient dispositionNotificationTo;
	@NotNull
	private List<Recipient> dispositionNotificationToRecipients;
	
	/**
	 * @see EmailPopulatingBuilder#withReturnReceiptTo()
	 * @see EmailPopulatingBuilder#withReturnReceiptTo(Recipient)
	 */
	@Nullable
	private final Boolean useReturnReceiptTo;

	/**
	 * @see EmailPopulatingBuilder#withReturnReceiptTo()
	 * @see EmailPopulatingBuilder#withReturnReceiptTo(Recipient)
	 */
	// Retained only for reading/writing supported legacy singleton snapshots.
	private final Recipient returnReceiptTo;
	@NotNull
	private List<Recipient> returnReceiptToRecipients;

	/**
	 * @see SmtpDeliveryOptions.Builder#withDeliveryStatusNotification(DeliveryStatusNotification)
	 */
	@Nullable
	private final DeliveryStatusNotification deliveryStatusNotification;
	@Nullable
	private final DeliveryStatusReport deliveryStatusReport;
	private final boolean tlsRequiredForOnwardDelivery;
	/** @see SmtpDeliveryOptions.Builder#withSendingToAcceptedRecipients(boolean) */
	@Nullable
	private final Boolean sendingToAcceptedRecipients;

	/**
	 * Inspect the separate delivery list supplied on this Email. Mailer templates and mandatory
	 * copies may still affect delivery. See {@link #getRecipients()} for the message recipients.
	 * @see EmailPopulatingBuilder#withOverrideReceivers(Recipient...)
	 */
	private List<Recipient> overrideReceivers;
	
	/**
	 * @see EmailStartingBuilder#forwarding(MimeMessage)
	 */
	private transient MimeMessage emailToForward;


	/**
	 * @see EmailPopulatingBuilder#signWithDomainKey(DkimConfig)
	 * @see org.simplejavamail.api.email.config.DkimConfig.DkimConfigBuilder#dkimPrivateKeyData(byte[])
	 */
	private final DkimConfig dkimConfig;

	/**
	 * @see EmailPopulatingBuilder#encryptWithSmime(SmimeEncryptionConfig)
	 * @see org.simplejavamail.api.email.config.SmimeEncryptionConfig.SmimeEncryptionConfigBuilder#x509Certificate(File)
	 */
	private final SmimeEncryptionConfig smimeEncryptionConfig;

	/**
	 * @see EmailPopulatingBuilder#signWithSmime(SmimeSigningConfig)
	 * @see org.simplejavamail.api.email.config.SmimeSigningConfig.SmimeSigningConfigBuilder#pkcs12Config(File, String, String, String)
	 */
	private final SmimeSigningConfig smimeSigningConfig;

	/** Retained in Java snapshots, including secret key material and passphrase. */
	private final OpenPgpSigningConfig openPgpSigningConfig;

	/** Retained in Java snapshots, including recipient public key rings and cipher preference. */
	private final OpenPgpEncryptionConfig openPgpEncryptionConfig;

	/**
	 * @see EmailPopulatingBuilder#fixingSentDate(Date)
	 */
	@Nullable
	private Date sentDate;

	/**
	 * Initializes the library's Email implementation from its builder. Applications create messages through
	 * {@link EmailPopulatingBuilder#buildEmail()} rather than calling this constructor or subclassing Email.
	 *
	 * @see EmailPopulatingBuilder#buildEmail()
	 */
	@ApiStatus.Internal
	protected Email(@NotNull final EmailPopulatingBuilder builder) {
		checkNonEmptyArgument(builder, "builder");
		serializationFormatVersion = SERIALIZATION_FORMAT_VERSION;
		final EmailTemplateOptions templateOptions = builder.getTemplateOptions();
		final ContentEncodingConfig encodingConfig = builder.getContentEncodingConfig();
		final SmtpDeliveryOptions deliveryOptions = builder.getSmtpDeliveryOptions();

		ignoreDefaults = templateOptions.isIgnoreDefaults();
		ignoreOverrides = templateOptions.isIgnoreOverrides();
		// Preserve the enum names stored by released Email snapshots; the public getters use the API selectors.
		propertiesNotToApplyDefaultValueFor = serializedSelectors(templateOptions.getPropertiesNotToApplyDefaultValueFor());
		propertiesNotToApplyOverrideValueFor = serializedSelectors(templateOptions.getPropertiesNotToApplyOverrideValueFor());
		restorePropertySelectors();
		recipients = builder.getRecipients();
		embeddedImages = builder.getEmbeddedImages();
		attachments = builder.getAttachments();
		headers = builder.getHeaders();
		id = builder.getId();
		fromRecipient = builder.getFromRecipient();
		replyToRecipients = builder.getReplyToRecipients();
		bounceToRecipient = builder.getBounceToRecipient();
		text = builder.getPlainText();
		textHTML = builder.getHTMLText();
		calendarMethod = builder.getCalendarMethod();
		textCalendar = builder.getCalendarText();
		contentTransferEncoding = encodingConfig.getContentTransferEncoding();
		plainTextContentTransferEncoding = encodingConfig.getPlainTextContentTransferEncoding();
		htmlTextContentTransferEncoding = encodingConfig.getHTMLTextContentTransferEncoding();
		calendarTextContentTransferEncoding = encodingConfig.getCalendarTextContentTransferEncoding();
		subject = builder.getSubject();
		useDispositionNotificationTo = builder.getUseDispositionNotificationTo();
		dispositionNotificationToRecipients = builder.getDispositionNotificationToRecipients();
		dispositionNotificationTo = dispositionNotificationToRecipients.size() == 1 ? dispositionNotificationToRecipients.get(0) : null;
		useReturnReceiptTo = builder.getUseReturnReceiptTo();
		returnReceiptToRecipients = builder.getReturnReceiptToRecipients();
		returnReceiptTo = returnReceiptToRecipients.size() == 1 ? returnReceiptToRecipients.get(0) : null;
		deliveryStatusNotification = deliveryOptions.getDeliveryStatusNotification();
		deliveryStatusReport = builder.getDeliveryStatusReport();
		tlsRequiredForOnwardDelivery = deliveryOptions.isTlsRequiredForOnwardDelivery();
		sendingToAcceptedRecipients = deliveryOptions.getSendingToAcceptedRecipients();
		overrideReceivers = builder.getOverrideReceivers();
		emailToForward = builder.getEmailToForward();
		sentDate = builder.getSentDate();
		smimeEncryptionConfig = builder.getSmimeEncryptionConfig();
		smimeSigningConfig = builder.getSmimeSigningConfig();
		openPgpSigningConfig = builder.getOpenPgpSigningConfig();
		openPgpEncryptionConfig = builder.getOpenPgpEncryptionConfig();
		dkimConfig = builder.getDkimConfig();
        if (builder instanceof EmailInspectionBuilder) {
            EmailInspectionBuilder inspection = (EmailInspectionBuilder) builder;
            sourceData = inspection.getSourceData();
            problems = inspection.getProblems();
            selectionInspection = inspection.getSelectionInspection();
        }
        if (builder instanceof org.simplejavamail.internal.email.HeaderCompositionBuilder) {
            final Set<String> names = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            names.addAll(((org.simplejavamail.internal.email.HeaderCompositionBuilder) builder).getExplicitHeaderNames());
            explicitHeaderNames = Collections.unmodifiableSet(names);
            final Set<String> confidential = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            confidential.addAll(((org.simplejavamail.internal.email.HeaderCompositionBuilder) builder).getConfidentialHeaderNames());
            confidentialHeaderNames = Collections.unmodifiableSet(confidential);
            final Set<String> receiptGroups = new java.util.TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            receiptGroups.addAll(((org.simplejavamail.internal.email.HeaderCompositionBuilder) builder).getCapturedReceiptGroups());
            capturedReceiptGroups = Collections.unmodifiableSet(receiptGroups);
        }
		detachMessageMetadata();
	}

	/** Copy metadata, not borrowed content sources. The same boundary repairs shared collections in older serialized Emails. */
	private void detachMessageMetadata() {
        sourceData = EmailInspection.copyOf(sourceData);
        problems = EmailInspection.problems(problems);
        if (explicitHeaderNames == null) explicitHeaderNames = Collections.emptySet();
        if (confidentialHeaderNames == null) confidentialHeaderNames = Collections.emptySet();
        if (capturedReceiptGroups == null) capturedReceiptGroups = Collections.emptySet();
		returnReceiptToRecipients = notificationSnapshot(returnReceiptToRecipients, returnReceiptTo);
		dispositionNotificationToRecipients = notificationSnapshot(dispositionNotificationToRecipients, dispositionNotificationTo);
		recipients = visibleRecipientSnapshot(recipients);
		replyToRecipients = immutableListSnapshot(replyToRecipients);
		overrideReceivers = immutableListSnapshot(overrideReceivers);
		attachments = immutableListSnapshot(attachments);
		embeddedImages = immutableListSnapshot(embeddedImages);
		headers = immutableHeaderSnapshot(headers);
		sentDate = sentDate == null ? null : new Date(sentDate.getTime());
	}

	@NotNull
	private static List<Recipient> notificationSnapshot(@Nullable final List<Recipient> values, @Nullable final Recipient legacy) {
		return immutableListSnapshot(values != null ? values : legacy == null
				? Collections.emptyList() : java.util.Collections.singletonList(legacy));
	}

	@NotNull
	private static List<Recipient> visibleRecipientSnapshot(@NotNull final Collection<Recipient> values) {
		final List<Recipient> snapshot = new ArrayList<>(values.size());
		for (final Recipient recipient : values) {
			// Older snapshots may share a role-less contact with other fields or objects in the serialized graph.
			// Interpret only its visible use without changing that contact or any of its delivery metadata.
			snapshot.add(recipient != null && recipient.getType() == null
					? new Recipient(recipient.getName(), recipient.getAddress(), TO, recipient.getSmimeCertificate(),
							recipient.getDeliveryStatusNotificationNotifyOptions())
					: recipient);
		}
		return unmodifiableList(snapshot);
	}

	@NotNull
	private static <T> List<T> immutableListSnapshot(@NotNull final Collection<T> values) {
		// List.copyOf would also reject legacy null elements; this boundary copies structure without tightening value validation.
		return unmodifiableList(new ArrayList<>(values));
	}

	@NotNull
	private static Map<String, Collection<String>> immutableHeaderSnapshot(@NotNull final Map<String, Collection<String>> source) {
		final Map<String, Collection<String>> snapshot = new java.util.TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		source.forEach((name, values) -> snapshot.put(name, immutableListSnapshot(values)));
		return unmodifiableMap(snapshot);
	}

	/**
	 * Writes a versioned MIME snapshot of the forwarded message after serializing the regular Email state.
	 */
	private void writeObject(@NotNull final ObjectOutputStream outputStream)
			throws IOException {
		writeMessageState(outputStream);
		outputStream.writeObject(snapshotForwardedMessage());
	}

	private void writeMessageState(final ObjectOutputStream outputStream) throws IOException {
		final ObjectOutputStream.PutField fields = outputStream.putFields();
		fields.put("ignoreDefaults", ignoreDefaults);
		fields.put("ignoreOverrides", ignoreOverrides);
		fields.put("serializationFormatVersion", serializationFormatVersion);
		fields.put("tlsRequiredForOnwardDelivery", tlsRequiredForOnwardDelivery);
		fields.put("attachments", attachments);
		fields.put("bounceToRecipient", bounceToRecipient);
		fields.put("calendarMethod", calendarMethod);
		fields.put("calendarTextContentTransferEncoding", calendarTextContentTransferEncoding);
		fields.put("capturedReceiptGroups", capturedReceiptGroups);
		fields.put("confidentialHeaderNames", confidentialHeaderNames);
		fields.put("contentTransferEncoding", contentTransferEncoding);
		fields.put("deliveryStatusNotification", deliveryStatusNotification);
		fields.put("deliveryStatusReport", deliveryStatusReport);
		fields.put("dispositionNotificationTo", dispositionNotificationTo);
		fields.put("dispositionNotificationToRecipients", dispositionNotificationToRecipients);
		fields.put("dkimConfig", dkimConfig);
		fields.put("embeddedImages", embeddedImages);
		fields.put("explicitHeaderNames", explicitHeaderNames);
		fields.put("fromRecipient", fromRecipient);
		fields.put("headers", headers);
		fields.put("htmlTextContentTransferEncoding", htmlTextContentTransferEncoding);
		fields.put("openPgpEncryptionConfig", openPgpEncryptionConfig);
		fields.put("openPgpSigningConfig", openPgpSigningConfig);
		fields.put("overrideReceivers", overrideReceivers);
		fields.put("plainTextContentTransferEncoding", plainTextContentTransferEncoding);
		fields.put("problems", problems);
		fields.put("propertiesNotToApplyDefaultValueFor", propertiesNotToApplyDefaultValueFor);
		fields.put("propertiesNotToApplyOverrideValueFor", propertiesNotToApplyOverrideValueFor);
		fields.put("recipients", recipients);
		fields.put("replyToRecipients", replyToRecipients);
		fields.put("returnReceiptTo", returnReceiptTo);
		fields.put("returnReceiptToRecipients", returnReceiptToRecipients);
		fields.put("sendingToAcceptedRecipients", sendingToAcceptedRecipients);
		fields.put("sentDate", sentDate);
		fields.put("smimeEncryptionConfig", smimeEncryptionConfig);
		fields.put("smimeSigningConfig", smimeSigningConfig);
		fields.put("sourceData", sourceData);
		fields.put("subject", subject);
		fields.put("text", text);
		fields.put("textCalendar", textCalendar);
		fields.put("textHTML", textHTML);
		fields.put("useDispositionNotificationTo", useDispositionNotificationTo);
		fields.put("useReturnReceiptTo", useReturnReceiptTo);
		final String capturedId;
		final org.simplejavamail.api.email.EmailInspection capturedInspection;
		synchronized (identityLock) {
			capturedId = id;
			capturedInspection = selectionInspection;
		}
		fields.put("id", capturedId);
		fields.put("selectionInspection", capturedInspection);
		// Graph traversal can read borrowed content or invoke application serialization callbacks.
		outputStream.writeFields();
	}

	/**
	 * Restores a forwarded message from its MIME snapshot. Streams produced before this snapshot was added leave the field empty.
	 */
	private void readObject(@NotNull final ObjectInputStream inputStream)
			throws IOException, ClassNotFoundException {
		identityLock = new Object();
		inputStream.defaultReadObject();
		detachMessageMetadata();
		restorePropertySelectors();
		if (serializationFormatVersion == 0) {
			emailToForward = null;
			return;
		}
		if (serializationFormatVersion != SERIALIZATION_FORMAT_VERSION) {
			throw invalidSerializedForm("Unsupported Email serialization format version: " + serializationFormatVersion, null);
		}

		final Object serializedForwardedMessage = inputStream.readObject();
		if (serializedForwardedMessage == null) {
			emailToForward = null;
		} else if (serializedForwardedMessage instanceof byte[]) {
			emailToForward = restoreForwardedMessage((byte[]) serializedForwardedMessage);
		} else {
			throw invalidSerializedForm("Serialized Email does not contain a MIME snapshot for its forwarded message", null);
		}
	}

	@Nullable
	private byte[] snapshotForwardedMessage()
			throws IOException {
		if (emailToForward == null) {
			return null;
		}

		final ByteArrayOutputStream outputStream = new ByteArrayOutputStream();
		try {
			emailToForward.writeTo(outputStream);
			return outputStream.toByteArray();
		} catch (final MessagingException e) {
			throw new IOException("Unable to serialize the forwarded MIME message", e);
		}
	}

	@NotNull
	private static MimeMessage restoreForwardedMessage(byte @NotNull [] serializedForwardedMessage)
			throws InvalidObjectException {
		try {
			return new MimeMessage(
					Session.getInstance(new Properties()),
					new ByteArrayInputStream(serializedForwardedMessage));
		} catch (final MessagingException e) {
			throw invalidSerializedForm("Unable to restore the forwarded MIME message", e);
		}
	}

	@NotNull
	private static InvalidObjectException invalidSerializedForm(@NotNull final String message, @Nullable final Exception cause) {
		final InvalidObjectException exception = new InvalidObjectException(message);
		if (cause != null) {
			exception.initCause(cause);
		}
		return exception;
	}

	@SuppressWarnings("SameReturnValue")
	private void restorePropertySelectors() {
		defaultSuppression = publicSelectors(propertiesNotToApplyDefaultValueFor);
		overrideSuppression = publicSelectors(propertiesNotToApplyOverrideValueFor);
	}

	@Override
	public int hashCode() {
		return 0;
	}
	
	/**
	 * Compares selected represented message values using the library's established comparison rules, useful for assertions about
	 * constructed, copied and converted Emails. Matching runtime types are required; historical inspection and originals are not additional comparands.
	 * <p>
	 * Visible, Reply-To and delivery-override recipient lists, and attachment/image lists, ignore order while counting occurrences.
	 * HTML comparison normalizes line endings, and resource comparison uses metadata without opening or comparing source bytes.
	 * Selected message facts and signing choices participate;
	 * global and per-property template-suppression choices do not.
	 * Additional semantic/custom headers retain their per-name occurrence order. Typed header projections are compared through their existing
	 * typed values, while MIME structure and received delivery/authentication history are excluded from the header comparison.
	 * <p>
	 * This comparison does not establish complete construction-choice equality, identical MIME bytes or equivalent sending behavior
	 * under a particular Mailer's defaults and overrides. Use the facts relevant to the application's purpose when deciding whether
	 * requests are interchangeable or should be deduplicated.
	 *
	 * @param o The object to compare with this Email.
	 * @return Whether the selected represented values match under these rules.
	 * @see AttachmentResource#equals(Object)
	 */
	@Override
	public boolean equals(@Nullable final Object o) {
		return (this == o) || ((o != null) && (getClass() == o.getClass()) &&
				EqualsHelper.equalsEmail(this, (Email) o));
	}
	
	@Override
	public String toString() {
		String s = "Email{" +
				"\n\tid=" + id + ("\n\tsentDate=" + formatDate(sentDate) +
				"\n\tfromRecipient=" + fromRecipient +
				",\n\treplyToRecipients=" + replyToRecipients +
				",\n\tbounceToRecipient=" + bounceToRecipient +
				",\n\ttext='" + text + '\'' +
				",\n\ttextHTML='" + textHTML + '\'' +
				",\n\ttextCalendar='" + format("%s (method: %s)", textCalendar, calendarMethod) + '\'' +
				",\n\tcontentTransferEncoding='" + (contentTransferEncoding != null ? contentTransferEncoding : ContentTransferEncoding.getDefault()) + '\'' +
				",\n\tplainTextContentTransferEncoding='" + plainTextContentTransferEncoding + '\'' +
				",\n\thtmlTextContentTransferEncoding='" + htmlTextContentTransferEncoding + '\'' +
				",\n\tcalendarTextContentTransferEncoding='" + calendarTextContentTransferEncoding + '\'' +
				",\n\tsubject='" + subject + '\'' +
				",\n\trecipients=" + recipients);
		if (!MiscUtil.valueNullOrEmpty(dkimConfig)) {
			s += ",\n\tdkimConfig=" + dkimConfig;
		}
		if (TRUE.equals(useDispositionNotificationTo)) {
			s += ",\n\tuseDispositionNotificationTo=" + true +
					",\n\t\tdispositionNotificationTo=" + dispositionNotificationToRecipients;
		}
		if (TRUE.equals(useReturnReceiptTo)) {
			s += ",\n\tuseReturnReceiptTo=" + true +
					",\n\t\treturnReceiptTo=" + returnReceiptToRecipients;
		}
		if (!MiscUtil.valueNullOrEmpty(deliveryStatusNotification)) {
			s += ",\n\tdeliveryStatusNotification=" + deliveryStatusNotification;
		}
		if (tlsRequiredForOnwardDelivery) {
			s += ",\n\ttlsRequiredForOnwardDelivery=true";
		}
		if (sendingToAcceptedRecipients != null) {
			s += ",\n\tsendingToAcceptedRecipients=" + sendingToAcceptedRecipients;
		}
		if (!overrideReceivers.isEmpty()) {
			s += ",\n\toverrideReceivers=" + true +
					",\n\t\toverrideReceivers=" + overrideReceivers;
		}
		if (!headers.isEmpty()) {
			s += ",\n\theaders=" + headers;
		}
		if (!embeddedImages.isEmpty()) {
			s += ",\n\tembeddedImages=" + embeddedImages;
		}
		if (!attachments.isEmpty()) {
			s += ",\n\tattachments=" + attachments;
		}
		if (emailToForward != null) {
			s += ",\n\tforwardingEmail=true";
		}

        if (smimeSigningConfig != null || smimeEncryptionConfig != null) {
            s += ",\n\tsmime signing=" + smimeSigningConfig + ", encryption=" + smimeEncryptionConfig;
        }
        if (openPgpSigningConfig != null || openPgpEncryptionConfig != null) {
            s += ",\n\topenpgp signing=" + (openPgpSigningConfig != null) + ", encryption=" + (openPgpEncryptionConfig != null);
        }
		s +=  "\n}";
		return s;
	}

	@Nullable
	private String formatDate(@Nullable Date date) {
		if (date == null) {
			return null;
		}
		SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd hh:mm:ss");
		sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
		return sdf.format(date);
	}

	/**
	 * @see EmailTemplateOptions.Builder#ignoringDefaults(boolean)
	 */
	public boolean isIgnoreDefaults() {
		return ignoreDefaults;
	}

	/**
	 * @see EmailTemplateOptions.Builder#ignoringOverrides(boolean)
	 */
	public boolean isIgnoreOverrides() {
		return ignoreOverrides;
	}

	/**
	 * @see EmailTemplateOptions.Builder#dontApplyDefaultValueFor(EmailProperty...)
	 */
	@Nullable
	public Set<EmailProperty> getPropertiesNotToApplyDefaultValueFor() {
		return defaultSuppression;
	}

	/**
	 * @see EmailTemplateOptions.Builder#dontApplyOverrideValueFor(EmailProperty...)
	 */
	@Nullable
	public Set<EmailProperty> getPropertiesNotToApplyOverrideValueFor() {
		return overrideSuppression;
	}

	/**
	 * @see EmailPopulatingBuilder#fixingMessageId(String)
	 */
	@Nullable
	public String getId() {
		return id;
	}
	
	/**
	 * Returns the configured or interpreted From recipient, or null when no sender address is available. In particular, an imported
	 * Outlook message without a sender address has no From recipient; available native sender names remain in {@link #getSourceData()}.
	 * Configure From on a copy or deliberately enable applicable Email defaults before preparing such a message for sending.
	 *
	 * @see EmailPopulatingBuilder#from(Recipient)
	 */
	@Nullable
	public Recipient getFromRecipient() {
		return fromRecipient;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withReplyTo(Recipient)
	 */
	@NotNull
	public List<Recipient> getReplyToRecipients() {
		return replyToRecipients;
	}
	
	/**
	 * Returns the configured or interpreted bounce recipient, or null when absent. When an imported Return-Path cannot establish an address,
	 * its original value remains in {@link #getHeaders()} and this accessor returns null instead of representing the source text as an address.
	 *
	 * @see EmailPopulatingBuilder#withBounceTo(Recipient)
	 */
	@Nullable
	public Recipient getBounceToRecipient() {
		return bounceToRecipient;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withSubject(String)
	 */
	@Nullable
	public String getSubject() {
		return subject;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo()
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo(Recipient)
	 */
	@Nullable
	public Boolean getUseDispositionNotificationTo() {
		return useDispositionNotificationTo;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo()
	 * @see EmailPopulatingBuilder#withDispositionNotificationTo(Recipient)
	 * @return Immutable destinations; empty when absent or awaiting completion. Request flags remain independent.
	 */
	@NotNull
	public List<Recipient> getDispositionNotificationToRecipients() {
		return dispositionNotificationToRecipients;
	}

	/**
	 * @see EmailPopulatingBuilder#withReturnReceiptTo()
	 * @see EmailPopulatingBuilder#withReturnReceiptTo(Recipient)
	 */
	@Nullable
	public Boolean getUseReturnReceiptTo() {
		return useReturnReceiptTo;
	}

	/**
	 * Inspect the separate delivery list supplied on this Email. Mailer templates and mandatory
	 * copies may still affect delivery. See {@link #getRecipients()} for the message recipients.
	 * @see EmailPopulatingBuilder#withOverrideReceivers(Recipient...)
	 */
	@NotNull
	public List<Recipient> getOverrideReceivers() {
		return overrideReceivers;
	}

	/**
	 * Save these delivery instructions with the EML when your queue stores the two separately. An exact Email
	 * already has an explicit envelope. For a draft the sending Mailer still has to resolve the recipients and
	 * delivery settings. Use {@link org.simplejavamail.api.mailer.Mailer#previewDeliveryEnvelope(Email)}
	 * to inspect those choices without rendering the message.
	 *
	 * @return the explicit envelope of an exact Email, or {@code null} for a composed Email
	 * @see org.simplejavamail.api.integration.MailIntegration#finalizeForQueue(org.simplejavamail.api.mailer.MailRehearsal)
	 * @see ExactEmailBuilder#withDeliveryEnvelope(SmtpDeliveryEnvelope)
	 */
	@Nullable
	public SmtpDeliveryEnvelope getDeliveryEnvelope() {
		return null;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withReturnReceiptTo()
	 * @see EmailPopulatingBuilder#withReturnReceiptTo(Recipient)
	 * @return Immutable destinations; empty when absent or awaiting completion. Request flags remain independent.
	 */
	@NotNull
	public List<Recipient> getReturnReceiptToRecipients() {
		return returnReceiptToRecipients;
	}

	/**
	 * @see SmtpDeliveryOptions.Builder#withDeliveryStatusNotification(DeliveryStatusNotification)
	 */
	@Nullable
	public DeliveryStatusNotification getDeliveryStatusNotification() {
		return deliveryStatusNotification;
	}

	/**
	 * Check this before handing an email to a service that might ignore delivery notifications.
	 * A company Mailer can require a failure report, for example. That requirement travels with the
	 * request when you save an exact Email or make an editable copy.
	 * <p>
	 * This flag applies to the shared request. A fixed envelope ID or a recipient's own notification
	 * preferences can require DSN support independently. The sending Mailer can also add requirements.
	 *
	 * @return whether the shared delivery notification request must be honored
	 * @see #getDeliveryStatusNotification()
	 * @see SmtpDeliveryEnvelope.Builder#withDeliveryStatusNotificationRequired(boolean)
	 */
	public boolean isDeliveryStatusNotificationRequired() {
		return false;
	}

	/**
	 * @return Whether this email requires RFC 8689 REQUIRETLS for onward SMTP delivery.
	 * @see SmtpDeliveryOptions.Builder#withTlsRequiredForOnwardDelivery()
	 */
	public boolean isTlsRequiredForOnwardDelivery() {
		return tlsRequiredForOnwardDelivery;
	}

	/**
	 * @return Whether this Email is set to continue for accepted recipients after a recipient rejection, or {@code null} when unset.
	 * @see SmtpDeliveryOptions.Builder#withSendingToAcceptedRecipients(boolean)
	 */
	@Nullable
	public Boolean getSendingToAcceptedRecipients() {
		return sendingToAcceptedRecipients;
	}

	/**
	 * Returns delivery feedback extracted from this Email's original notification, or {@code null} when no accessible outer delivery report was found.
	 * For example, convert a received bounce with the usual MIME/EML converter, then inspect its recipients and envelope identifier here.
	 *
	 * <p>This immutable snapshot describes the source notification, not a changing delivery tracker on the Email originally sent. Copies retain it
	 * even if their content is edited, and supported Java serialization preserves it. Defaults/overrides completion omits the report and all its
	 * nested facts while resolving outgoing content and settings. Inspect the original converted Email for this history. New replies and forwards
	 * do not inherit it. The getter performs no parsing or I/O. Ordinary outgoing templates
	 * do not supply it, and conversion back to MIME does not synthesize a delivery report from it.</p>
	 *
	 * <p>Received claims are not authenticated delivery proof or permission to retry. If protected content could not be opened, inspect the existing
	 * protection results as well: {@code null} does not establish that encrypted content contains no report.</p>
	 */
	@Nullable
	public DeliveryStatusReport getDeliveryStatusReport() {
		return deliveryStatusReport;
	}
	
	/**
	 * @see EmailStartingBuilder#forwarding(MimeMessage)
	 */
	@Nullable
	public MimeMessage getEmailToForward() {
		return emailToForward;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withPlainText(String)
	 */
	@Nullable
	public String getPlainText() {
		return text;
	}
	
	/**
	 * @see EmailPopulatingBuilder#withHTMLText(String)
	 */
	@Nullable
	public String getHTMLText() {
		return textHTML;
	}

	/**
	 * @see EmailPopulatingBuilder#withCalendarText(CalendarMethod, String)
	 */
	@Nullable
	public CalendarMethod getCalendarMethod() {
		return calendarMethod;
	}

	/**
	 * @see EmailPopulatingBuilder#withCalendarText(CalendarMethod, String)
	 */
	@Nullable
	public String getCalendarText() {
		return textCalendar;
	}

	/**
	 * @see EmailPopulatingBuilder#withAttachment(String, DataSource)
	 */
	@NotNull
	public List<AttachmentResource> getAttachments() {
		return attachments;
	}



	/**
	 * @see EmailPopulatingBuilder#withEmbeddedImage(String, DataSource)
	 */
	@NotNull
	public List<AttachmentResource> getEmbeddedImages() {
		return embeddedImages;
	}
	
	/**
	 * Lists the To, Cc and Bcc recipients recorded on this Email.
	 * Suppose you addressed an invoice to one customer. The Mailer can add an archive copy or redirect
	 * delivery to a test inbox while the original customer still appears here.
	 * <p>
	 * To see the intended SMTP destinations before preparing content, use
	 * {@link org.simplejavamail.api.mailer.Mailer#previewDeliveryEnvelope(Email)}.
	 * On an exact Email these recipients describe the parsed message headers. Its separate
	 * {@link #getDeliveryEnvelope() delivery envelope} supplies the delivery addresses.
	 *
	 * @see #getOverrideReceivers()
	 * @see EmailPopulatingBuilder#withRecipients(Recipient...)
	 * @see EmailPopulatingBuilder#withRecipients(Collection)
	 */
	@NotNull
	public List<Recipient> getRecipients() {
		return recipients;
	}

	/**
	 * Returns the To entries on this Email. See {@link #getRecipients()} for how delivery can differ.
	 * @see EmailPopulatingBuilder#withRecipients(Recipient...)
	 * @see EmailPopulatingBuilder#withRecipients(Collection)
	 */
	@NotNull
	public List<Recipient> getToRecipients() {
		return recipients.stream().filter(r -> r.getType() == TO).collect(toList());
	}

	/**
	 * Returns the Cc entries on this Email. See {@link #getRecipients()} for how delivery can differ.
	 * @see EmailPopulatingBuilder#withRecipients(Recipient...)
	 * @see EmailPopulatingBuilder#withRecipients(Collection)
	 */
	@NotNull
	public List<Recipient> getCcRecipients() {
		return recipients.stream().filter(r -> r.getType() == CC).collect(toList());
	}

	/**
	 * Returns the Bcc entries on this Email. See {@link #getRecipients()} for how delivery can differ.
	 * @see EmailPopulatingBuilder#withRecipients(Recipient...)
	 * @see EmailPopulatingBuilder#withRecipients(Collection)
	 */
	@NotNull
	public List<Recipient> getBccRecipients() {
		return recipients.stream().filter(r -> r.getType() == BCC).collect(toList());
	}
	
	/**
	 * Returns an immutable case-insensitive read view of this logical message's represented headers, including available delivery history.
	 * Typed authored fields use their current ordinary values; useful raw values remain when interpretation was unavailable.
	 * Additional lists preserve per-name occurrence order, including null values. Exact spelling, folding and displaced alternatives remain
	 * source evidence. Reconstructed output applies header ownership rules and does not emit received history as new claims.
	 *
	 * @see EmailPopulatingBuilder#withHeader(String, Object)
	 * @see EmailStartingBuilder#replyingTo(MimeMessage, boolean, String)
	 */
	@NotNull
	public Map<String, Collection<String>> getHeaders() {
		return headersForIdentity(getId());
	}

	/** Use the same identity for the typed field and represented headers when copying during a send.
	 * @hidden
	 */
	@ApiStatus.Internal
	protected final Map<String, Collection<String>> headersForIdentity(@Nullable final String messageId) {
		return org.simplejavamail.internal.email.RepresentedHeaders.snapshot(this, headers, capturedReceiptGroups, messageId);
	}
	
	/**
	 * @see EmailPopulatingBuilder#signWithDomainKey(DkimConfig)
	 * @see org.simplejavamail.api.email.config.DkimConfig.DkimConfigBuilder#dkimPrivateKeyData(byte[])
	 */
	@Nullable
	public DkimConfig getDkimConfig() {
		return dkimConfig;
	}
	/**
	 * @see EmailPopulatingBuilder#encryptWithSmime(SmimeEncryptionConfig)
	 * @see org.simplejavamail.api.email.config.SmimeEncryptionConfig.SmimeEncryptionConfigBuilder#x509Certificate(File)
	 */
	@Nullable
	public SmimeEncryptionConfig getSmimeEncryptionConfig() {
		return smimeEncryptionConfig;
	}

	/**
	 * @see EmailPopulatingBuilder#signWithSmime(SmimeSigningConfig)
	 * @see org.simplejavamail.api.email.config.SmimeSigningConfig.SmimeSigningConfigBuilder#pkcs12Config(File, String, String, String)
	 */
	@Nullable
	public SmimeSigningConfig getSmimeSigningConfig() {
		return smimeSigningConfig;
	}

	/** @see EmailPopulatingBuilder#signWithOpenPgp(OpenPgpSigningConfig) */
	@Nullable
	public OpenPgpSigningConfig getOpenPgpSigningConfig() {
		return openPgpSigningConfig;
	}

	/** @see EmailPopulatingBuilder#encryptWithOpenPgp(OpenPgpEncryptionConfig) */
	@Nullable
	public OpenPgpEncryptionConfig getOpenPgpEncryptionConfig() {
		return openPgpEncryptionConfig;
	}







	/**
	 * Returns the fixed or interpreted source sent date, or {@code null} when no trustworthy date is available.
	 * MIME/EML import leaves impossible calendar dates and missing or unrecognized timezones unavailable while retaining readable content.
	 * Ordinary composed rendering supplies its current date when none was fixed; exact EML retains its original bytes.
	 *
	 * @see EmailPopulatingBuilder#fixingSentDate(Date)
	 */
	@Nullable
	public Date getSentDate() {
		return sentDate != null ? new Date(sentDate.getTime()) : null;
	}

	/**
	 * Returns the fixed or interpreted source sent date as an {@link Instant}, or {@code null} when no trustworthy date is available.
	 *
	 * @see #getSentDate()
	 * @see EmailPopulatingBuilder#fixingSentDate(Instant)
	 */
	@Nullable
	public Instant getSentDateAsInstant() {
		return sentDate != null ? sentDate.toInstant() : null;
	}

	/**
	 * @see ContentEncodingConfig.Builder#withContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	public ContentTransferEncoding getContentTransferEncoding() {
		return contentTransferEncoding;
	}

	/**
	 * @see ContentEncodingConfig.Builder#withPlainTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	public ContentTransferEncoding getPlainTextContentTransferEncoding() {
		return plainTextContentTransferEncoding;
	}

	/**
	 * @see ContentEncodingConfig.Builder#withHTMLTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	public ContentTransferEncoding getHTMLTextContentTransferEncoding() {
		return htmlTextContentTransferEncoding;
	}

	/**
	 * @see ContentEncodingConfig.Builder#withCalendarTextContentTransferEncoding(ContentTransferEncoding)
	 */
	@Nullable
	public ContentTransferEncoding getCalendarTextContentTransferEncoding() {
		return calendarTextContentTransferEncoding;
	}
}
