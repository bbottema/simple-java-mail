package org.simplejavamail.api.integration;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailFailureKind;

import static java.util.Objects.requireNonNull;

/** A mail job could not produce its Email. The worker has not called its Mailer for this job. */
public final class MailJobPreparationException extends MailException {

	private static final long serialVersionUID = 1L;

	/** @param cause The original composition, import or envelope preparation failure. */
	public MailJobPreparationException(@NotNull final RuntimeException cause) {
		super(MailFailureKind.PREPARATION, "Could not prepare an email from the queued job. Check the original cause for details.",
				requireNonNull(cause, "cause"), null);
	}
}
