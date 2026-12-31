package org.simplejavamail.mailer.internal.util;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionSetupException;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.PoolLeaseScope;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport.BorrowingBudget;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure;
import org.simplejavamail.mailer.internal.MailerException;
import org.simplejavamail.mailer.internal.MailSendAttempt;
import org.simplejavamail.mailer.internal.MailSendDiagnosticsRecorder;

import java.util.Objects;
import java.util.function.Function;

/**
 * Owns one usable connection. Routing ends before send() is called; cleanup completes before another destination can be considered.
 * The owning execution confines acquisition, sending and cleanup to its thread; this wrapper is not independently thread-safe.
 * Cancellation may abort the underlying connection, but does not call this wrapper's close().
 */
public final class AcquiredMailTransport implements AutoCloseable {

	private final Session session;
	private final Transport transport;
	@Nullable private final LifecycleDelegatingTransport pooledLease;
	@Nullable private final MailSendControl.Registration abortRegistration;
	// A callback may handle several failures. Once a lease needs discarding, a later local refusal cannot restore it.
	private boolean mustInvalidate;
	// A caught SMTP refusal can leave the protocol usable inside a callback. An undeclared exit cannot.
	private boolean providerAbandoned;
	private boolean closed;

	private AcquiredMailTransport(final Session session, final Transport transport, @Nullable final LifecycleDelegatingTransport pooledLease,
			@Nullable final MailSendControl.Registration abortRegistration) {
		this.session = session;
		this.transport = transport;
		this.pooledLease = pooledLease;
		this.abortRegistration = abortRegistration;
	}

	public static AcquiredMailTransport acquire(final Session session, @Nullable final SelectedPoolTransport selected, final MailSendControl control,
			final PoolConnectionObserver observer, final MailSendDiagnosticsRecorder diagnostics) throws MessagingException {
		control.checkStopped();
		if (selected == null) {
			return acquireDirect(session, control, observer, diagnostics);
		}
		final BorrowingBudget budget = selected.startBorrowing(System::nanoTime);
		return Objects.requireNonNull(acquirePooled(control, observer, diagnostics, budget, setup -> selected.acquireTransport(control, setup, budget)));
	}

	/** Return null only for a missed place. Close the observation before the caller decides how to proceed. */
	@Nullable
	public static AcquiredMailTransport tryAcquirePooled(final SelectedPoolTransport selected, final MailSendControl control,
			final PoolConnectionObserver observer, final MailSendDiagnosticsRecorder diagnostics, final BorrowingBudget budget)
			throws MessagingException {
		control.checkStopped();
		return acquirePooled(control, observer, diagnostics, budget, setup -> selected.tryAcquireTransport(control, setup, budget));
	}

	@Nullable
	private static AcquiredMailTransport acquirePooled(final MailSendControl control, final PoolConnectionObserver observer,
			final MailSendDiagnosticsRecorder diagnostics, final BorrowingBudget budget,
			final Function<PoolConnectionObserver, LifecycleDelegatingTransport> claim)
			throws MessagingException {
		final ConnectionObservation observation = new ConnectionObservation(observer.connectionStarting());
		try {
			final LifecycleDelegatingTransport pooledLease = claim.apply(observePhysicalSetup(observation, diagnostics, control));
			if (pooledLease == null) {
				control.checkStopped();
				budget.claimNanos();
				return null;
			}

			// A successful handoff transfers this thread's responsibility to close(). A failed one returns it here.
			PoolLeaseScope.acquired();
			boolean handlesRead = false;
			try {
				final AcquiredMailTransport acquiredConnection = new AcquiredMailTransport(pooledLease.getSessionUsedToObtainTransport(),
						pooledLease.getTransport(), pooledLease, null);
				handlesRead = true;
				control.checkStopped();
				budget.claimNanos();
				// An already-connected lease is usable evidence too; it may recover a destination without opening another socket.
				observation.connected();
				return acquiredConnection;
			} catch (RuntimeException | Error failure) {
				returnUnhandedLease(pooledLease, handlesRead, failure);
				throw failure;
			}
		} catch (PoolConnectionSetupException failure) {
			// The pool attaches disposal failures to its wrapper only after the physical setup callback.
			final ConnectionSetupFailure settled = new ConnectionSetupFailure(failure.getCause());
			observation.failure = settled;
			throw settled;
		} finally {
			observation.finish(control);
		}
	}

