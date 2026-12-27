package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;

import java.util.Map;

/**
 * See how busy the Mailer's built-in executor is. Each count is a separate estimate.
 * Use {@link Mailer.Capacity#hasAsyncCapacity()} to check for room or
 * {@link Mailer.Async#sendReservation()} to hold a place.
 * <p>
 * The snapshot includes sends, simple batches and asynchronous connection checks.
 * It contains no email content. Rejection counts accumulate over the executor's lifetime.
 */
public interface AsyncQueueSnapshot {
	/** Immutable queue settings used by this executor. */
	@NotNull AsyncQueueConfig getConfiguration();
	/** Maximum simultaneous workers, including workers waiting for a connection. */
	int getWorkerLimit();
	/** Tasks waiting for a worker; a simple batch occupies one slot. */
	int getQueuedCount();
	/**
	 * How many places are callers holding while they prepare their emails? For example, a service signing a PDF
	 * can hold the last place even when the queue is empty. This count includes unused direct reservations and
	 * callback grants. Once used, the email can appear among the queued or active tasks instead.
	 */
	int getReservedCount();
	/**
	 * Check this count if the queue looks empty but the Mailer still has no room.
	 * A cancelled or expired invoice can hold a place while its result waits to be reported.
	 * The same can happen if a retry got a place but its worker could not start.
	 * <p>
	 * A result stops counting when reporting starts, even if the callback is still running.
	 * Retries waiting for permission to retry hold no place here.
	 */
	int getPendingCompletionCount();
	/** Approximate number of executing workers, including observer and pool waits. */
	int getActiveCount();
	/** Whether shutdown has begun; accepted tasks may still be draining. */
	boolean isShutdown();
	/** Immutable rejection counts since executor creation. */
	@NotNull Map<AsyncQueueRejectionReason, Long> getRejectionCounts();
}
