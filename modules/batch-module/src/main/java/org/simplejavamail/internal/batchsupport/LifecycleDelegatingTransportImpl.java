package org.simplejavamail.internal.batchsupport;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport.BorrowingBudget;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.smtpconnectionpool.SmtpTransportLease;

/** Keeps one lease responsible for cancellation and disposal until its caller returns it. */
final class LifecycleDelegatingTransportImpl implements LifecycleDelegatingTransport {
	private final BatchTransportEngine<?> engine;
	private final SmtpTransportLease transportLease;
	private final Session session;
	private final Transport transport;
	@Nullable private final MailSendControl.Registration stopRegistration;

	/** A stop can race the transfer from the upstream claim to this lease's own abort registration. */
	static LifecycleDelegatingTransport pickup(final BatchTransportEngine<?> engine, final SmtpTransportLease lease,
			@Nullable final MailSendControl control, @Nullable final BorrowingBudget budget) {
		final var transport = new LifecycleDelegatingTransportImpl(engine, lease, control);
		try {
			if (control != null) {
				control.checkStopped();
			}
			if (budget != null) {
				budget.claimNanos();
			}
			return transport;
		} catch (RuntimeException | Error failure) {
			transport.fenceStopRegistration();
			returnBeforePickup(engine, lease, true, failure);
			throw failure;
		}
	}

	/** Preserve the original stop or timeout while a late lease returns or completes disposal. */
	static void returnBeforePickup(final BatchTransportEngine<?> engine, final SmtpTransportLease lease,
			final boolean reusable, final Throwable failure) {
		try {
			if (reusable) {
				engine.release(lease);
			} else {
				engine.invalidate(lease);
			}
		} catch (RuntimeException | Error cleanup) {
			if (failure != cleanup) {
				failure.addSuppressed(cleanup);
			}
		} finally {
			awaitInvalidatedDisposal(lease, failure);
		}
	}

	LifecycleDelegatingTransportImpl(final BatchTransportEngine<?> engine, final SmtpTransportLease transportLease,
			@Nullable final MailSendControl control) {
		this.engine = engine;
		this.transportLease = transportLease;
		try {
			// A stop can run inline during registration. Disposal can then clear the underlying pool object
			// before the caller even gets this handle. Copy both references while the lease is still ours.
			session = transportLease.getSession();
			transport = transportLease.getTransport();
			stopRegistration = control == null ? null : registerEmailAbort(control);
		} catch (RuntimeException | Error failure) {
			invalidateAndAwaitDisposal(failure);
			throw failure;
		}
	}

	@NotNull
	@Override
	public Session getSessionUsedToObtainTransport() {
		return session;
	}

	@NotNull
	@Override
	public Transport getTransport() {
		return transport;
	}

	@Override
	@NotNull
	public MailSendControl.Registration registerEmailAbort(@NotNull final MailSendControl control) {
		// The provider action alone closes a socket. The lease also removes the connection from reuse,
		// including when the server already accepted the message and the send returns normally.
		return MailTransportLifecycleResolver.registerAbort(transport, control,
				transportLease.getCancellation().map(cancellation -> cancellation::request));
	}

	@Override
	public boolean isInvalidated() {
		return transportLease.getState() == SmtpTransportLease.State.INVALIDATED;
	}

	@Override
	public void signalTransportUsed() {
		fenceStopRegistration();
		try {
			engine.release(transportLease);
		} catch (RuntimeException | Error releaseFailure) {
			awaitInvalidatedDisposal(transportLease, releaseFailure);
			throw releaseFailure;
		}
		awaitInvalidatedDisposal(transportLease);
	}

	@Override
	public void signalTransportFailed() {
		// An unhealthy connection will not be reused; close its socket before provider cleanup can wait for QUIT.
		Throwable abortFailure = null;
		try {
			transportLease.getCancellation().ifPresent(cancellation -> cancellation.request());
		} catch (RuntimeException | Error failure) {
			abortFailure = failure;
			throw failure;
		} finally {
			fenceStopRegistration();
			invalidateAndAwaitDisposal(abortFailure);
		}
	}

	private void invalidateAndAwaitDisposal(@Nullable final Throwable abortFailure) {
		Throwable primaryFailure = abortFailure;
		try {
			engine.invalidate(transportLease);
		} catch (RuntimeException | Error invalidationFailure) {
			if (primaryFailure == null) {
				primaryFailure = invalidationFailure;
				throw invalidationFailure;
			}
			if (primaryFailure != invalidationFailure) {
				primaryFailure.addSuppressed(invalidationFailure);
			}
		} finally {
			awaitInvalidatedDisposal(transportLease, primaryFailure);
		}
	}

	private void fenceStopRegistration() {
		if (stopRegistration != null) {
			stopRegistration.close();
		}
	}

	private static void awaitInvalidatedDisposal(final SmtpTransportLease transportLease) {
		if (transportLease.getState() == SmtpTransportLease.State.INVALIDATED) {
			transportLease.getDisposalCompletion().toCompletableFuture().join();
		}
	}

	private static void awaitInvalidatedDisposal(final SmtpTransportLease transportLease, @Nullable final Throwable primaryFailure) {
		try {
			awaitInvalidatedDisposal(transportLease);
		} catch (RuntimeException | Error disposalFailure) {
			if (primaryFailure == null) {
				throw disposalFailure;
			}
			if (primaryFailure != disposalFailure) {
				primaryFailure.addSuppressed(disposalFailure);
			}
		}
	}
}
