package org.simplejavamail.api.email;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption;
import org.simplejavamail.api.email.config.DeliveryStatusNotification.ReturnOption;
import org.simplejavamail.api.internal.clisupport.model.Cli;
import org.simplejavamail.api.internal.clisupport.model.CliBuilderApiType;

import java.util.Collection;
import java.util.List;

/**
 * Constrained builder for an {@link Email} whose complete, existing EML representation must be submitted without rebuilding its MIME content.
 * <p>
 * The resulting object remains an ordinary {@code Email}: all getters expose a parsed view for inspection, and every existing Mailer send API accepts it.
 * Those parsed values are not a second editable source, however; the original EML bytes remain authoritative. Copying the result through
 * {@link EmailStartingBuilder#copying(Email)} intentionally creates an ordinary composed email and gives up exact-byte preservation.
 * That copy also makes no guarantee that an already applied signature remains valid; copying does not automatically remove or re-sign it.
 * Reuse the original exact Email for unchanged resubmission, or start another exact builder from the authoritative finalized input when
 * supplying a new explicit envelope.
 * <p>
 * Building also populates the existing S/MIME and OpenPGP inspection getters using available incoming-message support. This can verify a
 * self-contained signature, but it does not select receive keys. Unestablished outcomes remain {@code UNKNOWN}; established missing-key and
 * failure results retain their own statuses. Missing optional inspection modules do not by themselves prevent exact submission. These facts
 * do not replace the raw parsed body, headers or attachments, and reading the getters performs no further inspection.
 * <p>
 * Supply the delivery addresses, optional sender and any choices about delivery notifications, onward TLS and recipient rejection.
 * You can restore them together with {@link #withDeliveryEnvelope(SmtpDeliveryEnvelope)}. To, Cc and Bcc headers never determine
 * who receives the message. Check the original EML before submitting it because every header reaches the server, including
 * {@code Bcc}, {@code Resent-Bcc} and {@code Content-Length}.
 * <p>
 * Mailer defaults, overrides, content validation, embedded-image resolution, MIME rebuilding, and outgoing DKIM/S/MIME/OpenPGP transformations are
 * bypassed because they would contradict exact submission. Incoming protection inspection only supplies facts; it never replaces the authoritative
 * source or decrypts unrelated attachments. Use ordinary conversion to select receive keys or obtain an editable, opened content view.
 * A transport adapter must explicitly support full-byte preservation; the bundled Angus Mail adapter does.
 * <p>
 * Factory-scoped locked configuration is not an ordinary template and is not bypassed. Compatible envelope requirements, such as an archive recipient,
 * still apply. Matching original headers can satisfy readable-header locks, but duplicate Subject, From, or Reply-To fields prevent confirming a lock
 * on that field. A single Reply-To field can still contain multiple addresses. Requirements that cannot be satisfied without changing preserved content
 * are rejected instead of rewriting these bytes.
 */
@Cli.BuilderApiNode(builderApiType = CliBuilderApiType.EMAIL)
public interface ExactEmailBuilder {

	/**
	 * Restore all the delivery instructions saved with an EML file, including recipients absent from its headers.
	 * This replaces the sender, recipient list, shared delivery choices and any requirement to honor the notification
	 * request. The worker's own applicable configuration locks still apply at send time.
	 * <pre>{@code
	 * Email invoice = mail.emailBuilder().startingFromExactEml(savedBytes)
	 *     .withDeliveryEnvelope(savedEnvelope)
	 *     .buildEmail();
	 * }</pre>
	 *
	 * @param envelope the saved instructions with at least one recipient
	 * @return this builder
	 * @throws IllegalArgumentException if the envelope is empty or an address is not a single mailbox
	 * @see Email#getDeliveryEnvelope()
	 */
	@Cli.ExcludeApi(reason = "Use the individual envelope options on the command line")
	@NotNull ExactEmailBuilder withDeliveryEnvelope(@NotNull SmtpDeliveryEnvelope envelope);

	/**
	 * Clear the complete saved envelope, including its notification requirement. Choose new recipients before building.
	 * Applicable configuration locks still apply at send time.
	 * @return this builder
	 * @see #withDeliveryEnvelope(SmtpDeliveryEnvelope)
	 */
	@Cli.ExcludeApi(reason = "A fresh exact-email CLI builder has no delivery envelope to clear")
	@NotNull ExactEmailBuilder clearDeliveryEnvelope();

	/**
	 * @return the current instructions, or {@code null} while there are no envelope recipients
	 * @see #withDeliveryEnvelope(SmtpDeliveryEnvelope)
	 */
	@Nullable SmtpDeliveryEnvelope getDeliveryEnvelope();

