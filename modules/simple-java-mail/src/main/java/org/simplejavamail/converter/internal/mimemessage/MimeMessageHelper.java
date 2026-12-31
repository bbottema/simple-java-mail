package org.simplejavamail.converter.internal.mimemessage;

import jakarta.activation.DataHandler;
import jakarta.activation.DataSource;
import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.EncodingAware;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.HeaderTokenizer;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimePart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.internet.ParameterList;
import jakarta.mail.internet.PreencodedMimeBodyPart;
import jakarta.mail.util.ByteArrayDataSource;
import lombok.val;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.AttachmentResource;
import org.simplejavamail.api.email.ContentTransferEncoding;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.ValueInspection;
import org.simplejavamail.api.internal.general.MessageHeader;
import org.simplejavamail.email.internal.InternalEmail;
import org.simplejavamail.email.internal.SubmissionRestrictions;
import org.simplejavamail.internal.util.MiscUtil;
import org.simplejavamail.internal.util.MimeTypeUtil;
import org.simplejavamail.internal.util.NamedDataSource;
import org.simplejavamail.internal.util.MessageIdFixingMimeMessage;
import org.simplejavamail.internal.util.SmtpMailboxes;

import java.io.UnsupportedEncodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

import static java.lang.Boolean.TRUE;
import static java.lang.String.format;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.Objects.requireNonNull;
import static java.util.Optional.ofNullable;
import static org.simplejavamail.internal.util.MiscUtil.valueNullOrEmpty;
import static org.simplejavamail.internal.util.MiscUtil.defaultTo;
import static org.simplejavamail.internal.util.Preconditions.checkNonEmptyArgument;

/**
 * Helper class that produces and populates a mime messages. Deals with jakarta.mail RFC MimeMessage stuff, as well as DKIM signing.
 */
public class MimeMessageHelper {

	/**
	 * Encoding used for setting body text, email address, headers, reply-to fields etc. ({@link StandardCharsets#UTF_8}).
	 */
	private static final Charset CHARACTER_ENCODING = UTF_8;
	private static final String GENERATED_CONTENT_ID_DOMAIN = "simplejavamail.generated";

	/** Projects visible reply headers without rendering, protecting or reading the source content. */
	public static MimeMessage createReplyHeaders(final Email email, final Session session, final boolean privateThreading)
			throws MessagingException, UnsupportedEncodingException {
		final boolean unavailableAuthoredView = InternalEmail.requireInternalEmail(email).isAuthoredHeaderViewUnavailable();
		final String parentId = privateThreading || unavailableAuthoredView ? null : email.getId();
		final MimeMessage message = new MessageIdFixingMimeMessage(session, parentId);
		setSubject(email, message);
		if (!unavailableAuthoredView) {
			setFrom(email, message);
			setReplyTo(email, message);
			setRecipients(email, message);
			if (!privateThreading) setReplyThreadingSource(email.getHeaders(), message);
		}
		// Only headers drive MimeMessage.reply(); a placeholder avoids materializing the original body or resources.
		message.setText("", CHARACTER_ENCODING.name());
		message.setSentDate(ofNullable(email.getSentDate()).orElseGet(Date::new));
		message.saveChanges();
		if (parentId == null || parentId.isBlank()) message.removeHeader("Message-ID");
		return message;
	}

	private static void setReplyThreadingSource(final Map<String, Collection<String>> headers, final MimeMessage message)
			throws MessagingException, UnsupportedEncodingException {
		for (final Map.Entry<String, Collection<String>> header : headers.entrySet()) {
			if ("References".equalsIgnoreCase(header.getKey()) || "In-Reply-To".equalsIgnoreCase(header.getKey())
					&& !headers.containsKey("References") && containsOneMessageIdentifier(header.getValue())) setHeader(message, header);
		}
	}

