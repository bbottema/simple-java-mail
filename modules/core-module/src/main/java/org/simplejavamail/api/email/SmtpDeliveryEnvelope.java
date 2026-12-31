package org.simplejavamail.api.email;

import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import lombok.EqualsAndHashCode;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.internal.util.SmtpMailboxes;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

import static java.util.Objects.requireNonNull;

/**
 * Inspect where a message goes and which delivery instructions accompany it. An invoice can go to an archive
 * mailbox that never appears in its headers. Each address has its own entry, even when it occurs twice.
 * Save this snapshot alongside the EML if you store them separately.
 * <p>
 * Use {@link org.simplejavamail.api.mailer.Mailer#previewDeliveryEnvelope(Email)} to check a draft across its routes,
 * {@link Email#getDeliveryEnvelope()} on a finished exact Email or {@link MailRehearsal#getDeliveryEnvelope()}
 * on a rehearsal. The snapshot contains no message content, certificates or connection settings. Your application
 * should protect the addresses it stores, including any hidden recipients.
 *
 * @see ExactEmailBuilder#withDeliveryEnvelope(SmtpDeliveryEnvelope)
 */
@EqualsAndHashCode
public final class SmtpDeliveryEnvelope implements Serializable {
	private static final long serialVersionUID = 1L;

	@Nullable private final String sender;
	@NotNull private final List<Recipient> recipients;
	@NotNull private final SmtpDeliveryOptions smtpDeliveryOptions;
	private final boolean deliveryStatusNotificationRequired;

	private SmtpDeliveryEnvelope(final Builder builder) {
		sender = builder.sender;
		recipients = builder.recipients;
		smtpDeliveryOptions = builder.smtpDeliveryOptions;
		deliveryStatusNotificationRequired = builder.deliveryStatusNotificationRequired;
		if (deliveryStatusNotificationRequired && smtpDeliveryOptions.getDeliveryStatusNotification() == null) {
			throw new IllegalArgumentException("A mandatory delivery notification needs a request. "
					+ "Supply its settings through withSmtpDeliveryOptions(...).");
		}
	}

	/** Start here to restore an envelope from fields saved by your application. */
	@NotNull
	public static Builder builder() {
		return new Builder();
	}

	/** Make an independent builder holding every delivery instruction in this snapshot. */
	@NotNull
	public Builder toBuilder() {
		return new Builder(this);
	}

	/**
	 * The explicit bounce address, or {@code null} if the provider chooses the sender.
	 * @see Builder#withSender(String)
	 */
	@Nullable
	public String getSender() {
		return sender;
	}

	/**
	 * Every delivery address and its notification preference in an immutable ordered list.
	 * @see Builder#withRecipients(List)
	 */
	@NotNull
	public List<Recipient> getRecipients() {
		return recipients;
	}

	/**
	 * Shared delivery choices for this submission.
	 * @see Builder#withSmtpDeliveryOptions(SmtpDeliveryOptions)
	 */
	@NotNull
	public SmtpDeliveryOptions getSmtpDeliveryOptions() {
		return smtpDeliveryOptions;
	}

	/**
	 * Whether the sending provider must honor the shared delivery notification request.
	 * @see Builder#withDeliveryStatusNotificationRequired(boolean)
	 */
	public boolean isDeliveryStatusNotificationRequired() {
		return deliveryStatusNotificationRequired;
	}

	/** Restore the same mailbox view for snapshots written before named groups were expanded. */
	private Object readResolve() {
		return toBuilder().withRecipients(recipients).build();
	}

	@Override
	public String toString() {
		return "SmtpDeliveryEnvelope{recipientCount=" + recipients.size()
				+ ", deliveryStatusNotificationRequired=" + deliveryStatusNotificationRequired + "}";
	}

	/** Reconstruct the fields you saved with the EML. Each setter replaces just that part of the envelope. */
	public static final class Builder {
		private String sender;
		private List<Recipient> recipients = List.of();
		private SmtpDeliveryOptions smtpDeliveryOptions = SmtpDeliveryOptions.builder().build();
		private boolean deliveryStatusNotificationRequired;

		private Builder() { }

		private Builder(final SmtpDeliveryEnvelope source) {
			sender = source.sender;
			recipients = source.recipients;
			smtpDeliveryOptions = source.smtpDeliveryOptions;
			deliveryStatusNotificationRequired = source.deliveryStatusNotificationRequired;
		}

		/**
		 * Set the bounce mailbox used for SMTP delivery. Leave it unset to let the sending provider choose
		 * the sender. The visible From header stays in the EML.
		 *
		 * @param sender one mailbox address
		 * @return this builder
		 */
		@NotNull
		public Builder withSender(@NotNull final String sender) {
			this.sender = requireNonNull(sender, "sender");
			return this;
		}

