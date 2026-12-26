package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailSender;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.OpenConnectionCallback;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.internal.telemetry.MailSendTelemetryBridge;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.simplejavamail.internal.util.Preconditions.verifyNonnull;

/** Adapts the same connection route to lazy batches and pinned application scopes; it never replays the current email or callback. */
final class FailoverSharedSends {

	private final MailerImpl initiatingMailer;
	private final MailSendOperations sendOperations;
	private final MailSendObserverNotifier observerNotifier;

	FailoverSharedSends(final MailerImpl initiator, final MailSendOperations operations, final MailSendObserverNotifier observer) {
		this.initiatingMailer = initiator;
		this.sendOperations = operations;
		this.observerNotifier = observer;
	}

	void sendBatch(final Iterable<Email> emails, final MailSendControl control) {
		control.checkStopped();
		final Iterator<Email> iterator = emails.iterator();
		control.checkStopped();
		if (!iterator.hasNext()) {
			return;
		}
		try (RetainedRoute route = new RetainedRoute(control)) {
			boolean more;
			do {
				// A search checks for a stop on entry. Reusing the current connection goes straight to the source guard.
				final RoutedMailConnection connection = route.selectConnection();
				// The source can call close() too. It must see every owner keeping this route alive.
				more = connection.executeWithinOwners(() -> {
					control.checkStopped();
					final Email email = verifyNonnull(iterator.next());
					sendObservedEmail(connection, email, control);
					// Only an untouched email may switch back to a recovered primary.
					control.checkStopped();
					return iterator.hasNext();
				});
			} while (more);
		}
	}

	/** A batch observer runs before the next email is selected, while its retained route remains alive on this execution stack. */
	private void sendObservedEmail(final RoutedMailConnection routedConnection, final Email email, final MailSendControl control) {
		final MailSendAttempt attempt = observerNotifier.beginAttempt(email, control);
		attempt.readyForAdmission();
		final MailSubmissionReceipt receipt;
		try (MailSendTelemetryBridge.Scope ignored = attempt.attachTelemetry()) {
			receipt = routedConnection.send(email, attempt, control);
		} catch (RuntimeException | Error failure) {
			attempt.completeWithFailure(failure);
			throw failure;
		}
		attempt.completeSuccessfully(receipt);
	}

	<E extends Exception> void withOpenConnection(final OpenConnectionCallback<E> callback) throws E {
		final MailSendOperation<RoutedMailConnection> openingOperation = sendOperations.begin(unused -> { }, failure -> { });
		try (RetainedRoute route = new RetainedRoute(openingOperation.control())) {
			final RoutedMailConnection routedConnection = openingOperation.executeSync(route::selectConnection);
			requireScopedSenderSupport(routedConnection);
			invokePinnedCallback(routedConnection, callback);
		}
	}

	private void requireScopedSenderSupport(final RoutedMailConnection connection) {
		if (connection.selectedDestination.getOperationalConfig().getCustomMailer() != null) {
			throw new MailerException("The selected failover destination uses CustomMailer, which owns its connections. "
					+ "Use ordinary sending or configure an SMTP Mailer for withOpenConnection; the callback was not invoked.");
		}
	}

	private <E extends Exception> void invokePinnedCallback(final RoutedMailConnection routedConnection, final OpenConnectionCallback<E> callback) throws E {
		final ScopedMailSender sender = new ScopedMailSender(new PinnedSender(routedConnection));
		try {
			routedConnection.executeWithinOwners(() -> {
				try {
					callback.accept(sender);
					return null;
				} catch (RuntimeException failure) {
					throw failure;
				} catch (Exception failure) {
					throw new CheckedCallbackFailure(failure);
				}
			});
		} catch (CheckedCallbackFailure failure) {
			@SuppressWarnings("unchecked") final E original = (E) failure.getCause();
			throw original;
		} finally {
			sender.endCallback();
		}
	}

	private final class PinnedSender implements MailSender {
		private final RoutedMailConnection connection;

		private PinnedSender(final RoutedMailConnection connection) {
			this.connection = connection;
		}

		/** @see MailSender#sendMail(Email) */
		@Override
		public MailSubmissionReceipt sendMail(final Email email) {
			final Email checked = verifyNonnull(email);
			final MailSendAttempt attempt = observerNotifier.beginAttempt(checked);
			final MailSendOperation<MailSubmissionReceipt> operation = sendOperations.beginEmail(attempt);
			attempt.readyForAdmission();
			return operation.executeSync(() -> connection.send(checked, attempt, operation.control()));
		}
	}

	/** One execution owns the iterator, the original membership and the connection still owed to cleanup. */
	private final class RetainedRoute implements MailConnectionRoute.DestinationPreparation<RoutedMailConnection>, AutoCloseable {
		private final MailSendControl control;
		private final Map<UUID, Set<PoolConnectionObserver>> originalMembers = new HashMap<>();
		@Nullable private RoutedMailConnection retained;

		RetainedRoute(final MailSendControl control) {
			this.control = control;
		}

		RoutedMailConnection selectConnection() {
			if (retained == null) {
				retained = acquire();
			} else if (retained.routeStages.size() > 1) {
				// Keep the previous participants protected during setup and retirement.
				return retained.executeWithinOwners(this::reconsiderEarlierDestinations);
			}
			return retained;
		}

		private RoutedMailConnection acquire() {
			return new MailConnectionRoute<>(initiatingMailer, null, control, this, originalMembers).execute();
		}

		private RoutedMailConnection reconsiderEarlierDestinations() {
			final RoutedMailConnection previous = retained;
			final RoutedMailConnection selected = acquire();
			if (previous != selected) {
				// The outer scope must own the replacement even when closing the previous lease throws.
				retained = selected;
				selected.executeWithinOwners(() -> {
					previous.close();
					return null;
				});
			}
			return selected;
		}

		@Override
		public RoutedMailConnection prepare(final MailerImpl destination, @Nullable final SelectedPoolTransport registration,
				final List<MailerImpl> stages) {
			return new RoutedMailConnection(initiatingMailer, destination, registration, stages, control);
		}

		@Override
		@Nullable
		public RoutedMailConnection retainedConnection() {
			return retained;
		}

		@Override
		public void close() {
			if (retained != null) {
				retained.close();
			}
		}
	}

	private static final class CheckedCallbackFailure extends RuntimeException {
		private static final long serialVersionUID = 1L;

		private CheckedCallbackFailure(final Exception cause) {
			super(cause);
		}
	}
}
