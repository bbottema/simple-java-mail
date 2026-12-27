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
	 * Get a notification when the Mailer has room and let your dispatcher choose how many jobs to take.
	 * For example, a newsletter service might fetch several addresses in one database call.
	 * A single notification can cover several openings. Another sender can still take the last place.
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
	 * Have the Mailer reserve one place before asking you for the next email.
	 * A billing service can claim an invoice and sign its PDF while other senders use the
	 * SMTP connections. To wait for pool space too, choose
	 * {@link #onAdmissionGrantedWhenPoolHasRoom(Function) onAdmissionGrantedWhenPoolHasRoom}.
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
	 *     .registerPaused();
	 * outbox.onInvoiceArrived(billing::wakeUp);
	 * billing.resume();
	 * }</pre>
	 * Use the grant on the callback thread before returning. If you find no work or signing fails,
	 * the Mailer returns the unused place for you. If the handler throws, check any job it claimed
	 * before calling {@link CapacityRegistration#wakeUp() wakeUp()} to try again.
	 * <p>
	 * Use the built-in executor with a {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) finite queue}.
	 * A grant request takes its turn alongside ordinary sends when the callback task starts.
	 *
	 * @param handler receives one place and tells the Mailer when to ask for another job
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
	 * Get a reserved place for one email when the Mailer and an eligible SMTP pool both have room.
	 * For example, leave support replies in the outbox while the customer's connections are busy.
	 * To prepare replies ahead of time, use {@link #onAdmissionGranted(Function) onAdmissionGranted}.
	 * <p>
	 * This option requires pooled SMTP and a {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) finite queue}
	 * on the built-in executor. The Mailer checks the pool again before calling your handler.
	 * If the pool filled up, it returns the place and waits for room. If the check failed,
	 * it tries again on a pool change,
	 * a {@link CapacityRegistration#resume() resume} after a pause or a
	 * {@link CapacityRegistration#wakeUp() wake-up}. Your handler hasn't claimed a job yet.
	 * <p>
	 * Call {@link AdmissionGrant#sendMail} on the callback thread before returning. Other senders
	 * can still take a connection, so the email may have to wait. Returning or throwing releases
	 * an unused place. If the handler throws, check any job it claimed before waking it again.
	 *
	 * @param handler receives one place and tells the Mailer when to ask for another job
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
	 * Let several callbacks prepare emails at once. For example, four callbacks can sign four
	 * invoices in parallel if your outbox can safely give each one a different job.
	 * <p>
	 * The default is {@value MailerGenericBuilder#DEFAULT_CAPACITY_LISTENER_PARALLELISM} callback
	 * at a time per registration. Sends continue after the callback returns, so even one callback
	 * can keep several connections busy. Different registrations can run concurrently.
	 * <p>
	 * This is a ceiling. One available place allows one new grant for this listener. Several
	 * callbacks can prepare emails while one connection is free. The sends then take turns.
	 * Tasks waiting on your executor count toward the limit, including those skipped after a pause.
	 *
	 * @param parallelism maximum number of queued and running callbacks for this registration
	 * @return this builder
	 * @throws IllegalArgumentException if the limit is less than one
	 * @see <a href="https://www.simplejavamail.org/sending-and-execution.html#section-sharing-a-mailer">How dispatchers share a Mailer</a>
	 */
	@NotNull CapacityListenerBuilder withParallelism(int parallelism);

	/** @see #withParallelism(int) */
	@NotNull CapacityListenerBuilder resetParallelism();

	/** @see #withParallelism(int) */
	int getParallelism();

	/**
	 * Use your own executor if slow work, such as signing invoices, could delay other listeners.
	 * By default, registrations share a small group of callback workers. Even if your executor runs
	 * a callback immediately, the Mailer keeps it off the sending thread.
	 * <p>
	 * Keep this executor separate from the Mailer's send executor and shut it down yourself.
	 * Registration fails if you supply this Mailer's built-in send executor. If a wrapper sends
	 * work back to one of those workers, the Mailer logs a warning and closes the registration
	 * without calling your handler.
	 * <p>
	 * Run every accepted task and throw on rejection. A silently dropped task still counts
	 * toward {@link #withParallelism(int) your limit}. After a rejection the Mailer logs a warning
	 * and waits for another capacity signal or {@link CapacityRegistration#wakeUp() wake-up}.
	 *
	 * @param executor the executor to run this listener's callbacks
	 * @return this builder
	 */
	@NotNull CapacityListenerBuilder withExecutor(@NotNull Executor executor);

	/** @see #withExecutor(Executor) */
	@NotNull CapacityListenerBuilder resetExecutor();

	/** @see #withExecutor(Executor) */
	@Nullable Executor getExecutor();

	/**
	 * Limit how long a callback can hold an unused place. For example, a thirty-second limit starts
	 * when you get the grant, even if your executor kept the task waiting for a minute.
	 * By default you keep the place until you use it, the callback ends or the Mailer starts closing.
	 * <p>
	 * Allow time to prepare the email, generate its observation ID and create any per-send handlers.
	 * If the grant expires during that work, the callback can finish but sending through it fails.
	 * <p>
	 * If the grant expires before the callback starts, the Mailer normally skips the call and logs a
	 * warning. Check the limit before calling {@link CapacityRegistration#wakeUp() wakeUp()}.
	 * If the pool filled up during the final check, the Mailer automatically offers a fresh grant
	 * when room returns.
	 *
	 * @param expiry maximum time to hold an unused grant
	 * @return this builder
	 * @throws IllegalArgumentException if the duration is zero, negative or too large to express in nanoseconds
	 * @see #onAdmissionGranted(Function)
	 * @see #onAdmissionGrantedWhenPoolHasRoom(Function)
	 */
	@NotNull CapacityListenerBuilder withGrantExpiry(@NotNull Duration expiry);

	/** @see #withGrantExpiry(Duration) */
	@NotNull CapacityListenerBuilder resetGrantExpiry();

	/** @see #withGrantExpiry(Duration) */
	@Nullable Duration getGrantExpiry();

	/**
	 * Start listening immediately, even if the first callback runs before this method returns.
	 * Use {@link #registerPaused()} if you need to connect your outbox first. If you subscribe
	 * afterward, call {@link CapacityRegistration#wakeUp() wakeUp()} once to catch jobs that arrived
	 * while you were subscribing. Later builder changes apply to future registrations.
	 * <p>
	 * For a grant, set {@link AsyncExecutionConfig.Builder#withQueueCapacity(int) withQueueCapacity(0)}
	 * to wait for a worker or a positive limit to allow some waiting emails. A fast reader could move
	 * a whole outbox into the default unbounded queue, so only notifications work with that setting.
	 *
	 * @return the handle for waking, pausing and closing this registration
	 * @throws IllegalArgumentException if you choose zero or multiple callbacks, or the Mailer cannot support the settings
	 * @throws IllegalStateException if the Mailer has started closing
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
