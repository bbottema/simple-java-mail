package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;

import java.util.Map;

/**
 * Content-free diagnostic snapshot of one Mailer's built-in executor, including sends, simple batches and asynchronous connection tests.
 * Queued and active counts are instantaneous estimates, not admission guarantees. Rejection counters are cumulative for this executor.
 * The configuration snapshot and built Mailer's OperationalConfig describe settings; this snapshot describes changing executor activity.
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
	 * A queue can look empty while a cancelled send still holds the last place. This happens when
	 * another result is taking time to report. Count places held after the executor has let go
	 * and before reporting starts. This includes admitted retries whose worker failed to start,
	 * as well as cancelled or expired tasks. The callback already running doesn't
	 * count, and a retry waiting solely on its retry permit uses no executor place.
	 * <p>
	 * These counts are sampled separately. Use {@link Mailer.Capacity#hasAsyncCapacity()} to check for room.
	 */
	int getPendingCompletionCount();
	/** Approximate number of executing workers, including observer and pool waits. */
	int getActiveCount();
	/** Whether shutdown has begun; accepted tasks may still be draining. */
	boolean isShutdown();
	/** Immutable rejection counts since executor creation. */
	@NotNull Map<AsyncQueueRejectionReason, Long> getRejectionCounts();
}
