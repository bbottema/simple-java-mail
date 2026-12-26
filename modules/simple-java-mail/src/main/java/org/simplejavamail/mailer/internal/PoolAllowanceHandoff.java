package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport.BorrowingBudget;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

import java.util.function.LongSupplier;

/** One ordinary acquisition. The caller owns the same uncharged reservation throughout, including on failure. */
final class PoolAllowanceHandoff {

	private final SelectedPoolTransport pool;
	private final MailSendControl control;
	private final MailSendDiagnosticsRecorder diagnostics;
	private final LongSupplier clock;

	PoolAllowanceHandoff(final SelectedPoolTransport pool, final MailSendControl control,
			final MailSendDiagnosticsRecorder diagnostics, final LongSupplier clock) {
		this.pool = pool;
		this.control = control;
		this.diagnostics = diagnostics;
		this.clock = clock;
	}

	AcquiredMailTransport borrow(final PoolConnectionObserver observer, final SendingAllowance.Reservation turn) throws MessagingException {
		final BorrowingBudget budget = pool.startBorrowing(clock);
		while (true) {
			final AcquiredMailTransport connection = AcquiredMailTransport.tryAcquirePooled(pool, control, observer, diagnostics, budget);
			if (connection != null) {
				return connection;
			}

			// A batch may need this account's turn to finish and return its lease.
			regainAllowance(turn, budget);
		}
	}

	@SuppressWarnings("try") // Keep the wake registered until the next turn or a terminal failure.
	private void regainAllowance(final SendingAllowance.Reservation turn, final BorrowingBudget budget) {
		final Runnable wake = pool.getSendingAllowance()::wakeWaiters;
		final BorrowingWait wait = new BorrowingWait(budget);
		try (MailSendControl.Registration ignored = control.onStop(wake)) {
			turn.yieldForPool(wait);
			do {
				// If another borrower wins, wake any followers that saw the brief opening.
				pool.awaitCapacity(control, budget, wake);
				control.checkStopped();
			} while (!turn.resumeAfterPool(control, wait::reportRateWait));
		} finally {
			// A stop can win after the grant but before the limiter returns to us.
			wait.reportGrantIfReceived();
		}
	}

	/** One miss. Only the sending thread captures times. Other waiters can only check precedence. */
	private final class BorrowingWait implements SendingAllowance.PoolWait {
		private final BorrowingBudget budget;
		private long rejoinedAt;
		private long grantedAt;
		private boolean granted;

		private BorrowingWait(final BorrowingBudget budget) {
			this.budget = budget;
		}

		@Override
		public long precedenceNanos() {
			if (!pool.hasCapacity() || control.isStopRequested()) {
				return 0;
			}
			return Math.min(budget.remainingNanos(), control.remainingNanos());
		}

		@Override
		public boolean tryRejoin() {
			// On expiry the next wait maps the failure outside the monitor.
			if (!pool.hasCapacity() || control.isStopRequested() || control.remainingNanos() == 0 || !budget.pauseForRate()) {
				return false;
			}
			rejoinedAt = diagnostics.samplePoolTransition();
			return true;
		}

		@Override
		public void rateGranted() {
			budget.rateGranted();
			grantedAt = diagnostics.samplePoolTransition();
			granted = true;
		}

		// Both calls run outside the limiter lock. The worker may resume much later than the decision.
		private void reportRateWait() {
			diagnostics.startRateLimitWaitAt(rejoinedAt);
		}

		private void reportGrantIfReceived() {
			if (granted) {
				diagnostics.resumeConnectionAcquisitionAt(grantedAt);
			}
		}
	}
}