	/** JavaMail's fallback accepts an arbitrary In-Reply-To string; a single-parent reply may use exactly one usable identifier. */
	private static boolean containsOneMessageIdentifier(final Collection<String> values) {
		final String joined = values.stream().map(value -> value == null ? "" : value).collect(java.util.stream.Collectors.joining(" ")).trim();
		final int start = joined.indexOf('<');
		final int end = joined.lastIndexOf('>');
		if (start < 0 || end <= start) return false;
		try {
			if (new HeaderTokenizer(joined.substring(0, start), HeaderTokenizer.RFC822).next().getType() != HeaderTokenizer.Token.EOF
					|| new HeaderTokenizer(joined.substring(end + 1), HeaderTokenizer.RFC822).next().getType() != HeaderTokenizer.Token.EOF) return false;
			final InternetAddress[] identifiers = InternetAddress.parseHeader(joined.substring(start, end + 1), true);
			if (identifiers.length != 1 || identifiers[0].isGroup() || identifiers[0].getPersonal() != null) return false;
			identifiers[0].validate();
			return true;
		} catch (final jakarta.mail.internet.ParseException invalidIdentifier) {
			return false;
		}
	}

	/** Matches the ordinary parser's referenced-CID selection and owned snapshots, without reading unrelated attachments. */
	public static ReplyResources prepareReplyResources(final Email email, final String quotedHtml) {
		final Set<String> referenced = CidReferences.inHtml(quotedHtml);
		final Map<String, ReplyOccurrence> selected = new TreeMap<>();
		for (int index = 0; index < email.getEmbeddedImages().size(); index++) {
			addReplyResource(email.getEmbeddedImages().get(index), email.getInspection().getEmbeddedImage(index), Part.INLINE, referenced, selected);
		}
		for (int index = 0; index < email.getAttachments().size(); index++) {
			final AttachmentResource resource = email.getAttachments().get(index);
			if (!valueNullOrEmpty(resource.getContentId())) {
				addReplyResource(resource, email.getInspection().getAttachment(index), Part.ATTACHMENT, referenced, selected);
			}
		}
		final List<AttachmentResource> snapshots = new ArrayList<>();
		final List<ValueInspection> inspections = new ArrayList<>();
		for (final ReplyOccurrence occurrence : selected.values()) {
			snapshots.add(snapshotReplyResource(occurrence.resource));
			inspections.add(occurrence.inspection);
		}
		return new ReplyResources(snapshots, inspections);
	}

	/** Chosen occurrence metadata stays paired with its newly owned quote resource during helper assembly only. */
	public static final class ReplyResources {
		private final List<AttachmentResource> resources;
		private final List<ValueInspection> inspections;
		private ReplyResources(final List<AttachmentResource> resources, final List<ValueInspection> inspections) {
			this.resources = List.copyOf(resources);
			this.inspections = List.copyOf(inspections);
		}
		public List<AttachmentResource> getResources() { return resources; }
		public List<ValueInspection> getInspections() { return inspections; }
	}

	private static final class ReplyOccurrence {
		private final AttachmentResource resource;
		private final ValueInspection inspection;
		private ReplyOccurrence(final AttachmentResource resource, final ValueInspection inspection) {
			this.resource = resource;
			this.inspection = inspection;
		}
	}

	private static void addReplyResource(final AttachmentResource resource, final ValueInspection inspection, final String disposition,
			final Set<String> referenced, final Map<String, ReplyOccurrence> selected) {
		final String contentId = determineContentId(resource, disposition);
		if (referenced.contains(contentId)) {
			final ContentType type = MimeTypeUtil.parseOrDefault(resource.getDataSource().getContentType());
			if (Part.INLINE.equals(disposition) && (type.match("text/plain") || type.match("text/html") || type.match("text/calendar"))) {
				return;
			}
			final String name = determineResourceFileName(resource, disposition);
			selected.put('<' + contentId + '>', new ReplyOccurrence(resource.toBuilder().withName(name)
					.withContentId(contentId.equals(name) ? null : contentId).build(), inspection));
		}
	}

