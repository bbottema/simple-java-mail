package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.EnhancedStatusCode;
import org.simplejavamail.internal.email.EnhancedStatusCodeImpl;

import java.io.Serializable;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * SMTP reply from a message submission or a diagnostic check.
 * <p>
 * On a {@link MailSubmissionReceipt}, a final positive response confirms message acceptance for processing, not mailbox delivery.
 * On a {@link MailRecipientResult}, a positive RCPT response accepts only that envelope recipient; DATA can still fail afterwards.
 *
 * A {@link SmtpRecipientProbeReport} exposes only the reply codes, without uploading a message.
 *
 * @see MailSubmissionReceipt
 */
public final class SmtpServerResponse implements Serializable {

	private static final long serialVersionUID = 1L;
	private static final Pattern ENHANCED_REPLY = Pattern.compile(
			"([245][0-9]{2})[ -]([245]\\.(?:0|[1-9][0-9]{0,2})\\.(?:0|[1-9][0-9]{0,2}))(?:[ \\t].*)?");

	private final int returnCode;
	@Nullable private final String response;

	public SmtpServerResponse(final int returnCode, @Nullable final String response) {
		this.returnCode = returnCode;
		this.response = response;
	}

	/**
	 * @return The SMTP return code for the reported command.
	 */
	public int getReturnCode() {
		return returnCode;
	}

	/**
	 * A submission can include the server's original reply. Take care when logging it because the server can
	 * repeat private information. Recipient probes keep only the reply codes, such as {@code 550 5.1.1}.
	 * @return The retained reply text, or {@code null} when only the numeric return code is available.
	 */
	@Nullable
	public String getResponse() {
		return response;
	}

	/**
	 * @return {@code true} if the response code is an SMTP 2xx positive completion reply.
	 */
	public boolean isPositiveCompletionReply() {
		return returnCode >= 200 && returnCode < 300;
	}

	/**
	 * Returns an RFC 3463 enhanced status such as {@code 5.1.1}, when it appears at the start of the reply text.
	 * Malformed, conflicting or primary-code-mismatched statuses remain absent. Every line of a multiline enhanced reply
	 * must agree, as required by RFC 2034. Unknown but syntactically valid subject/detail values are preserved.
	 * Use {@link #getResponse()} to inspect the text retained for this reply.
	 */
	@NotNull
	public Optional<EnhancedStatusCode> getEnhancedStatusCode() {
		if (response == null || response.isEmpty()) {
			return Optional.empty();
		}
		String enhancedStatus = null;
		for (final String line : response.split("\\r?\\n")) {
			final Matcher reply = ENHANCED_REPLY.matcher(line);
			if (!reply.matches() || Integer.parseInt(reply.group(1)) != returnCode
					|| reply.group(2).charAt(0) - '0' != returnCode / 100
					|| enhancedStatus != null && !enhancedStatus.equals(reply.group(2))) {
				return Optional.empty();
			}
			enhancedStatus = reply.group(2);
		}
		return Optional.ofNullable(enhancedStatus).map(SmtpServerResponse::toEnhancedStatusCode);
	}

	private static EnhancedStatusCode toEnhancedStatusCode(final String status) {
		// The reply parser has already checked the format and agreement; retain all numeric values, not just registered combinations.
		final String[] components = status.split("\\.");
		return EnhancedStatusCodeImpl.builder()
				.statusClass(Integer.parseInt(components[0]))
				.subject(Integer.parseInt(components[1]))
				.detail(Integer.parseInt(components[2]))
				.build();
	}
}
