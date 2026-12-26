package org.simplejavamail.integration.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.internet.InternetHeaders;
import lombok.experimental.UtilityClass;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.general.MessageHeader;
import org.simplejavamail.api.mailer.MailRehearsal;
import org.simplejavamail.mailer.internal.MailRehearsalImpl;

import java.io.ByteArrayInputStream;
import java.util.List;

import static org.simplejavamail.api.internal.general.MessageHeader.BCC;
import static org.simplejavamail.api.internal.general.MessageHeader.CONTENT_LENGTH;
import static org.simplejavamail.api.internal.general.MessageHeader.RESENT_BCC;

/** Pairs the rendered message with the SMTP envelope that would otherwise be lost when saving EML. */
@UtilityClass
class QueuedEmailFinalizer {

	@NotNull
	static Email finalizeForQueue(@NotNull final SimpleJavaMail mail, @NotNull final MailRehearsal rehearsal) {
		final MailRehearsalImpl snapshot = MailRehearsalImpl.requireFullRehearsal(rehearsal);
		final byte[] outbound = snapshot.getOutboundBytes();
		requireOutboundHeaders(outbound);
		return mail.emailBuilder().startingFromExactEml(outbound)
				.withDeliveryEnvelope(snapshot.getDeliveryEnvelope())
				.buildEmail();
	}

	/** Exact submission keeps every header. Never silently remove a field from content that may already be signed. */
	private static void requireOutboundHeaders(final byte[] content) {
		final InternetHeaders headers;
		try {
			headers = new InternetHeaders(new ByteArrayInputStream(content));
		} catch (final MessagingException failure) {
			throw new IllegalArgumentException("Unable to check the rehearsed message headers before saving the email.", failure);
		}
		for (final MessageHeader header : List.of(BCC, RESENT_BCC, CONTENT_LENGTH)) {
			if (headers.getHeader(header.getName()) != null) {
				final String remedy = header == CONTENT_LENGTH
						? "Remove that header before rehearsing the email."
						: "Remove that header before rehearsing and use withOverrideReceivers(...) for all delivery addresses, including hidden ones. "
						+ "A composed message already keeps locked archive Bcc addresses out of the headers.";
				throw new IllegalArgumentException("Exact submission would send the " + header.getName() + " header unchanged. " + remedy);
			}
		}
	}
}
