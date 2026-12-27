package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;

/**
 * Keep this handle while your dispatcher is running. For example, a billing service can wake its invoice
 * listener when a job arrives and pause it during maintenance without affecting a newsletter listener
 * on the same Mailer.
 *
 * @see CapacityListenerBuilder#register()
 * @see CapacityListenerBuilder#registerPaused()
 */
public interface CapacityRegistration extends AutoCloseable {
	/**
	 * Wake the dispatcher after saving a job. If it found an empty outbox last time, there might
	 * be no change in capacity to prompt another check. Even if that earlier read finishes late,
	 * the Mailer remembers your wake-up. If paused, it waits until you resume.
	 * <p>
	 * After an outage, check unfinished claims before waking the dispatcher. A wake-up only
	 * asks it to look for eligible work.
	 */
	void wakeUp();

	/**
	 * Pause this listener during maintenance. Running callbacks can finish. Callbacks still
	 * waiting on your executor will be skipped even if you {@link #resume()} first. They count toward
	 * your parallelism limit until the executor runs or rejects them.
	 */
	void pause();

	/**
	 * Start a {@link CapacityListenerBuilder#registerPaused() paused registration} or resume after
	 * a pause. This listener checks capacity again, even if its executor previously refused
	 * a callback or the last pool check failed. If the handler found its queue empty,
	 * call {@link #wakeUp()} when work arrives. Resuming alone leaves that queue asleep.
	 */
	void resume();

	/**
	 * Stop new callbacks immediately and leave the Mailer open. For example, end a newsletter
	 * campaign while Billing keeps sending invoices. You can call this from inside a callback.
	 * <p>
	 * Running handlers can still use their grants until they expire or the Mailer starts closing.
	 * Use {@link #closeAsync()} if you need to know when those handlers have finished.
	 */
	@Override
	void close();

	/**
	 * Stop this listener and get a future that tells you when its last handler has finished.
	 * For example, give Billing time to sign and submit an invoice before replacing its Mailer.
	 * <pre>{@code
	 * var listenerStopped = registration.closeAsync();
	 * var mailerClosed = listenerStopped.thenCompose(ignored -> mailer.closeAsync());
	 * }</pre>
	 * New callbacks stop immediately. Once {@code listenerStopped} completes, the Mailer has
	 * reclaimed all unused grants. Tasks still queued on your executor cannot call the handler
	 * or delay closure.
	 * <p>
	 * Here Billing owns its Mailer, so the example also closes it. {@code mailerClosed} tells
	 * you when accepted sends and cleanup have finished. If other dispatchers share the
	 * Mailer, close it only after they have finished too.
	 * <p>
	 * Disconnect the outbox or redirect it to the replacement. Wait for any database writes
	 * separately. A handler can request closure, but it must return before closure can finish.
	 * Release any locks the handler needs before waiting.
	 *
	 * @return a fresh future for this registration's closure, even after {@link #close()}.
	 *         Cancelling or timing it out affects only your copy. Handler failures follow the usual reporting rules.
	 * @see Mailer#closeAsync()
	 */
	@NotNull CompletableFuture<Void> closeAsync();
}
