package org.simplejavamail.api.internal.batchsupport;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;

import java.util.function.LongSupplier;

/**
 * Lets the Mailer apply the selected SMTP configuration's sending limits before borrowing a pooled connection.
 * This is a destination selection, not a lease: it owns no transport, reserves no capacity and needs no cleanup.
 */
public interface SelectedPoolTransport {

	/** The Session belonging to the original selected pool registration. */
	@NotNull Session getSession();

	/** The participant captured at selection. A retained batch can restrict subsequent choices to its original members. */
	@NotNull PoolConnectionObserver getConnectionObserver();

	/** Is the captured registration still active? A replacement can reuse the same Session after its owner closes. */
	boolean isCurrent();

	/** Read only the original registration's published state. This must not take locks or run callbacks. */
	boolean hasCapacity();

	/** Start a fresh budget for this acquisition, using the settings captured at selection. */
	@NotNull BorrowingBudget startBorrowing(@NotNull LongSupplier clock);

	/** One caller owns this budget. Only the limiter reads it on another thread, under its queue lock. */
	interface BorrowingBudget {
		/** Time available for a capacity wait. Zero permits no wait, including for immediate claims. */
		long remainingNanos();

		/** Pause only if this borrower can still rejoin the rate queue. */
		boolean pauseForRate();

		/** Resume at the grant, before the limiter releases its queue lock. */
		void rateGranted();

		/** Remaining setup time. Reject an expired positive budget even when there is room. */
		long claimNanos();
	}

	/** Sending limits fixed by this pool's registration, not by mutable properties on a caller-owned Session. */
	@NotNull SendingAllowance getSendingAllowance();

	/** Claims from that registration without selecting again; retirement makes acquisition fail rather than switch destinations. */
	@NotNull LifecycleDelegatingTransport acquireTransport(@Nullable MailSendControl control);

	/** Associates physical setup with this caller's observation without changing the selected registration. */
	@NotNull LifecycleDelegatingTransport acquireTransport(@Nullable MailSendControl control, @NotNull PoolConnectionObserver observer,
			@NotNull BorrowingBudget budget);

	/** A null result means the place was taken. Expiry and failed setup remain failures. */
	@Nullable LifecycleDelegatingTransport tryAcquireTransport(@NotNull MailSendControl control,
			@NotNull PoolConnectionObserver observer, @NotNull BorrowingBudget budget);

	/** Wait without borrowing. A zero-wait caller that already missed its chance fails immediately. */
	void awaitCapacity(@NotNull MailSendControl control, @NotNull BorrowingBudget budget, @NotNull Runnable beforeWait);

	/** Retains known logical-send facts on module-owned acquisition failures; unrelated failures remain unchanged. */
	@NotNull RuntimeException retainSubmissionReceipt(@NotNull RuntimeException failure, @NotNull MailSubmissionReceipt receipt);
}
