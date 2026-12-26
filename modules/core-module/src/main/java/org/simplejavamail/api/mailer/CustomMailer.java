package org.simplejavamail.api.mailer;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.integration.MailIntegration;
import org.simplejavamail.api.mailer.config.OperationalConfig;

/**
 * Use this to hand a prepared message to an HTTP gateway, a broker or your own storage. Simple Java Mail
 * applies your templates, validates the email and prepares the MIME message, including any signing and encryption.
 * Your application controls the connection to the destination and what counts as a successful handoff.
 * <p>
 * If the gateway needs to know who should receive the message, call
 * {@link MailIntegration#resolveDeliveryEnvelope(Email, MimeMessage) mail.integration().resolveDeliveryEnvelope(email, message)}
 * before editing the supplied message. A private archive copy can be absent from every visible header.
 * The Mailer's async executor can run several calls concurrently. Supply a thread-safe implementation and
 * manage any proxy, connection reuse and shutdown for your service.
 * <p>
 * When the {@link Email} was created from exact EML, defaults, validation and cryptographic processing have deliberately not changed it. The supplied
 * {@link MimeMessage} is backed by the authoritative input bytes; a custom implementation that serializes or forwards it must preserve that
 * representation rather than rebuilding it from the parsed Email getters.
 * <p>
 * SMTP envelope options, including a DSN envelope identifier, are available through {@link Email#getDeliveryStatusNotification()}, not MIME headers.
 * A custom implementation owns their transport mapping and must reject an explicitly supplied envelope identifier if it cannot honor it.
 * If {@link Email#isDeliveryStatusNotificationRequired()} returns true, honor the shared request or reject
 * the send before handing the message to your service. Check this for composed and exact emails alike.
 * For example, an editable copy can carry a mandatory request from the Mailer that approved the original.
 * Simple Java Mail cannot inspect the remote capabilities of a caller-owned transport or external service.
 * It therefore does not generate an ENVID for CustomMailer or report an effective identifier on the submission receipt.
 * Recipient-specific NOTIFY preferences remain on each {@link org.simplejavamail.api.email.Recipient}, including override receivers.
 * A custom implementation owns their mapping too: preserve occurrence order, prefer explicit recipient preferences over the shared Email fallback,
 * and reject explicit preferences if the destination cannot honor them. Automatic ORCPT is not added by Simple Java Mail on this path.
 * An onward-delivery TLS requirement is available through {@link Email#isTlsRequiredForOnwardDelivery()}. CustomMailer owns the external
 * submission and must reject the send if it cannot honor that requirement. Simple Java Mail reports {@code isRequireTlsUsed() == false}
 * because it cannot observe the external service's SMTP MAIL FROM command.
 * A recipient-rejection choice is available through {@link Email#getSendingToAcceptedRecipients()}. Honor an explicit choice or reject it;
 * {@code null} leaves your existing behavior unchanged. Simple Java Mail cannot inspect recipient acceptance inside this callback.
 * Factory locks on this transport choice are incompatible with CustomMailer because their application cannot be checked.
 *
 * <p>
 * The returned submission receipt keeps a best-effort snapshot of the recipient intent Simple Java Mail prepared before invoking this callback.
 * Changing the supplied MIME message does not report an observed external envelope or replace that captured intent. If a raw recipient header
 * cannot be parsed, the existing typed/override view is retained without adding a pre-callback validation step. Acceptance and SMTP replies
 * remain unknown. The receipt timestamp is captured after this callback returns successfully. If the callback
 * propagates an exception from a nested send, the outer outcome preserves the failure and leaves that nested
 * receipt with the operation that produced it.
 *
 * @see MailerGenericBuilder#withCustomMailer(CustomMailer)
 * @see <a href="https://www.simplejavamail.org/integration-toolbox.html#section-custom-handoff">Hand a prepared message to your gateway</a>
 */
public interface CustomMailer {
	void testConnection(@NotNull OperationalConfig operationalConfig, @NotNull Session session);
	void sendMessage(@NotNull OperationalConfig operationalConfig, @NotNull Session session, @NotNull Email email, @NotNull MimeMessage message);
}
