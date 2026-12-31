package org.simplejavamail.api.mailer;

/** Outcome of RCPT TO only. Even ACCEPTED does not establish final message acceptance. */
public enum SmtpRecipientStatus {
	/** An observed 2xx reply accepted RCPT TO. */
	ACCEPTED,
	/** An observed 4xx reply rejected RCPT TO temporarily. */
	TEMPORARILY_REJECTED,
	/** An observed 5xx reply rejected RCPT TO permanently. */
	PERMANENTLY_REJECTED,
	/** The provider knows RCPT TO was not attempted. */
	NOT_ATTEMPTED,
	/** The provider did not expose a conclusive RCPT TO reply. */
	UNKNOWN;

	static SmtpRecipientStatus fromReply(final Boolean rcptAttempted, final SmtpServerResponse rcptResponse) {
		if (Boolean.FALSE.equals(rcptAttempted)) {
			return SmtpRecipientStatus.NOT_ATTEMPTED;
		}
		if (rcptResponse != null) {
			switch (rcptResponse.getReturnCode() / 100) {
				case 2:
					return SmtpRecipientStatus.ACCEPTED;
				case 4:
					return SmtpRecipientStatus.TEMPORARILY_REJECTED;
				case 5:
					return SmtpRecipientStatus.PERMANENTLY_REJECTED;
				default:
					return SmtpRecipientStatus.UNKNOWN;
			}
		}
		return SmtpRecipientStatus.UNKNOWN;
	}
}
