package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;

import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.function.Function;

/**
 * Choose when to take work from your queue. For example, a billing service can
 * {@link #onAdmissionGranted(Function) reserve a place before signing an invoice}.
 * A help desk can {@link #onAdmissionGrantedWhenPoolHasRoom(Function) wait until an SMTP pool
 * also has room} so it can choose the most urgent reply closer to sending time.
 * <p>
 * If your application decides how many jobs to take, ask for a notification when the
 * {@link #onAsyncCapacity(Runnable) Mailer} or an {@link #onPoolCapacity(Runnable) SMTP pool}
 * has room. Another sender can still take the last place before you submit.
 * <p>
 * Choose one callback per registration. Calling the same method again replaces that callback.
 * To change the kind of callback, clear the previous choice first. To keep both, call
 * {@link Mailer.Capacity#listener()} twice. You can then pause billing while continuing to send replies.
 *
 * @see Mailer.Capacity#listener()
 */
public interface CapacityListenerBuilder {
	/**
	 * Wake your dispatcher when the Mailer's built-in executor can take more work.
	 * For example, a newsletter service might fetch several addresses in one database call.
	 * Several openings can lead to a single notification, so your dispatcher decides how many emails to prepare.
	 * <p>
	 * If you reserve a place here, find an empty outbox and return the place, that can wake this same
	 * callback again. To claim one job at a time, use {@link #onAdmissionGranted(Function)} and return
	 * {@link PullResult#WAIT_FOR_WORK} when the outbox is empty. Call {@link CapacityRegistration#wakeUp()}
	 * once your application commits more work.
	 *
	 * @param handler can recheck {@link Mailer.Capacity#hasAsyncCapacity()} before fetching another page
	 * @return this builder
	 */
	@NotNull CapacityListenerBuilder onAsyncCapacity(@NotNull Runnable handler);

	/** @see #onAsyncCapacity(Runnable) */
	@NotNull CapacityListenerBuilder clearAsyncCapacity();

	/** @see #onAsyncCapacity(Runnable) */
	@Nullable Runnable getOnAsyncCapacity();

	/**
	 * Wake your dispatcher when an eligible SMTP pool has room to reuse or open a connection.
	 * Use this if your application manages its own send executor and only needs to know when
	 * the pool has room. Your dispatcher can check its own workers before claiming any jobs.
	 *
	 * @param handler may receive one notification for several openings
	 * @return this builder
	 * @see Mailer.Capacity#hasPoolCapacity()
	 */
	@NotNull CapacityListenerBuilder onPoolCapacity(@NotNull Runnable handler);

	/** @see #onPoolCapacity(Runnable) */
	@NotNull CapacityListenerBuilder clearPoolCapacity();

	/** @see #onPoolCapacity(Runnable) */
	@Nullable Runnable getOnPoolCapacity();

	/**
	 * Use this when you want a place for an email before you start work on it. For example, you can claim
	 * an invoice, sign the PDF and submit it through the grant while other senders use the SMTP connections.
	 * <pre>{@code
	 * var billing = mailer.capacity().listener()
	 *     .onAdmissionGranted(grant -> {
	 *         var invoice = outbox.claimInvoice();
	 *         if (invoice.isEmpty()) {
	 *             return PullResult.WAIT_FOR_WORK;
	 *         }
	 *         track(invoice.get(), grant.sendMail(sign(invoice.get())));
	 *         return PullResult.CONTINUE;
	 *     })
	 *     .register();
	 * outbox.onInvoiceArrived(billing::wakeUp);
	 * billing.wakeUp(); // Check for invoices that arrived while subscribing.
	 * }</pre>
	 * The callback task joins the same waiting line as ordinary sends when its executor starts it.
	 * Once the Mailer grants a place, use it on the callback thread before returning. If you find the
	 * outbox empty or signing fails, the Mailer releases the unused place when the callback exits.
	 * If your handler throws, check what happened to any invoice it claimed and call
	 * {@link CapacityRegistration#wakeUp() wakeUp()} when you are ready for another turn.
	 * <p>
	 * This requires a {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) finite queue} on the built-in send executor.
	 *
	 * @param handler receives one place and reports whether to request another
	 * @return this builder
	 * @see #onAdmissionGrantedWhenPoolHasRoom(Function)
	 * @see #withGrantExpiry(Duration)
	 * @see PullResult
	 */
	@NotNull CapacityListenerBuilder onAdmissionGranted(@NotNull Function<AdmissionGrant, PullResult> handler);