	private static AttachmentResource snapshotReplyResource(final AttachmentResource resource) {
		final DataSource source = resource.getDataSource();
		final String contentType = MimeTypeUtil.parseOrDefault(source.getContentType()).toString();
		final ByteArrayDataSource snapshot = new ByteArrayDataSource(
				MimeMessageParser.readContent(MimeMessageParser.retrieveInputStream(source)), contentType);
		snapshot.setName(resource.getName());
		ContentTransferEncoding encoding = determineResourceContentTransferEncoding(resource);
		if (encoding == null) {
			final String preferred = source instanceof EncodingAware ? ((EncodingAware) source).getEncoding() : null;
			encoding = ContentTransferEncoding.byEncoder(preferred != null ? preferred : MimeUtility.getEncoding(snapshot));
		}
		final AttachmentResource.Builder builder = AttachmentResource.builder().withName(resource.getName()).withDataSource(snapshot)
				.withDescription(resource.getDescription()).withContentId(resource.getContentId());
		return (resource.getPreEncodedContentTransferEncoding() != null
				? builder.withPreEncodedContentTransferEncoding(encoding) : builder.withContentTransferEncoding(encoding)).build();
	}

	static void setSubject(@NotNull final Email email, final MimeMessage message) throws MessagingException {
		message.setSubject(email.getSubject(), CHARACTER_ENCODING.name());
	}

	static void setFrom(@NotNull final Email email, final MimeMessage message) throws MessagingException {
		val fromRecipient = email.getFromRecipient();
		if (fromRecipient != null) {
			setAddressHeader(message, "From", new Address[]{MiscUtil.asInternetAddress(fromRecipient, CHARACTER_ENCODING)});
		}
	}

	/** Use the same header writer and reader as submission without preparing a body or generating an ID. */
	@Nullable
	public static String resolveFromHeader(final Email email, final Session session) throws MessagingException {
		if (email.getFromRecipient() == null) {
			return null;
		}
		final MimeMessage headers = new MimeMessage(session);
		setFrom(email, headers);
		final Address[] from = headers.getFrom();
		if (from == null || from.length != 1 || !(from[0] instanceof InternetAddress) || ((InternetAddress) from[0]).isGroup()) {
			throw new MessagingException("Supply one sender mailbox for the recipient check.");
		}
		return ((InternetAddress) from[0]).getAddress();
	}
	
	/**
	 * Fills the {@link Message} instance with recipients from the {@link Email}.
	 *
	 * @param email   The message in which the recipients are defined.
	 * @param message The Jakarta Mail message that needs to be filled with recipients.
	 * @throws MessagingException See {@link Message#setHeader(String, String)}
	 */
	static void setRecipients(final Email email, final Message message)
			throws MessagingException {
		final InternalEmail governed = InternalEmail.requireInternalEmail(email);
		setRecipientHeaders(email.getRecipients(), message, governed.getEnvelopeOnlyBcc());
	}

	private static void setRecipientHeaders(final List<Recipient> recipients, final Message message,
			final Set<String> envelopeOnlyBcc) throws MessagingException {
		final Map<Message.RecipientType, List<Address>> recipientsByType = new LinkedHashMap<>();
		for (final Recipient recipient : recipients) {
			if (Message.RecipientType.BCC.equals(recipient.getType()) && !envelopeOnlyBcc.isEmpty()
					&& envelopeOnlyBcc.contains(SubmissionRestrictions.mailboxKey(recipient))) {
				continue;
			}
			final Address header = SmtpMailboxes.groupMembers(recipient.getAddress()) == null
					? MiscUtil.asInternetAddress(recipient, CHARACTER_ENCODING) : new GroupHeader(recipient.getAddress());
			recipientsByType.computeIfAbsent(recipient.getType(), ignored -> new ArrayList<>()).add(header);
		}
		for (final Map.Entry<Message.RecipientType, List<Address>> entry : recipientsByType.entrySet()) {
			setAddressHeader(message, entry.getKey().toString(), entry.getValue().toArray(new Address[0]));
		}
	}

