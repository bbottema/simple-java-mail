package org.simplejavamail.mailer.internal;

import lombok.Builder;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.mailer.EmailTooBigException;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.api.mailer.spi.DeliveryRecipient;
import org.simplejavamail.email.internal.InternalEmail;

import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;

/** Library-owned immutable implementation of {@link MailRehearsal}. */
@ApiStatus.Internal
public final class MailRehearsalImpl implements MailRehearsal {

	private static final long serialVersionUID = 1L;

	@NotNull private final Email effectiveEmail;
	private final byte @NotNull [] emlBytes;
	@Nullable private final String emailId;
	@Nullable private final String envelopeSender;
	@NotNull private final List<String> envelopeRecipients;
	// Keep the existing serialized fields. The typed envelope reuses the same immutable recipient list.
	@NotNull private final List<Recipient> envelopeRecipientDetails;
	@Nullable private final transient SmtpDeliveryEnvelope deliveryEnvelope;
	// Null identifies older snapshots that did not record the Jakarta Mail address family.
	@Nullable private final Boolean nonSmtpRecipients;
	@Nullable private final Integer maximumEmailSize;
	private final boolean missingSizePolicy;
	private final boolean fullRehearsal;

	/** Copies and validates the supplied observations; it performs no send work. */
	@Builder
	private MailRehearsalImpl(@NotNull final Email effectiveEmail,
			final byte @NotNull [] emlBytes,
			@Nullable final String emailId,
			@Nullable final String envelopeSender,
			@NotNull final List<String> envelopeRecipients,
			final boolean nonSmtpRecipients,
			@Nullable final List<DeliveryRecipient> recipientOptions,
			@Nullable final Integer maximumEmailSize,
			final boolean missingSizePolicy,
			final boolean fullRehearsal) {
		this.effectiveEmail = requireNonNull(effectiveEmail, "effectiveEmail");
		this.emlBytes = requireNonNull(emlBytes, "emlBytes").clone();
		this.emailId = emailId;
		this.envelopeSender = envelopeSender;
		// A NewsAddress can look exactly like a mailbox in the address-only preview.
		this.nonSmtpRecipients = nonSmtpRecipients;
		this.deliveryEnvelope = nonSmtpRecipients ? null
				: deliveryEnvelope(effectiveEmail, envelopeSender, envelopeRecipients, recipientOptions);
		this.envelopeRecipientDetails = deliveryEnvelope == null ? List.of() : deliveryEnvelope.getRecipients();
		this.envelopeRecipients = deliveryEnvelope == null ? List.copyOf(envelopeRecipients)
				: envelopeRecipientDetails.stream().map(Recipient::getAddress).collect(java.util.stream.Collectors.toUnmodifiableList());
		this.maximumEmailSize = maximumEmailSize;
		this.missingSizePolicy = missingSizePolicy;
		this.fullRehearsal = fullRehearsal;
	}

	/** Rehearsals and custom handoffs expose the same prepared addresses and per-occurrence options. */
	static SmtpDeliveryEnvelope deliveryEnvelope(final Email email, @Nullable final String sender,
			final List<String> envelopeRecipients, @Nullable final List<DeliveryRecipient> options) {
		// PreparedMail supplies either an entry for every occurrence or an empty list when all inherit.
		if (options != null && !options.isEmpty() && options.size() != envelopeRecipients.size()) {
			throw new IllegalArgumentException("Match each notification preference to one envelope recipient in submission order.");
		}
		final List<Recipient> details = new ArrayList<>(envelopeRecipients.size());
		for (int index = 0; index < envelopeRecipients.size(); index++) {
			details.add(new Recipient(null, envelopeRecipients.get(index), null, null,
					options == null || options.isEmpty() ? List.of() : options.get(index).getNotifyOptions()));
		}
		return InternalEmail.requireInternalEmail(email).deliveryEnvelope(sender, details);
	}

