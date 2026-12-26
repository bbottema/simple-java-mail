package org.simplejavamail.api.internal.batchsupport;

import org.jetbrains.annotations.NotNull;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

/**
 * Lets the optional pool module retain a registration's sending limits without depending on the Mailer implementation.
 * The pool only carries this reference; the sending thread reserves and charges it outside pool locks.
 */
public interface SendingAllowance {

	/** Whether any rule needs envelope costing or waiting; the disabled path must do neither. */
	boolean isEnabled();

	/** Waits on the calling send thread. The caller owns the returned reservation until commit or close. */
	@NotNull Reservation reserve(int recipientCount, @NotNull MailSendControl control);

	/** Wake deferred requests when the selected pool retires or its borrower goes back to sleep. */
	void wakeWaiters();

	/** Internal, bounded reads only. The limiter may ask about a delayed sender while it holds its queue lock. */
	interface PoolWait {
		/** How long can this earlier sender block a later one? Zero lets the later sender proceed. */
		long precedenceNanos();

		/** Only the waiting sender can rejoin. A successful re-entry pauses borrowing and marks the start of the rate wait. */
		boolean tryRejoin();

		/** Resume the borrowing clock at the grant. Only clock bookkeeping is allowed here. */
		void rateGranted();
	}

	/** An unused reservation is released on close; charging immediately before provider invocation makes it non-refundable. */
	interface Reservation extends AutoCloseable {
		/** Keep this request's position while another borrower needs the preparation turn to finish. */
		void yieldForPool(@NotNull PoolWait wait);

		/** Return false if the opening was lost. After re-entry, report the captured transition outside the queue lock. */
		boolean resumeAfterPool(@NotNull MailSendControl control, @NotNull Runnable waitingForRate);

		void commit(@NotNull MailSendControl control);
		@Override void close();
	}
}