	/** Jakarta Mail would wrap a group followed by a comment in angle brackets. Keep the original header text. */
	private static final class GroupHeader extends InternetAddress {
		private static final long serialVersionUID = 1L;

		private GroupHeader(final String group) {
			setAddress(group);
		}

		@Override
		public boolean isGroup() {
			return true;
		}
	}

	/**
	 * Fills the {@link Message} instance with reply-to address(es).
	 *
	 * @param email   The message in which the recipients are defined.
	 * @param message The Jakarta Mail message that needs to be filled with reply-to addresses.
	 * @throws MessagingException See {@link Message#setHeader(String, String)}
	 */
	static void setReplyTo(@NotNull final Email email, final Message message)
			throws MessagingException {
		if (!email.getReplyToRecipients().isEmpty()) {
			val replyToAddresses = new Address[email.getReplyToRecipients().size()];
			int i = 0;
			for (val replyToRecipient : email.getReplyToRecipients()) {
				replyToAddresses[i++] = MiscUtil.asInternetAddress(replyToRecipient, CHARACTER_ENCODING);
			}
			setAddressHeader(message, "Reply-To", replyToAddresses);
		}
	}

	/**
	 * Projects only recipient headers, using the same setters as full MIME construction. Sending-limit admission needs the intended
	 * delivery count before acquiring a connection, without reading attachments, rendering bodies or generating a Message-ID.
	 */
	public static MimeMessage recipientHeaders(final Email email, final Session session) throws MessagingException {
		final MimeMessage headers = new MimeMessage(session);
		setRecipients(email, headers);
		for (final Map.Entry<String, Collection<String>> header : email.getHeaders().entrySet()) {
			if ("Newsgroups".equalsIgnoreCase(header.getKey())) {
				try {
					setHeader(headers, header);
				} catch (UnsupportedEncodingException invalidEncoding) {
					throw new MessagingException("Unable to encode a recipient header", invalidEncoding);
				}
			}
		}
		return headers;
	}

	/** Keep display names MIME-encoded even when UTF-8 is enabled for internationalized mailbox addresses. */
	private static void setAddressHeader(final Message message, final String headerName, @Nullable final Address[] addresses)
			throws MessagingException {
		final String headerValue = InternetAddress.toString(addresses, headerName.length() + 2);
		if (headerValue != null) {
			message.setHeader(headerName, headerValue);
		}
	}

	/**
	 * Fills the {@link Message} instance with the content bodies (text, html and calendar), with Content-Transfer-Encoding header taken from Email.
	 *
	 * @param email                        The message in which the content is defined.
	 * @param multipartAlternativeMessages See {@link MimeMultipart#addBodyPart(BodyPart)}
	 * @throws MessagingException See {@link BodyPart#setText(String)}, {@link BodyPart#setContent(Object, String)} and {@link MimeMultipart#addBodyPart(BodyPart)}.
	 */
	static void setTexts(@NotNull final Email email, final MimeMultipart multipartAlternativeMessages)
			throws MessagingException {
		if (email.getPlainText() != null) {
			val messagePart = new MimeBodyPart();
			messagePart.setText(email.getPlainText(), CHARACTER_ENCODING.name());
			messagePart.addHeader(MessageHeader.CONTENT_TRANSFER_ENCODING.getName(), determineContentTransferEncoder(email, email.getPlainTextContentTransferEncoding()));
			multipartAlternativeMessages.addBodyPart(messagePart);
		}
		if (email.getHTMLText() != null) {
			val messagePartHTML = new MimeBodyPart();
			messagePartHTML.setContent(email.getHTMLText(), format("text/html; charset=\"%s\"", CHARACTER_ENCODING.name()));
			messagePartHTML.addHeader(MessageHeader.CONTENT_TRANSFER_ENCODING.getName(), determineContentTransferEncoder(email, email.getHTMLTextContentTransferEncoding()));
			multipartAlternativeMessages.addBodyPart(messagePartHTML);
		}
		if (email.getCalendarText() != null) {
			val calendarMethod = requireNonNull(email.getCalendarMethod(), "calendarMethod is required when calendarText is set");
			val messagePartCalendar = new MimeBodyPart();
			messagePartCalendar.setContent(email.getCalendarText(), format("text/calendar; charset=\"%s\"; method=\"%s\"", CHARACTER_ENCODING.name(), calendarMethod));
			CalendarDataContentHandler.configure(messagePartCalendar.getDataHandler());
			messagePartCalendar.addHeader(MessageHeader.CONTENT_TRANSFER_ENCODING.getName(), determineContentTransferEncoder(email, email.getCalendarTextContentTransferEncoding()));
			multipartAlternativeMessages.addBodyPart(messagePartCalendar);
		}
	}