	/** Earlier snapshots stored the addresses and effective Email separately. Restore preferences by occurrence, never by address. */
	private Object readResolve() {
		final boolean legacy = envelopeRecipientDetails == null;
		final List<Recipient> recipients = legacy
				? SessionBasedEmailToMimeMessageConverter.emailRecipientsInEnvelopeOrder(effectiveEmail)
				: envelopeRecipientDetails;
		final List<DeliveryRecipient> options = new ArrayList<>();
		if (recipients.size() == envelopeRecipients.size()) {
			for (int index = 0; index < recipients.size(); index++) {
				options.add(new DeliveryRecipient(envelopeRecipients.get(index), recipients.get(index).getDeliveryStatusNotificationNotifyOptions()));
			}
		} else if (recipients.stream().anyMatch(recipient -> !recipient.getDeliveryStatusNotificationNotifyOptions().isEmpty())) {
			throw new IllegalArgumentException("The saved rehearsal cannot match each notification setting to a delivery address. Run mailer.rehearse(email) again.");
		}
		return builder()
				.effectiveEmail(effectiveEmail)
				.emlBytes(emlBytes)
				.emailId(emailId)
				.envelopeSender(envelopeSender)
				.envelopeRecipients(envelopeRecipients)
				.nonSmtpRecipients(nonSmtpRecipients != null ? nonSmtpRecipients : hasUnclassifiedNewsDestinations())
				.recipientOptions(options)
				.maximumEmailSize(maximumEmailSize)
				.missingSizePolicy(legacy || missingSizePolicy)
				.fullRehearsal(fullRehearsal)
				.build();
	}

	// Older serializations flattened Jakarta Mail's Newsgroups entries into the same list as SMTP mailboxes.
	private boolean hasUnclassifiedNewsDestinations() {
		return effectiveEmail.getOverrideReceivers().isEmpty()
				&& effectiveEmail.getHeaders().keySet().stream().anyMatch("Newsgroups"::equalsIgnoreCase);
	}

	/** Finalization depends on both the captured size policy and the internal source that owns the rendered bytes. */
	@NotNull
	public static MailRehearsalImpl requireFullRehearsal(@NotNull final MailRehearsal rehearsal) {
		if (!(requireNonNull(rehearsal, "rehearsal") instanceof MailRehearsalImpl)) {
			throw new IllegalArgumentException("Use mailer.rehearse(email) to supply a Simple Java Mail rehearsal with its original size policy.");
		}
		final MailRehearsalImpl snapshot = (MailRehearsalImpl) rehearsal;
		if (!snapshot.fullRehearsal) {
			throw new IllegalArgumentException("A base preview skips message protection and size checks. "
					+ "Use mailer.rehearse(email) before saving a finished message.");
		}
		return snapshot;
	}

	/** Finish a composed body's last line as SMTP would. Leave malformed line endings for the exact builder to reject. */
	public byte @NotNull [] getOutboundBytes() {
		if (InternalEmail.requireInternalEmail(effectiveEmail).isExactEml() || endsWithLineBreak()) {
			return getEmlBytes();
		}
		final int size = Math.addExact(emlBytes.length, 2);
		if (missingSizePolicy) {
			throw new IllegalArgumentException("This older rehearsal needs a final line break but did not retain the Mailer's size limit. "
					+ "Run mailer.rehearse(email) again before saving this message.");
		}
		if (maximumEmailSize != null && size > maximumEmailSize) {
			throw new EmailTooBigException(size, maximumEmailSize);
		}
		final byte[] terminated = java.util.Arrays.copyOf(emlBytes, size);
		terminated[size - 2] = '\r';
		terminated[size - 1] = '\n';
		return terminated;
	}

	private boolean endsWithLineBreak() {
		return emlBytes.length == 0 || emlBytes[emlBytes.length - 1] == '\r' || emlBytes[emlBytes.length - 1] == '\n';
	}

	/** @see MailRehearsal#getEffectiveEmail() */
	@Override
	@NotNull
	public Email getEffectiveEmail() {
		return effectiveEmail;
	}

	/** @see MailRehearsal#getEmlBytes() */
	@Override
	public byte @NotNull [] getEmlBytes() {
		return emlBytes.clone();
	}

	/** @see MailRehearsal#getEncodedSize() */
	@Override
	public long getEncodedSize() {
		return emlBytes.length;
	}

	/** @see MailRehearsal#getEmailId() */
	@Override
	@Nullable
	public String getEmailId() {
		return emailId;
	}

	/** @see MailRehearsal#getEnvelopeSender() */
	@Override
	@Nullable
	public String getEnvelopeSender() {
		return envelopeSender;
	}

	/** @see MailRehearsal#getEnvelopeRecipients() */
	@Override
	@NotNull
	public List<String> getEnvelopeRecipients() {
		return envelopeRecipients;
	}

	/** @see MailRehearsal#getDeliveryEnvelope() */
	@Override
	@NotNull
	public SmtpDeliveryEnvelope getDeliveryEnvelope() {
		if (deliveryEnvelope == null) {
			throw new IllegalArgumentException("The prepared recipients include a non-SMTP destination such as a newsgroup. "
					+ "Remove it or use withOverrideReceivers(...) to supply the complete SMTP delivery list, then rehearse again.");
		}
		return deliveryEnvelope;
	}

	/** @see MailRehearsal#isFullRehearsal() */
	@Override
	public boolean isFullRehearsal() {
		return fullRehearsal;
	}
}
