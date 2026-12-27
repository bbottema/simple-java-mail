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
	 * Reserve a place immediately if the Mailer has room, even when all SMTP connections are busy.
	 * If another sender is waiting ahead of you, leave the job in your queue and try again later.
	 * With an unbounded queue the Mailer can keep accepting work until shutdown.
	 *
	 * @return a reservation you own, or empty if you would have to wait
	 * @throws MailSendRejectedException if the Mailer has started closing
	 * @see #reserveIfPoolHasRoom()
	 * @see #waitUpTo(Duration)
	 */
	@NotNull Optional<SendReservation> reserveIfAvailable();

	/**
	 * Reserve a place only if both the Mailer and an eligible SMTP pool have room now.
	 * For example, a scheduled invoice run can leave the next row untouched while the
	 * customer's pool is full.
	 * <pre>{@code
	 * var available = mailer.async().sendReservation().reserveIfPoolHasRoom();
	 * if (available.isPresent()) {
	 *     try (var place = available.get()) {
	 *         outbox.claimNext().ifPresent(job -> track(job, place.sendMail(invoices.prepare(job))));
	 *     }
	 * }
	 * }</pre>
	 * The reservation holds a place on the Mailer. Other senders can still take a connection
	 * while you prepare the email.
	 *
	 * @return a reservation you own, or empty if either resource is unavailable or the place expired during the check
	 * @throws IllegalStateException if this Mailer sends without an SMTP pool
	 * @throws MailSendRejectedException if the Mailer has started closing
	 * @see #reserveIfAvailable()
	 * @see CapacityListenerBuilder#onAdmissionGrantedWhenPoolHasRoom(java.util.function.Function)
	 */
	@NotNull Optional<SendReservation> reserveIfPoolHasRoom();

	/**
	 * Wait up to the given time for a place on a busy Mailer. Time spent waiting leaves the full
	 * {@link #withExpiry(Duration) preparation period} available once you get a place.
	 *
	 * @param wait maximum time to wait for a place
	 * @return a reservation you own, or empty if the wait expired
	 * @throws IllegalArgumentException if the duration is zero, negative or too large to express in nanoseconds
	 * @throws InterruptedException if interrupted while waiting
	 * @throws MailSendRejectedException if the Mailer starts closing
	 * @see #reserveIfAvailable()
	 */
	@NotNull Optional<SendReservation> waitUpTo(@NotNull Duration wait) throws InterruptedException;
}
