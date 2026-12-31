package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.MailFailureKind;

import jakarta.mail.MessagingException;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Owns the selected connection and participating Mailer lifetimes. Routing may acquire this scope, but cannot submit through it.
 * Ordinary sends add a prepared email and reservation; retained scopes add their per-email work later. Execution confines this owner to one thread.
 */
abstract class RoutedConnectionScope implements AutoCloseable, MailSendOperations.Participants {

	final MailerImpl initiator;
	final MailerImpl selectedDestination;
	final List<MailerImpl> routeStages;
	private final MailSendOperations initiatorOperations;
	private final MailSendDiagnosticsRecorder diagnostics;
	private final List<MailSendOperations.Scope> delegatedScopes = new ArrayList<>();
	@Nullable private AcquiredMailTransport acquiredTransport;
	private boolean scopeClosed;

	RoutedConnectionScope(final MailerImpl initiator, final MailerImpl destination, final List<MailerImpl> stages,
			final MailSendDiagnosticsRecorder diagnostics) {
		this.initiator = initiator;
		initiatorOperations = initiator.operations();
		selectedDestination = destination;
		routeStages = List.copyOf(stages);
		this.diagnostics = diagnostics;
		try {
			retainParticipatingMailerScopes();
		} catch (RuntimeException | Error failure) {
			closeDelegatedScopes();
			throw failure;
		}
	}

	private void retainParticipatingMailerScopes() {
		// The route rejects repeated stages before preparation. Only the selected cluster peer can be extra.
		for (MailerImpl stage : routeStages) {
			if (stage != initiator) {
				delegatedScopes.add(stage.retainDelegatedScope());
			}
		}
		if (!retains(selectedDestination.operations())) {
			delegatedScopes.add(selectedDestination.retainDelegatedScope());
		}
	}

	/** The route's retry boundary calls only this final method: no MIME conversion, provider invocation or application callback. */
	final void acquireConnection(@Nullable final SelectedPoolTransport selected, final MailSendControl control, final PoolConnectionObserver observer) {
		acquire(selected, control, observer, false);
	}

	/** A batch already owns a working route. Release this candidate's participation if another caller wins. */
	final boolean tryReplacement(final SelectedPoolTransport selected, final MailSendControl control, final PoolConnectionObserver observer) {
		return acquire(selected, control, observer, true);
	}

	private boolean acquire(@Nullable final SelectedPoolTransport selected, final MailSendControl control,
			final PoolConnectionObserver observer, final boolean replacing) {
		try {
			control.checkStopped();
			if (selectedDestination.usesSmtpConnection()) {
				diagnostics.startConnectionAcquisition();
				if (diagnostics.retainsConnectionHistory()) {
					diagnostics.beginConnectionStep(selectedDestination.definition().name, selectedDestination.logicalHost(), selectedDestination.logicalPort());
				}
				if (replacing) {
					acquiredTransport = AcquiredMailTransport.tryAcquirePooled(selected, control, observer, diagnostics,
							selected.startBorrowing(System::nanoTime));
					if (acquiredTransport == null) {
						close();
						return false;
					}
				} else {
					acquiredTransport = borrow(selected, control, observer);
				}
			}
			return true;
		} catch (MessagingException | RuntimeException | Error failure) {
			closeAfterFailure(failure);
			if (failure instanceof Error) {
				throw (Error) failure;
			}
			// Preserve setup evidence and cancellation identities, but keep pool/provider setup errors in the public MailException family.
			throw failure instanceof MailException ? (MailException) failure
					: new MailerException(MailFailureKind.CONNECTION,
							"Couldn't acquire the selected SMTP connection; no email was submitted. Check the cause for details.", failure);
		}
	}

	AcquiredMailTransport borrow(@Nullable final SelectedPoolTransport selected, final MailSendControl control,
			final PoolConnectionObserver observer) throws MessagingException {
		return AcquiredMailTransport.acquire(selectedDestination.getSession(), selected, control, observer, diagnostics);
	}

	public final AcquiredMailTransport transport() {
		if (acquiredTransport == null || scopeClosed) {
			throw new IllegalStateException("This send has no open SMTP connection.");
		}
		return acquiredTransport;
	}