	private static void returnUnhandedLease(final LifecycleDelegatingTransport lease, final boolean handlesRead, final Throwable failure) {
		try {
			// A failed read leaves the resource uncertain. After a successful read the lease itself
			// knows whether cancellation invalidated it or a healthy return is still possible.
			if (handlesRead) {
				lease.signalTransportUsed();
			} else {
				lease.signalTransportFailed();
			}
		} catch (RuntimeException | Error cleanupFailure) {
			if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
		} finally {
			PoolLeaseScope.returned();
		}
	}

	/** Progress ends at physical setup. Recovery waits for the pool to hand off a usable lease or finish disposal. */
	private static PoolConnectionObserver observePhysicalSetup(final ConnectionObservation observation,
			final MailSendDiagnosticsRecorder diagnostics, final MailSendControl control) {
		return new PoolConnectionObserver() {
			@Override
			public Attempt connectionStarting(final Transport transport) {
				final ConnectionProgressObservation progress = ConnectionProgressObservation.start(transport, diagnostics, control);
				return new Attempt() {
					@Override public void connected() { closeProgress(); }
					@Override public void failed(final Throwable failure) { closeProgress(); observation.failure = failure; }
					@Override public void abandoned() { closeProgress(); }

					private void closeProgress() {
						observation.rememberInterruption();
						if (progress != null) { progress.close(); }
					}
				};
			}
		};
	}

	private static AcquiredMailTransport acquireDirect(final Session session, final MailSendControl control,
			final PoolConnectionObserver observer, final MailSendDiagnosticsRecorder diagnostics) throws MessagingException {
		final Transport transport = TransportRunner.transportFor(session);
		ConnectionObservation observation = null;
		MailSendControl.Registration abortRegistration = null;
		try {
			abortRegistration = TransportConnectionHelper.registerAbort(transport, control);
			control.checkStopped();
			observation = new ConnectionObservation(observer.connectionStarting());
			try (ConnectionProgressObservation ignored = ConnectionProgressObservation.start(transport, diagnostics, control)) {
				try {
					TransportConnectionHelper.connectForSending(transport, session);
					control.checkStopped();
					observation.connected();
				} finally {
					observation.rememberInterruption();
				}
			}
			return new AcquiredMailTransport(session, transport, null, abortRegistration);
		} catch (RuntimeException | Error failure) {
			try {
				transport.close();
			} catch (Throwable cleanupFailure) {
				if (cleanupFailure != failure) { failure.addSuppressed(cleanupFailure); }
			} finally {
				if (abortRegistration != null) {
					abortRegistration.close();
				}
			}
			if (observation != null && failure instanceof ConnectionSetupFailure) {
				observation.failure = failure;
			}
			throw failure;
		} finally {
			if (observation != null) {
				observation.finish(control);
			}
		}
	}

	public Transport getTransport() {
		return transport;
	}

	/** Adapts an already-owned dedicated scope for one email; its caller retains responsibility for closing the actual transport. */
	public static AcquiredMailTransport borrowedForSending(final Session session, final Transport transport) {
		return new AcquiredMailTransport(session, transport, null, null);
	}

	public Session getSession() {
		return session;
	}

	/** The opening control has retired. Bind this pinned email's own deadline to the same physical transport. */
	public MailSendControl.Registration registerEmailAbort(final MailSendControl control) {
		return pooledLease == null ? TransportConnectionHelper.registerAbort(transport, control)
				: pooledLease.registerEmailAbort(control);
	}