	/** @see #onAdmissionGranted(Function) */
	@NotNull CapacityListenerBuilder clearAdmissionGranted();

	/** @see #onAdmissionGranted(Function) */
	@Nullable Function<AdmissionGrant, PullResult> getOnAdmissionGranted();

	/**
	 * Use this when you want to leave a job in your outbox while the SMTP connections are busy,
	 * then have a place on the Mailer while you prepare it. For example, a help desk can wait
	 * for a customer's pool to have room before claiming the next reply for that customer.
	 * <p>
	 * The Mailer waits its turn for a place just as it does for {@link #onAdmissionGranted(Function)}.
	 * It checks the pool again before calling you. If another sender took the last opening,
	 * the Mailer gives the place back and waits for room without asking you to claim a job.
	 * If the check itself fails, the Mailer returns the place. It checks again when the pool changes,
	 * when you {@link CapacityRegistration#resume() resume} after a pause or when your application
	 * calls {@link CapacityRegistration#wakeUp() wakeUp()}.
	 * <p>
	 * Call {@link AdmissionGrant#sendMail} on the callback thread before returning. The grant holds
	 * one place on the built-in executor. Other senders can still use every SMTP connection,
	 * so your email may have to wait for one. The Mailer releases an unused place when you return or throw.
	 * If your handler throws, check any job it claimed before you {@link CapacityRegistration#wakeUp() wake it again}.
	 * <p>
	 * This requires pooled SMTP and a {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) finite queue}.
	 *
	 * @param handler receives one place and reports whether to request another
	 * @return this builder
	 * @see #onPoolCapacity(Runnable)
	 * @see #withGrantExpiry(Duration)
	 * @see PullResult
	 */
	@NotNull CapacityListenerBuilder onAdmissionGrantedWhenPoolHasRoom(@NotNull Function<AdmissionGrant, PullResult> handler);

	/** @see #onAdmissionGrantedWhenPoolHasRoom(Function) */
	@NotNull CapacityListenerBuilder clearAdmissionGrantedWhenPoolHasRoom();

	/** @see #onAdmissionGrantedWhenPoolHasRoom(Function) */
	@Nullable Function<AdmissionGrant, PullResult> getOnAdmissionGrantedWhenPoolHasRoom();

	/**
	 * Increase this when preparing an email takes longer than sending it. For example, four callbacks can
	 * sign four invoices at once if your outbox lets each claim a different job safely.
	 * <p>
	 * Each registration allows {@value MailerGenericBuilder#DEFAULT_CAPACITY_LISTENER_PARALLELISM} callback
	 * at a time by default. A send can continue after its callback returns, so even one callback at a time
	 * can keep several connections busy. Different registrations can run concurrently.
	 * <p>
	 * Say billing and order confirmations share a Mailer. The Mailer offers each ready listener a turn
	 * before coming back to billing. If an invoice task sits on your executor, orders can still start.
	 * The task joins the line for a grant only when your executor runs it.
	 * <p>
	 * If only one place is free, this registration offers one job even when you allow four callbacks.
	 * The limit includes tasks waiting on your executor. After a pause, withdrawn tasks still count until
	 * your executor runs or rejects them. They skip your handler.
	 * <p>
	 * Pool capacity tells the Mailer when to start preparing work. Several readers can prepare replies
	 * while a single SMTP connection is available. The sends take turns using that connection.
	 *
	 * @param parallelism maximum number of scheduled and running callbacks combined for this registration
	 * @return this builder
	 * @throws IllegalArgumentException if the limit is less than one
	 */
	@NotNull CapacityListenerBuilder withParallelism(int parallelism);

	/** @see #withParallelism(int) */
	@NotNull CapacityListenerBuilder resetParallelism();

	/** @see #withParallelism(int) */
	int getParallelism();

