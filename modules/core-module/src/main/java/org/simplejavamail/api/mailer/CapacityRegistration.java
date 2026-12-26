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
	 * Call this when new jobs arrive or a failed handler is ready to try again. If the outbox was empty,
	 * the SMTP pool might still have room and there may be no new capacity signal to wake the listener.
	 * <p>
	 * A wake-up takes precedence over an empty read that started earlier, even if that callback returns
	 * later. If you have paused the registration, the Mailer remembers the wake-up until you resume it.
	 * After a database outage, check any unfinished claims and wake the listener once the outbox is
	 * readable again. A wake-up only asks your handler to look for eligible work.
	 */
	void wakeUp();

	/**
	 * Suspend new callbacks until you call {@link #resume()}. Callbacks already running can finish.
	 * A task still queued on your executor skips your handler when it runs, even if you have since resumed.
	 * Its place in the registration's parallelism limit becomes available again when it leaves that executor.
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
	 * Stop this registration permanently. You can call this from inside a callback. It returns immediately
	 * and lets running callbacks finish with their grants, subject to expiry and Mailer shutdown.
	 * Closing the Mailer itself closes all its registrations and revokes unused places.
	 * Use {@link #closeAsync()} if you need to know when the last handler returns.
	 */
	@Override
	void close();

	/**
	 * Use this when you want to retire a dispatcher while it may still be preparing a job.
	 * New callbacks stop immediately, just as with {@link #close()}. The future completes once
	 * every call already in progress has returned or thrown and the Mailer has reclaimed every
	 * unused grant, even one it was still checking against the pool. A task left on your executor
	 * cannot start another call or hold a place. Closure does not wait for that task to run.
	 * <p>
	 * If your outbox stores a callback to this registration, unsubscribe it or redirect it to the
	 * replacement. For example, let the last invoice reach the Mailer before changing credentials.
	 * <pre>{@code
	 * registration.closeAsync().thenCompose(ignored -> mailer.closeAsync());
	 * }</pre>
	 * The Mailer drains admitted sends separately. Your application still owns any later storage
	 * work. A handler can request closure but must return before its own registration can finish
	 * closing. Avoid waiting while holding a lock that a handler needs.
	 *
	 * @return A fresh view of the same closure, even after {@code close()}. Cancelling or timing
	 * out that view affects only the caller. Handler failures follow the usual reporting rules.
	 */
	@NotNull CompletableFuture<Void> closeAsync();
}
