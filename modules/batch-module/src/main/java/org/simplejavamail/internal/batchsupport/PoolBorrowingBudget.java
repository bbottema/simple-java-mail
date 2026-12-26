package org.simplejavamail.internal.batchsupport;

import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport.BorrowingBudget;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.batch.BatchTransportException;

import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;

/**
 * Time spent borrowing follows the caller across missed openings. Only time waiting for a new rate grant
 * is excluded. The limiter removes the published wait under its lock when it pauses this clock.
 */
final class PoolBorrowingBudget implements BorrowingBudget {
	private final LongSupplier clock;
	private final boolean immediate;
	private long remaining;
	private long started;

	PoolBorrowingBudget(final long limitNanos, final LongSupplier clock) {
		this.clock = clock;
		immediate = limitNanos == 0;
		remaining = limitNanos;
		started = clock.getAsLong();
	}

	@Override
	public long remainingNanos() {
		return immediate ? 0 : Math.max(0, remaining - (clock.getAsLong() - started));
	}

	@Override
	public boolean pauseForRate() {
		remaining = remainingNanos();
		return remaining > 0;
	}

	@Override
	public void rateGranted() {
		started = clock.getAsLong();
	}

	@Override
	public long claimNanos() {
		// Zero limits waiting for room. It still allows validation and setup within the send deadline.
		if (immediate) {
			return Long.MAX_VALUE;
		}
		final long available = remainingNanos();
		if (available == 0) {
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Time ran out while borrowing an SMTP connection.",
					new TimeoutException("The pool's borrowing limit expired before handoff."));
		}
		return available;
	}
}
