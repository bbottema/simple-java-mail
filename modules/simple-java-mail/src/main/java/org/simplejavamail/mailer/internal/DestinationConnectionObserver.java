package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.internal.util.SmtpDiagnosticText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.BooleanSupplier;

/** Shares physical setup observations between ordinary acquisition and background pool allocation, without logging credentials or provider text. */
final class DestinationConnectionObserver implements PoolConnectionObserver {

	private static final Logger LOGGER = LoggerFactory.getLogger(DestinationConnectionObserver.class);
	private final ConnectionRecovery recovery;
	private final MailSendOperations operations;
	private final String destinationDescription;
	private final BooleanSupplier backgroundConnectionSetupAllowed;

	DestinationConnectionObserver(final ConnectionRecovery recovery, final MailSendOperations operations,
			final String destinationDescription, final BooleanSupplier backgroundConnectionSetupAllowed) {
		this.recovery = recovery;
		this.operations = operations;
		this.destinationDescription = SmtpDiagnosticText.display(destinationDescription);
		this.backgroundConnectionSetupAllowed = backgroundConnectionSetupAllowed;
	}

	boolean isClosing() {
		return operations.isClosing();
	}

	/** A captured registration can protect its Session even before the Mailer owner is read. */
	MailSendOperations operations() {
		return operations;
	}

	/** @see PoolConnectionObserver#checkDeadlineSupport(Runnable) */
	@Override
	public void checkDeadlineSupport(final Runnable check) {
		if (operations.isCurrentOperation()) {
			// A send admitted on this Mailer may keep using its own member during drain.
			check.run();
			return;
		}
		try (MailSendOperations.Scope scope = operations.tryOpenScope()) {
			if (scope != null) {
				operations.withinOperation(check);
			}
		}
	}

	ConnectionRecovery recovery() {
		return recovery;
	}

	@Override
	public boolean isBackgroundConnectionAllowed() {
		return recovery.allowsBackgroundConnections() && backgroundConnectionSetupAllowed.getAsBoolean();
	}

	void reportFailoverContinuation(final ConnectionRecovery.ConnectionFailureIncident incident) {
		if (recovery.markFailoverReported(incident)) {
			LOGGER.info("Continuing through the configured failover route after the connection failure for {}", destinationDescription);
		}
	}

	@Override
	public Attempt connectionStarting() {
		return observe(recovery.observeConnection());
	}

	/** Routing supplies its owner explicitly; unrelated claims and background allocation use the unscoped observer. */
	PoolConnectionObserver forVisit(final ConnectionRecovery.ConnectionRecoveryVisit visit) {
		return new PoolConnectionObserver() {
			@Override
			public Attempt connectionStarting() {
				return observe(visit.observeConnection());
			}
		};
	}

	private Attempt observe(final ConnectionRecovery.ConnectionRecoveryObservation observation) {
		return new Attempt() {
			@Override
			public void abandoned() {
				observation.abandon();
			}

			@Override
			public void connected() {
				if (observation.recordSuccessfulConnection()) {
					LOGGER.info("SMTP connection recovered for {}; new sends can prefer this destination again", destinationDescription);
				}
			}

			@Override
			public void failed(final Throwable failure) {
				final ConnectionSetupFailure evidence = failure instanceof ConnectionSetupFailure
						? (ConnectionSetupFailure) failure : new ConnectionSetupFailure(failure);
				switch (observation.recordFailedConnection(evidence)) {
					case CLEANUP_FAILED:
						LOGGER.error("SMTP connection incident for {}: {}. Connection cleanup failed. Check the suppressed failure before retrying.",
								destinationDescription, evidence.explanation());
						break;
					case FIRST_INCIDENT:
					case CHANGED_INCIDENT:
						LOGGER.error("SMTP connection incident for {}: {}. Check this destination's connection configuration and server availability.",
								destinationDescription, evidence.explanation());
						break;
					case REPEATED_FAILURE:
						LOGGER.debug("SMTP connection recheck did not recover {}: {}", destinationDescription, evidence.explanation());
						break;
					case IGNORED:
						// A retired observation has no incident to report.
						break;
				}
			}
		};
	}
}
