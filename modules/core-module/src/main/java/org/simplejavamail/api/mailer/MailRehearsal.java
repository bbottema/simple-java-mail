package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.integration.MailIntegration;

import java.io.Serializable;
import java.util.List;

/**
 * Immutable snapshot of preparing an {@link Email} through one {@link Mailer}, without submitting it to a mail server.
 * <p>
 * The EML representation is the authoritative output of this rehearsal. It is returned defensively and no mutable Jakarta Mail message is exposed.
 * A later send prepares the message again, so generated dates, MIME boundaries, Message-IDs and cryptographic output can differ unless the caller fixes
 * those inputs. For an exact email, the supplied bytes are already authoritative and therefore remain identical across rehearsal and sending.
 * Callers that need only a success-or-exception preparation check can use {@link Mailer#validate(Email)} instead. A successful rehearsal has already
 * performed that validation, so calling {@code validate} before {@code rehearse} is redundant.
 * <p>
 * The rendered bytes and captured facts remain available after the Mailer closes. New rehearsal and validation calls also remain available
 * through that Mailer's retained preparation settings. The effective Email keeps its ordinary borrowed-content ownership; it is not a deep
 * copy of arbitrary attachment sources.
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
	 * @return The unmodifiable address list in transport order. A named group can occupy a single entry.
	 * @see #getDeliveryEnvelope()
	 */
	@NotNull
	List<String> getEnvelopeRecipients();

	/**
	 * Call {@code getDeliveryEnvelope().getRecipients()} when you need each address with its own
	 * notification preferences. For example, the same address can occur twice with different instructions
	 * for reporting a failure. The list preserves delivery order and keeps a named group as one entry.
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