	private static String determineContentTransferEncoder(@NotNull Email email, @Nullable ContentTransferEncoding bodyPartContentTransferEncoding) {
		ContentTransferEncoding contentTransferEncoding = bodyPartContentTransferEncoding;
		if (contentTransferEncoding == null) {
			contentTransferEncoding = email.getContentTransferEncoding() != null
					? email.getContentTransferEncoding()
					: ContentTransferEncoding.getDefault();
		}
		return contentTransferEncoding.getEncoder();
	}

	/**
	 * Fills the {@link MimeBodyPart} instance with the content body content (text, html and calendar), with Content-Transfer-Encoding header taken from Email.
	 *
	 * @param email       The message in which the content is defined.
	 * @param messagePart The {@link MimeBodyPart} that will contain the body content (either plain text, HTML text or iCalendar text)
	 *                    and the Content-Transfer-Encoding header.
	 * @throws MessagingException See {@link BodyPart#setText(String)}, {@link BodyPart#setContent(Object, String)}.
	 */
	static void setTexts(@NotNull final Email email, final MimePart messagePart)
			throws MessagingException {
		ContentTransferEncoding bodyPartContentTransferEncoding = null;
		if (email.getPlainText() == null && email.getHTMLText() == null && email.getCalendarText() == null) {
			messagePart.setText("", CHARACTER_ENCODING.name());
		}
		if (email.getPlainText() != null) {
			messagePart.setText(email.getPlainText(), CHARACTER_ENCODING.name());
			bodyPartContentTransferEncoding = email.getPlainTextContentTransferEncoding();
		}
		if (email.getHTMLText() != null) {
			messagePart.setContent(email.getHTMLText(), format("text/html; charset=\"%s\"", CHARACTER_ENCODING.name()));
			bodyPartContentTransferEncoding = email.getHTMLTextContentTransferEncoding();
		}
		if (email.getCalendarText() != null) {
			val calendarMethod = requireNonNull(email.getCalendarMethod(), "CalendarMethod must be set when CalendarText is set");
			messagePart.setContent(email.getCalendarText(), format("text/calendar; charset=\"%s\"; method=\"%s\"", CHARACTER_ENCODING.name(), calendarMethod));
			CalendarDataContentHandler.configure(messagePart.getDataHandler());
			bodyPartContentTransferEncoding = email.getCalendarTextContentTransferEncoding();
		}
		messagePart.addHeader(MessageHeader.CONTENT_TRANSFER_ENCODING.getName(), determineContentTransferEncoder(email, bodyPartContentTransferEncoding));
	}
	
	/**
	 * If provided, adds the {@code emailToForward} as a MimeBodyPart to the mixed multipart root.
	 * <p>
	 * <strong>Note:</strong> this is done without setting {@code Content-Disposition} so email clients can choose
	 * how to display embedded forwards. Most client will show the forward as inline, some may show it as attachment.
	 */
	static void configureForwarding(@NotNull final Email email, @NotNull final MimeMultipart multipartRootMixed) throws MessagingException {
		if (email.getEmailToForward() != null) {
			final BodyPart fordwardedMessage = new MimeBodyPart();
			fordwardedMessage.setContent(email.getEmailToForward(), "message/rfc822");
			multipartRootMixed.addBodyPart(fordwardedMessage);
		}
	}

