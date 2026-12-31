package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.integration.MailIntegration;

import java.io.Serializable;
import java.util.List;

/**
 * Inspect the email your Mailer prepared without sending it. For example, use {@link #getEncodedSize()}
 * to check the size of an invoice including its attachments, or {@link #getEmlBytes()} to export a copy.
 * If you only need to check that preparation succeeds, use {@link Mailer#validate(Email)}.
 * <p>
 * Sending the draft later can produce different dates, MIME boundaries, Message-IDs or signatures.
 * To send the approved version, pass a full rehearsal to {@link MailIntegration#finalizeForQueue(MailRehearsal)}.
 * Use the returned Email for the archive too, since finalization can add a final line break.
 * An exact email already preserves its supplied bytes.
 * <p>
 * You can keep this immutable snapshot after the Mailer closes. Its {@link #getEffectiveEmail() effective Email}
 * can still refer to the original attachment sources. Keep them available if you intend to read them again.
 *
 * @see Mailer#rehearse(Email)
 * @see MailIntegration#finalizeForQueue(MailRehearsal)
 * @see Mailer#validate(Email)
 */
public interface MailRehearsal extends Serializable {

	/**
	 * @return The effective composed email after governance, or the unchanged exact email. Its Message-ID matches {@link #getEmailId()} when present.
	 */
	@NotNull
	Email getEffectiveEmail();

	/**
	 * @return A defensive copy of the complete rendered EML bytes.
	 */
	byte @NotNull [] getEmlBytes();

	/**
	 * @return The encoded EML size in bytes.
	 */
	long getEncodedSize();

	/**
	 * @return The effective Message-ID in the rendered EML, or {@code null} if no Message-ID was produced.
	 */
	@Nullable
	String getEmailId();

	/**
	 * @return The explicit SMTP envelope sender, or {@code null} when no override is configured and the mail provider will derive its default.
	 */
	@Nullable
	String getEnvelopeSender();

	/**
	 * Check where the Mailer would send the message. If you set override receivers, you’ll see those addresses
	 * here even when the visible To and Cc headers still show the original recipients.
	 *
	 * @return The unmodifiable address list in transport order. Named groups contribute each member in order.
	 * @see #getDeliveryEnvelope()
	 */
	@NotNull
	List<String> getEnvelopeRecipients();

	/**
	 * Call {@code getDeliveryEnvelope().getRecipients()} when you need each address with its own
	 * notification preferences. For example, the same address can occur twice with different instructions
	 * for reporting a failure. The list preserves delivery order and includes each member of a named group.
	 * Display names, To/Cc/Bcc roles and certificates stay on the {@link #getEffectiveEmail() effective Email}.
	 * <p>
	 * The envelope also tells you whether the server must honor a notification request. To store the
	 * matching EML for later submission, finalize a full rehearsal first. A base preview may still need
	 * message protection.
	 *
	 * @return the immutable envelope prepared by this Mailer
	 * @throws IllegalArgumentException if the preview includes a non-SMTP destination such as a newsgroup.
	 *         Inspect {@link #getEnvelopeRecipients()} or supply explicit SMTP delivery addresses and rehearse again.
	 * @see MailIntegration#finalizeForQueue(MailRehearsal)
	 * @see Email#getDeliveryEnvelope()
	 */
	@NotNull
	SmtpDeliveryEnvelope getDeliveryEnvelope();

	/**
	 * @return {@code true} when security processing and configured maximum-size validation were requested; {@code false} for base-MIME rehearsal.
	 */
	boolean isFullRehearsal();
}
