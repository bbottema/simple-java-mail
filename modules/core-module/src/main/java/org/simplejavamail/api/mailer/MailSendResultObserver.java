package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.Executor;

/**
 * Record how each email finished, including any receipt and failure. Use the
 * {@link MailSendOutcome#getDiagnostics() timings} to find out why a send was slow.
 * Registering an observer enables these measurements without reading the email again.
 * Measurement ends before the Mailer calls your observer or submits it to your executor.
 * <p>
 * By default the observer runs on the thread finishing the send. For example, a full queue
 * can trigger a callback on your thread before {@code sendMail} returns. A cancelled send
 * can report on a different thread. Keep the callback quick and thread-safe because results
 * can arrive concurrently or out of order. To stop the Mailer here, call {@link Mailer#closeAsync()}
 * and return.
 * <p>
 * For slower work such as saving receipts, supply an executor. The Mailer tries to submit the
 * notification before completing the send. Your application waits for any resulting writes.
 * If the observer throws a {@link RuntimeException}, the Mailer logs it and leaves the send
 * result and cleanup unchanged.
 *
 * @see MailSendHandlers.Builder#withResultObserver(MailSendResultObserver)
 * @see MailSendHandlers.Builder#withResultObserver(MailSendResultObserver, Executor)
 */
@FunctionalInterface
public interface MailSendResultObserver {

	/**
	 * Receives the immutable final outcome of one email send, including any failover or retries within that send.
	 *
	 * @param outcome Completed send outcome.
	 */
	void onMailSendCompleted(@NotNull MailSendOutcome outcome);
}