	/**
	 * Fills the {@link Message} instance with the embedded images from the {@link Email}.
	 *
	 * @param email            The message in which the embedded images are defined.
	 * @param multipartRelated The branch in the email structure in which we'll stuff the embedded images.
	 * @throws MessagingException See {@link MimeMultipart#addBodyPart(BodyPart)} and {@link #getBodyPartFromDatasource(AttachmentResource, String)}
	 */
	static void setEmbeddedImages(@NotNull final Email email, final MimeMultipart multipartRelated)
			throws MessagingException {
		for (final AttachmentResource embeddedImage : email.getEmbeddedImages()) {
			multipartRelated.addBodyPart(getBodyPartFromDatasource(embeddedImage, Part.INLINE));
		}
	}


	/**
	 * Fills the {@link Message} instance with the attachments from the {@link Email}.
	 *
	 * @param email         The message in which the attachments are defined.
	 * @param multipartRoot The branch in the email structure in which we'll stuff the attachments.
	 * @throws MessagingException See {@link MimeMultipart#addBodyPart(BodyPart)} and {@link #getBodyPartFromDatasource(AttachmentResource, String)}
	 */
	static void setAttachments(@NotNull final Email email, final MimeMultipart multipartRoot)
			throws MessagingException {
		for (final AttachmentResource attachment : email.getAttachments()) {
			multipartRoot.addBodyPart(getBodyPartFromDatasource(attachment, Part.ATTACHMENT));
		}
	}

	/**
	 * Sets all headers on the {@link Message} instance. Since we're not using a high-level JavaMail method, the JavaMail library says we need to do
	 * some encoding and 'folding' manually, to get the value right for the headers (see {@link MimeUtility}.
	 * <p>
	 * Furthermore, sets the notification flags <code>Disposition-Notification-To</code> and <code>Return-Receipt-To</code> if provided. It used
	 * JavaMail's built-in method for producing an RFC compliant email address (see {@link InternetAddress#toString()}).
	 *
	 * @param email   The message in which the headers are defined.
	 * @param message The {@link Message} on which to set the raw, encoded and folded headers.
	 * @throws UnsupportedEncodingException See {@link MimeUtility#encodeText(String, String, String)}
	 * @throws MessagingException           See {@link Message#addHeader(String, String)}
	 * @see MimeUtility#encodeText(String, String, String)
	 * @see MimeUtility#fold(int, String)
	 */
	static void setHeaders(@NotNull final Email email, final Message message)
			throws UnsupportedEncodingException, MessagingException {

		// add headers (for raw message headers we need to 'fold' them using MimeUtility
		for (val header : email.getHeaders().entrySet()) {
			if (OutgoingHeaderRoles.shouldEmit(email, header.getKey())) setHeader(message, header);
		}

		if (TRUE.equals(email.getUseDispositionNotificationTo())) {
			final List<Recipient> destinations = checkNonEmptyArgument(email.getDispositionNotificationToRecipients(), "dispositionNotificationTo");
			final Address[] addresses = destinations.stream()
					.map(recipient -> MiscUtil.asInternetAddress(recipient, CHARACTER_ENCODING)).toArray(Address[]::new);
			setAddressHeader(message, MessageHeader.DISPOSITION_NOTIFICATION_TO.getName(), addresses);
		}
		if (TRUE.equals(email.getUseReturnReceiptTo())) {
			final List<Recipient> destinations = checkNonEmptyArgument(email.getReturnReceiptToRecipients(), "returnReceiptTo");
			final Address[] addresses = destinations.stream()
					.map(recipient -> MiscUtil.asInternetAddress(recipient, CHARACTER_ENCODING)).toArray(Address[]::new);
			setAddressHeader(message, MessageHeader.RETURN_RECEIPT_TO.getName(), addresses);
		}	}

