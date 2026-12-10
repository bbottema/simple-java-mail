package org.simplejavamail.api.integration;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;

import java.util.concurrent.CancellationException;

/** Submits one job that the application has already claimed. The application owns the job's acknowledgement and recovery. */
@FunctionalInterface
public interface MailJobWorker<T> {

	/**
	 * Obtains the Email and calls the configured Mailer on the current thread. The receipt and any send failure come directly from the Mailer.
	 * A failed submission can carry evidence of partial, uncertain or confirmed acceptance. Inspect the receipt before deciding how to settle the job.
	 * The supplied Mailer stays available for other jobs and remains under the application's ownership.
	 *
	 * @param job The payload of the claimed job.
	 * @return The Mailer's submission receipt.
	 * @throws MailJobPreparationException If preparing the Email from the job fails before the worker calls the Mailer.
	 * @throws CancellationException If preparation is cancelled or interrupted while reading the job.
	 * @throws MailException If the Mailer encounters an operational failure. Its optional receipt preserves the facts available for this send.
	 * @see Mailer.Sync#sendMail(Email)
	 */
	@NotNull MailSubmissionReceipt send(@NotNull T job);
}