	/** Only a live lease can carry another email inside the same open-connection callback. */
	public void requireUsableForNextEmail() {
		if (providerAbandoned || (pooledLease != null && pooledLease.isInvalidated())) {
			final String reason = providerAbandoned
					? "The provider left the connection in an unknown state."
					: "The pooled connection was aborted during an earlier send.";
			throw new MailerException(MailFailureKind.CONNECTION, reason + " Leave this withOpenConnection callback "
					+ "and open another connection for the remaining emails. This email was not submitted.", null);
		}
	}

	/** Each email supplies its own cancellation control, even on a connection shared by a batch or callback. */
	public MailSubmissionReceipt send(final Email email, final MailSendAttempt attempt, final SendingAllowance.Reservation allowance,
			final MailSendControl control) throws MessagingException {
		final Object preparationOwner = new Object();
		try {
			return TransportRunner.sendMessageOnTransport(transport, session, email, control, attempt, allowance, preparationOwner);
		} catch (MessagingException | RuntimeException | Error failure) {
			recordLeaseFailure(failure, preparationOwner);
			throw failure;
		}
	}

	/** One retry-enabled invocation; no terminal stop/failure arbitration occurs until its logical owner decides. */
	public MailSubmissionReceipt sendPrepared(final PreparedMail prepared, @Nullable final String messageId, @Nullable final String subject,
			final MailSendControl control, final MailSendAttempt attempt, final SendingAllowance.Reservation allowance) throws MessagingException {
		try {
			return TransportRunner.sendPreparedMessageOnTransport(transport, prepared, messageId, subject, control, attempt, allowance);
		} catch (MessagingException | RuntimeException | Error failure) {
			recordLeaseFailure(failure, null);
			throw failure;
		}
	}

	@Override
	public void close() throws MessagingException {
		if (closed) {
			return;
		}
		closed = true;
		try {
			if (pooledLease == null) {
				transport.close();
			} else if (mustInvalidate) {
				pooledLease.signalTransportFailed();
			} else {
				pooledLease.signalTransportUsed();
			}
		} finally {
			if (pooledLease != null) {
				PoolLeaseScope.returned();
			} else if (abortRegistration != null) {
				abortRegistration.close();
			}
		}
	}

	private void recordLeaseFailure(final Throwable failure, @Nullable final Object preparationOwner) {
		// Stop arbitration can already have translated this submission's failure.
		final Throwable original = failure instanceof MailSendTimeoutException || failure instanceof MailSendCancelledException
				? failure.getCause() : failure;
		if (original instanceof MailTransportAdapterResolver.UndeclaredProviderFailure) {
			providerAbandoned = true;
		}
		if (pooledLease != null && !mustInvalidate) {
			mustInvalidate = !TransportRunner.isLocalPreparationCompatibilityFailure(failure, preparationOwner)
					&& !TransportRunner.isTransportCompatibilityFailure(failure);
		}
	}

	/** Only the acquiring thread publishes an outcome. A pool allocator can supply evidence before the claim settles. */
	private static final class ConnectionObservation {

		private final PoolConnectionObserver.Attempt delegate;
		private final Thread caller = Thread.currentThread();
		private boolean interrupted;
		@Nullable private volatile Throwable failure;
		private boolean completed;

		private ConnectionObservation(final PoolConnectionObserver.Attempt delegate) {
			this.delegate = delegate;
		}

		/** A provider closing a failed transport can consume the acquiring thread's interrupt. */
		void rememberInterruption() {
			if (Thread.currentThread() == caller && caller.isInterrupted()) {
				interrupted = true;
			}
		}

		void connected() {
			if (interrupted || caller.isInterrupted()) {
				throw new MailerException(MailFailureKind.CONNECTION,
						"Interrupted while obtaining an SMTP connection. No email was submitted.", null);
			}
			completed = true;
			delegate.connected();
		}

		void finish(final MailSendControl control) {
			if (interrupted) {
				caller.interrupt();
			}
			if (completed) {
				return;
			}
			// An unchecked provider failure may have no typed pool wrapper. A capacity wait alone supplies no evidence.
			final Throwable settled = failure;
			if (settled == null || control.isStopRequested() || Thread.currentThread().isInterrupted()) {
				delegate.abandoned();
			} else {
				delegate.failed(settled);
			}
		}
	}
}
