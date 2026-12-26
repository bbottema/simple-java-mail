package org.simplejavamail.api.mailer;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.Optional;

/**
 * Ask the Mailer for room before doing expensive work. Say you can wait two seconds for a place
 * and need up to thirty seconds to generate a report once you have one.
 * <pre>{@code
 * var available = mailer.async().sendReservation()
 *     .withExpiry(Duration.ofSeconds(30))
 *     .waitUpTo(Duration.ofSeconds(2));
 *
 * if (available.isPresent()) {
 *     try (var place = available.get()) {
 *         track(place.sendMail(generateReport()));
 *     }
 * }
 * }</pre>
 * Each request competes with ordinary asynchronous sends in arrival order. That order determines
 * who gets a place. A later email may still finish first.
 *
 * @see Mailer.Async#sendReservation()
 */
public interface SendReservationBuilder {
	/**
	 * Use this to give the place back automatically if preparation takes too long. The clock starts
	 * when you get the place. By default you can hold it until you use it, release it or the Mailer closes.
	 * The place can expire inside {@link AdmissionGrant#sendMail} while your application creates the
	 * observation ID or per-send handlers. It stops expiring once the Mailer admits the email.
	 *
	 * @param expiry how long you can hold the place before submitting the email
	 * @return this builder
	 * @throws IllegalArgumentException if the duration is zero, negative or too large to express in nanoseconds
	 */
	@NotNull SendReservationBuilder withExpiry(@NotNull Duration expiry);

	/** @see #withExpiry(Duration) */
	@NotNull SendReservationBuilder resetExpiry();

	/** @see #withExpiry(Duration) */
	@Nullable Duration getExpiry();

	/**
	 * Use this when you can leave the job in your queue and try again later. You get a place immediately
	 * if one is free and nobody is ahead of you. With an unbounded queue the Mailer can always take more
	 * work while admission is open.
	 *
	 * @return a reservation you own, or empty if you would have to wait
	 * @throws MailSendRejectedException if the Mailer has closed admission
	 * @see #reserveIfPoolHasRoom()
	 */
	@NotNull Optional<SendReservation> reserveIfAvailable();

	/**
	 * Use this when your job runner already decides when to check the outbox. For example, a scheduled
	 * invoice run can leave the next row untouched while the customer's SMTP pool is full.
	 * <pre>{@code
	 * var available = mailer.async().sendReservation().reserveIfPoolHasRoom();
	 * if (available.isPresent()) {
	 *     try (var place = available.get()) {
	 *         outbox.claimNext().ifPresent(job -> track(job, place.sendMail(invoices.prepare(job))));
	 *     }
	 * }
	 * }</pre>
	 * The Mailer checks for room in an eligible pool, requests one place in the usual admission order
	 * and checks the pool again before returning. It gives the place back if the pool filled up.
	 * Other senders can still take a connection while you prepare the email, so submission may wait.
	 *
	 * @return a reservation you own, or empty if either resource is unavailable or the place expired during the check
	 * @throws IllegalStateException if this Mailer sends without an SMTP pool
	 * @throws MailSendRejectedException if the Mailer has closed admission
	 * @see #reserveIfAvailable()
	 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
	 */
	@NotNull Optional<SendReservation> reserveIfPoolHasRoom();

	/**
	 * Use this if you can wait briefly for a busy Mailer. Time spent waiting leaves the full
	 * {@link #withExpiry(Duration) preparation period} available once you get a place.
	 *
	 * @param wait maximum time to wait for a place
	 * @return a reservation you own, or empty if the wait expired
	 * @throws IllegalArgumentException if the duration is zero, negative or too large to express in nanoseconds
	 * @throws InterruptedException if interrupted while waiting
	 * @throws MailSendRejectedException if the Mailer closes admission
	 */
	@NotNull Optional<SendReservation> waitUpTo(@NotNull Duration wait) throws InterruptedException;
}