	/**
	 * Run callbacks on your own executor, for example to share your billing service's signing workers.
	 * The Mailer hands work over from its callback workers, so even an executor that runs the task inline
	 * leaves the sending thread free. Your application remains responsible for shutting down its executor.
	 * <p>
	 * Choose an executor that runs every accepted task and throws when it cannot accept one.
	 * Silently dropping a task leaves its callback slot occupied. If the executor throws on rejection,
	 * the Mailer logs a warning and waits for another capacity signal or a {@link CapacityRegistration#wakeUp() wake-up}.
	 * <p>
	 * By default the Mailer runs callbacks on its own
	 * small pool of workers, shared across registrations. A slow callback occupies one worker until
	 * it returns. Use your own executor when several slow jobs should run independently.
	 * <p>
	 * Use a separate executor so a callback can never occupy the worker it needs to send an email.
	 * If a wrapper routes a task back onto this Mailer's built-in send worker, the Mailer logs a warning
	 * and closes that registration before calling your handler.
	 *
	 * @param executor the executor for this registration's callbacks, separate from the built-in send executor
	 * @return this builder
	 */
	@NotNull CapacityListenerBuilder withExecutor(@NotNull Executor executor);

	/** @see #withExecutor(Executor) */
	@NotNull CapacityListenerBuilder resetExecutor();

	/** @see #withExecutor(Executor) */
	@Nullable Executor getExecutor();

	/**
	 * Use this to give other senders a turn if preparation takes too long. For example, a thirty-second
	 * limit starts when the Mailer grants a place, even if the task spent a minute waiting on your executor.
	 * Allow time for signing and for any observation ID generator or handler factory you configured.
	 * If the place expires during that work, the callback can finish but sending through the grant fails.
	 * <p>
	 * If the final pool check finds every connection busy, the Mailer waits for another opening and
	 * offers a fresh grant automatically, even if the original grant expired during that check.
	 * Otherwise, if the grant expires before your handler can start, the Mailer skips the call and
	 * logs a warning. Call {@link CapacityRegistration#wakeUp()} to try again. This prevents a very
	 * short timeout from repeatedly triggering another request.
	 * <p>
	 * By default the place stays available until the callback exits or the Mailer closes admission.
	 * This setting applies to both {@link #onAdmissionGranted(Function)} and
	 * {@link #onAdmissionGrantedWhenPoolHasRoom(Function)}.
	 *
	 * @param expiry how long the callback can hold an unused place
	 * @return this builder
	 * @throws IllegalArgumentException if the duration is zero, negative or too large to express in nanoseconds
	 */
	@NotNull CapacityListenerBuilder withGrantExpiry(@NotNull Duration expiry);

	/** @see #withGrantExpiry(Duration) */
	@NotNull CapacityListenerBuilder resetGrantExpiry();

	/** @see #withGrantExpiry(Duration) */
	@Nullable Duration getGrantExpiry();

	/**
	 * Start listening with the callback and settings you have chosen. If there is already room,
	 * the first callback can run before this method returns. Further changes to the builder apply
	 * only to future registrations. To wire an outbox before the first callback, use
	 * {@link #registerPaused()}. If you subscribe to an outbox after registering, call
	 * {@link CapacityRegistration#wakeUp()} once the subscription is active. Otherwise a job arriving
	 * between the first empty read and the subscription could wait for another job to wake the listener.
	 * <p>
	 * A fast reader could move an entire outbox into the default unbounded queue. For a grant,
	 * use {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) withQueueCapacity(0)}
	 * to wait for a worker or a positive limit to let a few more emails wait. General notifications
	 * still work with an unbounded queue.
	 *
	 * @return the handle for waking, pausing and closing this registration
	 * @throws IllegalArgumentException if you choose zero or multiple callbacks, or the Mailer cannot support the settings
	 * @throws IllegalStateException if the Mailer has closed admission
	 */
	@NotNull CapacityRegistration register();

	/**
	 * Create a paused registration when you need the handle before any callback can run.
	 * For example, connect the outbox to the listener before allowing it to claim the first job.
	 * <pre>{@code
	 * var invoices = mailer.capacity().listener()
	 *     .onAdmissionGranted(billing::sendNextInvoice)
	 *     .registerPaused();
	 * var arrivals = outbox.onInvoiceArrived(invoices::wakeUp);
	 * invoices.resume();
	 * }</pre>
	 * The registration remembers wake-ups while paused. {@link CapacityRegistration#resume() resume()}
	 * checks for room even if no job arrived during setup. If setup fails, close the registration
	 * without resuming it. Validation and executor requirements are the same as for {@link #register()}.
	 *
	 * @return the handle for wiring and resuming this registration
	 * @throws IllegalArgumentException if you choose zero or multiple callbacks, or the Mailer cannot support the settings
	 * @throws IllegalStateException if the Mailer has closed admission
	 */
	@NotNull CapacityRegistration registerPaused();
}