    /**
     * Replaces all supplied SMTP-delivery choices without changing the authoritative EML bytes.
     * Earlier group choices are discarded. Exact Emails bypass ordinary defaults and overrides;
     * applicable mandatory locks and provider fallback still apply. Recipient-specific NOTIFY remains on envelope recipients.
     * @param config Immutable SMTP envelope choices.
     * @return This builder.
     * @throws IllegalArgumentException if the saved envelope requires a notification request that the new group omits
     * @see #withDeliveryEnvelope(SmtpDeliveryEnvelope)
     */
    @Cli.ExcludeApi(reason = "The CLI uses its internal exact-envelope adapter")
    ExactEmailBuilder withSmtpDeliveryOptions(@NotNull SmtpDeliveryOptions config);
    /** Returns only the supplied envelope group.
     * @see #withSmtpDeliveryOptions(SmtpDeliveryOptions) */
    @NotNull SmtpDeliveryOptions getSmtpDeliveryOptions();
    /** Removes the supplied group; preserved bytes and envelope recipients remain.
     * @throws IllegalArgumentException if the saved envelope requires delivery notifications
     * @see #withSmtpDeliveryOptions(SmtpDeliveryOptions) */
    @Cli.ExcludeApi(reason = "A fresh exact CLI builder has no SMTP-delivery choices")
    ExactEmailBuilder useConfiguredSmtpDeliveryOptions();

	/**
	 * Appends one or more SMTP-envelope recipients in argument order, without deduplication. Every value must contain exactly one valid mailbox.
	 *
	 * @param recipientAddresses Mailbox addresses to append to the SMTP envelope.
	 * @return This builder.
	 */
	ExactEmailBuilder withEnvelopeRecipients(@NotNull String @NotNull ... recipientAddresses);

	/**
	 * Appends SMTP-envelope recipients in iteration order, without deduplication.
	 *
	 * @param recipientAddresses Mailbox addresses to append to the SMTP envelope.
	 * @return This builder.
	 */
	@Cli.ExcludeApi(reason = "The String array overload is used by the CLI")
	ExactEmailBuilder withEnvelopeRecipients(@NotNull Collection<String> recipientAddresses);

	/**
	 * Appends recipients, retaining their per-recipient NOTIFY preferences. Each address must be one valid mailbox. Names, recipient types and
	 * S/MIME certificates do not change the exact MIME bytes. Duplicate addresses retain their individual preferences and argument order.
	 * @see IRecipientBuilder#withDeliveryStatusNotificationNotifyOptions(org.simplejavamail.api.email.config.DeliveryStatusNotification.NotifyOption...)
	 */
	@Cli.ExcludeApi(reason = "Recipient-specific policies use the Java recipient builders; the CLI supports the shared Email NOTIFY preference")
	ExactEmailBuilder withEnvelopeRecipients(@NotNull Recipient @NotNull ... recipients);

	/**
	 * Removes the configured envelope recipients without changing any recipient headers in the preserved EML.
	 * Supply at least one new envelope recipient before building another Email. Previously built Emails remain unchanged.
	 * @return This builder.
	 * @see #withEnvelopeRecipients(String...)
	 */
	@Cli.ExcludeApi(reason = "A fresh exact-email CLI builder has no envelope recipients to clear")
	ExactEmailBuilder clearEnvelopeRecipients();

	/**
	 * Returns a detached, modifiable copy of the configured envelope recipients, including their preferences, order and duplicates.
	 * Changing this list does not configure the builder or change previously built Emails.
	 * @see #withEnvelopeRecipients(Recipient...)
	 */
	@NotNull
	List<Recipient> getEnvelopeRecipients();

	/**
	 * Sets the optional SMTP-envelope sender, which must contain exactly one valid mailbox. Calling this method again replaces the previous value.
	 *
	 * @param senderAddress Mailbox address to use as the SMTP envelope sender.
	 * @return This builder.
	 */
	ExactEmailBuilder withEnvelopeSender(@NotNull String senderAddress);

	/**
	 * Removes the explicit envelope sender so the transport can use its normal Session or message-sender fallback.
	 * This does not request an empty SMTP sender and does not restore a historical Return-Path header as an explicit sender.
	 * @return This builder.
	 * @see #withEnvelopeSender(String)
	 */
	@Cli.ExcludeApi(reason = "A fresh exact-email CLI builder has no explicit envelope sender to clear")
	ExactEmailBuilder clearEnvelopeSender();

	/**
	 * Returns the explicit envelope sender, or {@code null} when the transport will choose its fallback.
	 * @see #withEnvelopeSender(String)
	 */
	@Nullable
	Recipient getEnvelopeSender();

	/**
	 * Returns any clear delivery report parsed from the authoritative EML. This does not decrypt or rewrite the original message.
	 * @see Email#getDeliveryStatusReport()
	 */
	@Nullable
	DeliveryStatusReport getDeliveryStatusReport();

	/**
	 * Builds an {@link Email} whose existing getters expose the parsed EML fields while the original bytes remain authoritative for conversion,
	 * rehearsal, and sending. At least one explicit envelope recipient is required.
	 *
	 * @return The canonical Email carrying the exact source and explicit SMTP envelope.
	 */
	@Cli.ExcludeApi(reason = "The CLI builds the email after applying its options")
	Email buildEmail();
}
