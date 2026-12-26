package org.simplejavamail.api.integration;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.email.Email;

import java.util.concurrent.CancellationException;

/**
 * Turns one job into an Email. Use this when your application already has a place to send it,
 * for example a reserved spot on a busy Mailer or an open connection.
 *
 * @param <T> The type of job your application supplies.
 * @see MailIntegration#preparer(java.util.function.Function)
 * @see MailJobWorker
 */
@FunctionalInterface
public interface MailJobPreparer<T> {

	/**
	 * Prepare the email on the calling thread. You decide when and how to send it.
	 * The usual Mailer checks still run when you submit it.
	 *
	 * @param job The job your application has claimed.
	 * @return The email ready to pass to your chosen sender.
	 * @throws MailJobPreparationException If the configured composer or EML import fails.
	 * @throws CancellationException If preparation is cancelled or interrupted while reading the job.
	 */
	@NotNull Email prepare(@NotNull T job);
}