	private static void setHeader(Message message, Map.Entry<String, Collection<String>> header) throws UnsupportedEncodingException, MessagingException {
		for (final String headerValue : header.getValue()) {
			final String headerName = header.getKey();
			final String headerValueEncoded = MimeUtility.encodeText(headerValue != null ? headerValue : "", CHARACTER_ENCODING.name(), null);
			final String foldedHeaderValue = MimeUtility.fold(headerName.length() + 2, headerValueEncoded);
			message.addHeader(header.getKey(), foldedHeaderValue);
		}
	}

	/**
	 * Helper method which generates a {@link BodyPart} from an {@link AttachmentResource} (from its {@link DataSource}) and a disposition type
	 * ({@link Part#INLINE} or {@link Part#ATTACHMENT}). With this the attachment data can be converted into objects that fit in the email structure.
	 * <p>
	 * For every attachment and embedded image a header needs to be set.
	 *
	 * @param attachmentResource An object that describes the attachment and contains the actual content data.
	 * @param dispositionType    The type of attachment, {@link Part#INLINE} or {@link Part#ATTACHMENT} .
	 *
	 * @return An object with the attachment data read for placement in the email structure.
	 * @throws MessagingException All BodyPart setters.
	 */
	private static BodyPart getBodyPartFromDatasource(final AttachmentResource attachmentResource, final String dispositionType)
			throws MessagingException {
		final BodyPart attachmentPart = createMimeBodyPart(attachmentResource);
		// setting headers isn't working nicely using the javax mail API, so let's do that manually
		final ResourcePartMetadata resourcePartMetadata = determineResourcePartMetadata(attachmentResource, dispositionType);
		attachmentPart.setDataHandler(new DataHandler(new NamedDataSource(resourcePartMetadata.fileName, attachmentResource.getDataSource())));
		attachmentPart.setFileName(resourcePartMetadata.fileName);
		attachmentPart.setHeader("Content-Type", determineResourceContentType(attachmentResource, resourcePartMetadata.fileName));
		attachmentPart.setHeader("Content-ID", format("<%s>", resourcePartMetadata.contentId));

		attachmentPart.setHeader("Content-Description", determineAttachmentDescription(attachmentResource));
		final ContentTransferEncoding contentTransferEncoding = determineResourceContentTransferEncoding(attachmentResource);
		if (contentTransferEncoding != null) {
			attachmentPart.setHeader("Content-Transfer-Encoding", contentTransferEncoding.getEncoder());
		}
		attachmentPart.setDisposition(dispositionType);
		return attachmentPart;
	}

	private static String determineResourceContentType(final AttachmentResource attachmentResource, final String fileName) {
		final ContentType contentType = MimeTypeUtil.parseOrDefault(attachmentResource.getDataSource().getContentType());
		final ParameterList parameters = contentType.getParameterList();
		for (final String name : Collections.list(parameters.getNames())) {
			if (name.equals("name") || name.startsWith("name*") || name.equals("filename") || name.startsWith("filename*")) {
				parameters.remove(name);
			}
		}
		parameters.set("name", fileName);
		return contentType.toString();
	}

	private static BodyPart createMimeBodyPart(final AttachmentResource attachmentResource) {
		final ContentTransferEncoding preEncodedContentTransferEncoding = attachmentResource.getPreEncodedContentTransferEncoding();
		if (preEncodedContentTransferEncoding != null) {
			return new PreencodedMimeBodyPart(preEncodedContentTransferEncoding.getEncoder());
		}
		return new MimeBodyPart();
	}

	@Nullable
	private static ContentTransferEncoding determineResourceContentTransferEncoding(final AttachmentResource attachmentResource) {
		return attachmentResource.getPreEncodedContentTransferEncoding() != null
				? attachmentResource.getPreEncodedContentTransferEncoding()
				: attachmentResource.getContentTransferEncoding();
	}