		/** @see #withSender(String) */
		@Nullable
		public String getSender() { return sender; }

		/** @see #withSender(String) */
		@NotNull
		public Builder clearSender() {
			sender = null;
			return this;
		}

		/**
		 * Supply the complete delivery list in order, including hidden recipients. If a mailbox occurs twice,
		 * each occurrence keeps its own notification preference. A named address group contributes its members in
		 * order, each with the group's preference. Trailing whitespace or a comment does not change the members.
		 * Supply a separate entry for each group or mailbox. A list address managed by the relay counts once. The snapshot drops display names,
		 * To/Cc/Bcc roles and certificates. An empty preview can have no recipients. Restoring exact mail
		 * requires at least one recipient and validates each address as a single mailbox.
		 *
		 * @param recipients addresses and preferences to copy
		 * @return this builder
		 * @throws IllegalArgumentException if a group has no name, contains another group or cannot be parsed
		 */
		@NotNull
		public Builder withRecipients(@NotNull final List<Recipient> recipients) {
			final List<Recipient> addresses = new ArrayList<>(recipients.size());
			for (final Recipient recipient : recipients) {
				appendMailboxes(addresses, requireNonNull(recipient, "recipient"));
			}
			this.recipients = List.copyOf(addresses);
			return this;
		}

		private static void appendMailboxes(final List<Recipient> target, final Recipient recipient) {
			try {
				final InternetAddress[] members = SmtpMailboxes.groupMembers(recipient.getAddress());
				if (members == null) {
					target.add(mailbox(recipient.getAddress(), recipient));
					return;
				}
				for (InternetAddress member : members) {
					target.add(mailbox(member.getAddress(), recipient));
				}
			} catch (AddressException invalidGroup) {
				throw new IllegalArgumentException("Cannot resolve the SMTP address group. Supply the individual mailboxes.", invalidGroup);
			}
		}

		private static Recipient mailbox(final String address, final Recipient source) {
			return new Recipient(null, address, null, null, source.getDeliveryStatusNotificationNotifyOptions());
		}

		/** @see #withRecipients(List) */
		@NotNull
		public List<Recipient> getRecipients() { return recipients; }

		/** @see #withRecipients(List) */
		@NotNull
		public Builder clearRecipients() {
			recipients = List.of();
			return this;
		}

		/**
		 * Supply the shared delivery notification request, onward TLS requirement and recipient rejection
		 * choice together. A fixed envelope ID travels with the request. Automatic IDs are assigned at send time.
		 *
		 * @param options the complete shared settings
		 * @return this builder
		 * @see #withDeliveryStatusNotificationRequired(boolean)
		 */
		@NotNull
		public Builder withSmtpDeliveryOptions(@NotNull final SmtpDeliveryOptions options) {
			smtpDeliveryOptions = requireNonNull(options, "options");
			return this;
		}

		/** @see #withSmtpDeliveryOptions(SmtpDeliveryOptions) */
		@NotNull
		public SmtpDeliveryOptions getSmtpDeliveryOptions() { return smtpDeliveryOptions; }

		/** @see #withSmtpDeliveryOptions(SmtpDeliveryOptions) */
		@NotNull
		public Builder clearSmtpDeliveryOptions() {
			return withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().build());
		}

		/**
		 * Restore whether the sender required its shared notification request to be honored. With this choice
		 * enabled the provider must refuse submission when the server lacks DSN support. A fixed envelope ID,
		 * individual recipient preferences or a lock on the sending Mailer can still require DSN independently.
		 *
		 * @param required whether the shared request is mandatory
		 * @return this builder
		 * @see #withSmtpDeliveryOptions(SmtpDeliveryOptions)
		 */
		@NotNull
		public Builder withDeliveryStatusNotificationRequired(final boolean required) {
			deliveryStatusNotificationRequired = required;
			return this;
		}

		/** @see #withDeliveryStatusNotificationRequired(boolean) */
		public boolean isDeliveryStatusNotificationRequired() { return deliveryStatusNotificationRequired; }

		/** @see #withDeliveryStatusNotificationRequired(boolean) */
		@NotNull
		public Builder clearDeliveryStatusNotificationRequired() {
			return withDeliveryStatusNotificationRequired(false);
		}

		/**
		 * @return a detached envelope for storage or for an exact Email builder
		 * @throws IllegalArgumentException when a mandatory notification has no shared request
		 */
		@NotNull
		public SmtpDeliveryEnvelope build() { return new SmtpDeliveryEnvelope(this); }
	}
}