	/** A cluster may have supplied a different physical destination for this stage. */
	final boolean atLastStage(final MailerImpl stage) {
		return routeStages.get(routeStages.size() - 1) == stage;
	}

	final void requireOpenScope() {
		if (scopeClosed) {
			throw new IllegalStateException("This open-connection sender's scope has ended; send through the Mailer or open a new scope.");
		}
	}

	final <T> T executeWithinOwners(final Supplier<T> operation) {
		return initiatorOperations.withinOperation(this, operation);
	}

	@Override
	public final void forEachDelegate(final Consumer<MailSendOperations.Scope> action) {
		delegatedScopes.forEach(action);
	}

	// Published with the retry continuation. Membership is fixed after construction. A late
	// executor callback only depends on the participants whose scopes are still active.
	@Override
	public final boolean retains(final MailSendOperations participant) {
		if (initiatorOperations == participant) {
			return true;
		}
		for (MailSendOperations.Scope scope : delegatedScopes) {
			if (scope.retains(participant)) {
				return true;
			}
		}
		return false;
	}

	final void closeAfterFailure(final Throwable failure) {
		diagnostics.failed();
		try {
			close();
		} catch (MessagingException | RuntimeException | Error cleanupFailure) {
			final Throwable secondary = cleanupCause(cleanupFailure);
			if (failure != secondary) {
				failure.addSuppressed(secondary);
			}
		}
	}

	@Override
	public void close() throws MessagingException {
		if (scopeClosed) {
			return;
		}
		scopeClosed = true;
		try {
			closeAttemptResources();
		} finally {
			closeDelegatedScopes();
		}
	}

	/** Retry waits keep participating Mailers alive, but own no ordinary lease or sending reservation. */
	final void closeAttemptResources() throws MessagingException {
		diagnostics.startCleanup();
		Throwable primaryFailure = null;
		try {
			primaryFailure = executeWithinOwners(this::closeConnection);
		} catch (RuntimeException | Error failure) {
			primaryFailure = failure;
		}
		try {
			releaseReservation();
		} catch (RuntimeException | Error failure) {
			if (primaryFailure == null) {
				primaryFailure = failure;
			} else if (primaryFailure != failure) {
				primaryFailure.addSuppressed(failure);
			}
		}
		try {
			if (primaryFailure != null) {
				diagnostics.failed();
			}
			throwCleanupFailure(primaryFailure);
		} finally {
			diagnostics.cleanupCompleted();
		}
	}

	@Nullable
	private Throwable closeConnection() {
		final AcquiredMailTransport connection = acquiredTransport;
		// Detach before cleanup: a thrown close must not make terminal cleanup dispose the connection a second time.
		acquiredTransport = null;
		try {
			if (connection != null) {
				connection.close();
			}
			return null;
		} catch (Throwable failure) {
			// A provider can escape the checked close contract. Return the allowance before propagating it.
			return failure;
		}
	}

	/** Ordinary sending owns one reservation; retained connections reserve and release separately for each email. */
	void releaseReservation() { }

	private void closeDelegatedScopes() {
		for (int index = delegatedScopes.size() - 1; index >= 0; index--) {
			delegatedScopes.get(index).close();
		}
	}

	/** Preserve the original cleanup exception so try-with-resources can suppress it on the actual send failure. */
	private static void throwCleanupFailure(@Nullable final Throwable failure) throws MessagingException {
		if (failure instanceof MessagingException) {
			throw (MessagingException) failure;
		}
		if (failure instanceof RuntimeException) {
			throw (RuntimeException) failure;
		}
		if (failure instanceof Error) {
			throw (Error) failure;
		}
		if (failure != null) {
			throw new UndeclaredCloseFailure(failure);
		}
	}

	/** The shared scope reports its own failure. A per-email owner attaches the original cause to its receipt or refusal. */
	static Throwable cleanupCause(final Throwable failure) {
		return failure instanceof UndeclaredCloseFailure ? failure.getCause() : failure;
	}

	private static final class UndeclaredCloseFailure extends MailerException {
		private static final long serialVersionUID = 1L;

		private UndeclaredCloseFailure(final Throwable cause) {
			super(MailFailureKind.CLEANUP, "The mail provider failed while closing its connection.", cause);
		}
	}
}