	/**
	 * Determines the right resource name and optionally attaches the correct extension to the name. The result is mime encoded.
	 */
	static String determineResourceName(final AttachmentResource attachmentResource, String dispositionType, final boolean encodeResourceName, final boolean isContentID) {
		if (isContentID) {
			return determineResourcePartMetadata(attachmentResource, dispositionType).contentId;
		}
		final String resourceName = determineResourceFileName(attachmentResource, dispositionType);
		return encodeResourceName ? MiscUtil.encodeText(resourceName) : resourceName;
	}

	private static ResourcePartMetadata determineResourcePartMetadata(final AttachmentResource attachmentResource, final String dispositionType) {
		return new ResourcePartMetadata(
				determineResourceFileName(attachmentResource, dispositionType),
				determineContentId(attachmentResource, dispositionType));
	}

	private static String determineResourceFileName(final AttachmentResource attachmentResource, String dispositionType) {
		final String datasourceName = attachmentResource.getDataSource().getName();

		String resourceName;

		if (!valueNullOrEmpty(attachmentResource.getName())) {
			resourceName = attachmentResource.getName();
		} else if (!valueNullOrEmpty(datasourceName)) {
			resourceName = datasourceName;
		} else {
			resourceName = "resource" + UUID.randomUUID();
		}

		// if there is no extension on the name, but there is on the datasource name, then add it to the name
		if (!valueNullOrEmpty(datasourceName) && dispositionType.equals(Part.ATTACHMENT)) {
			resourceName = possiblyAddExtension(datasourceName, resourceName);
		}
		return resourceName;
	}

	private static String determineContentId(final AttachmentResource attachmentResource, final String dispositionType) {
		final String explicitContentId = normalizeContentId(attachmentResource.getContentId());
		if (!valueNullOrEmpty(explicitContentId)) {
			return explicitContentId;
		}
		if (dispositionType.equals(Part.ATTACHMENT)) {
			return generateAttachmentContentId();
		}
		return normalizeContentId(determineResourceFileName(attachmentResource, dispositionType));
	}

	private static String generateAttachmentContentId() {
		return "sjm-" + UUID.randomUUID() + "@" + GENERATED_CONTENT_ID_DOMAIN;
	}

	@Nullable
	private static String normalizeContentId(@Nullable final String contentId) {
		if (valueNullOrEmpty(contentId)) {
			return null;
		}
		String normalized = contentId.trim();
		if (normalized.startsWith("<") && normalized.endsWith(">") && normalized.length() > 1) {
			normalized = normalized.substring(1, normalized.length() - 1);
		}
		if (normalized.contains("\r") || normalized.contains("\n") || normalized.contains("<") || normalized.contains(">")) {
			throw new IllegalArgumentException("Content-ID must not contain CR/LF or angle brackets inside the value");
		}
		return normalized;
	}

	@NotNull
	private static String possiblyAddExtension(final String datasourceName, String resourceName) {
		@SuppressWarnings("UnnecessaryLocalVariable")
		final String possibleFilename = datasourceName;
		if (!resourceName.contains(".") && possibleFilename.contains(".")) {
			final String extension = possibleFilename.substring(possibleFilename.lastIndexOf("."));
			if (!resourceName.endsWith(extension)) {
				resourceName += extension;
			}
		}
		return resourceName;
	}

	@Nullable
	private static String determineAttachmentDescription(AttachmentResource attachmentResource) {
		return ofNullable(attachmentResource.getDescription()).map(MiscUtil::encodeText).orElse(null);
	}

	private static class ResourcePartMetadata {
		private final String fileName;
		private final String contentId;

		private ResourcePartMetadata(final String fileName, final String contentId) {
			this.fileName = fileName;
			this.contentId = contentId;
		}
	}
}
