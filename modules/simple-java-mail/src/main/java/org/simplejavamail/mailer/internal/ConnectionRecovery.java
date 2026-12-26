package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure.FailureHistory;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/** Factory-local recovery bookkeeping. Explicit visit ownership keeps cancellation from retiring another caller's connection. */
final class ConnectionRecovery {

	private final LongSupplier clock;
	private final CopyOnWriteArrayList<Runnable> capacitySignals = new CopyOnWriteArrayList<>();
	private ConnectionRecoveryState state = new ConnectionAttemptsAllowed(0);
	/** Ordinary pools still replenish normally until this destination participates in coordinated failover. */
	private boolean usesCoordinatedFailover;

	ConnectionRecovery() {
		this(System::nanoTime);
	}

	ConnectionRecovery(final LongSupplier clock) {
		this.clock = clock;
	}

	/** Return a detach action so a closed listener can release its reference to this destination. */
	Runnable observeChanges(final Runnable signal) {
		capacitySignals.add(signal);
		return () -> capacitySignals.remove(signal);
	}

	// Only posts a dispatcher wake-up or signals a waiting selector. No registration or pool lock is acquired.
	void signalCapacityChange() {
		capacitySignals.forEach(Runnable::run);
	}

	/** One caller's interpretation of one incident. Inspection cannot take the right to recheck. */
	synchronized Eligibility eligibility(@Nullable final FailoverPolicy policy) {
		return evaluate(state.incident(), policy);
	}

	/** An immediate batch inspection can outlive the registration. Remember even an incident due for recheck. */
	synchronized Eligibility inspectForRetainedRoute(final FailoverPolicy policy, final FailureHistory observed) {
		final ConnectionFailureIncident incident = state.incident();
		if (incident != null) {
			incident.includeIn(observed);
		}
		return evaluate(incident, policy);
	}

	/** A due check authorizes trying this connection. The batch still needs permission to use another route. */
	void requireBypassPermission(final FailoverPolicy policy) {
		final ConnectionFailureIncident incident;
		synchronized (this) {
			incident = state.incident();
		}
		if (incident != null) {
			incident.requireBypassPermission(policy, incident.latest);
		}
	}

	private Eligibility evaluate(@Nullable final ConnectionFailureIncident incident, @Nullable final FailoverPolicy policy) {
		if (incident == null || policy == null) {
			return Eligibility.READY;
		}
		if (state.recheckOwner() != null) {
			// Its owner will signal the next change. There is no timer to arm.
			return new Eligibility(incident, policy, null, 0);
		}
		final long deadline = incident.failedAt + recheckIntervalNanos(policy, incident.failedRechecks);
		return deadline - clock.getAsLong() <= 0 ? Eligibility.READY : new Eligibility(incident, policy, clock, deadline);
	}

	static final class Eligibility {
		private static final Eligibility READY = new Eligibility();
		@Nullable private final ConnectionFailureIncident incident;
		@Nullable private final ConnectionSetupFailure blockingFailure;
		@Nullable private final LongSupplier clock;
		private final long recheckAtNanos;

		private Eligibility() {
			incident = null;
			blockingFailure = null;
			clock = null;
			recheckAtNanos = 0;
		}

		private Eligibility(final ConnectionFailureIncident incident, final FailoverPolicy policy,
				@Nullable final LongSupplier clock, final long deadline) {
			this.clock = clock;
			recheckAtNanos = deadline;
			this.incident = incident;
			blockingFailure = incident.blockingFailure(policy);
		}

		boolean isReady() {
			return incident == null;
		}

		boolean maySkip() {
			return incident != null && blockingFailure == null;
		}

		ConnectionFailureIncident skippedIncident() {
			if (!maySkip()) {
				throw new IllegalStateException("Only a skipped destination contributes failover evidence.");
			}
			return Objects.requireNonNull(incident);
		}

		boolean hasDeadline() {
			return clock != null;
		}

		/** A later destination can take time to inspect. Keep this incident's original monotonic deadline. */
		long remainingDelayNanos() {
			if (isReady()) {
				return 0;
			}
			return clock == null ? Long.MAX_VALUE : Math.max(0, recheckAtNanos - clock.getAsLong());
		}

		/** Active selection explains a blocked route. Passive capacity checks just report no room. */
		boolean permitsSelection() {
			if (incident == null) {
				return true;
			}
			if (blockingFailure == null) {
				return false;
			}
			if (incident.cleanupFailure != null) {
				throw new MailerException(MailFailureKind.CONNECTION,
						"An earlier connection attempt failed and its cleanup also failed. No new connection was attempted. "
						+ "Check the suppressed cleanup failure before trying again.", blockingFailure);
			}
			throw new MailerException(MailFailureKind.CONNECTION,
					"An earlier connection attempt failed, and this Mailer's failover policy does not allow another destination "
					+ "for that failure. No new connection was attempted. A primary recheck is not due or is already running. "
					+ "Review the cause and this route's authentication/certificate permissions.", blockingFailure);
		}
	}

	synchronized void enableCoordinatedFailover() {
		usesCoordinatedFailover = true;
	}

	/** Each caller applies its own permissions and intervals to the shared incident. No connection work runs under this monitor. */
	ConnectionRecoveryVisit openVisit(@Nullable final FailoverPolicy policy) {
		final ConnectionRecoveryVisit visit;
		synchronized (this) {
			usesCoordinatedFailover |= policy != null;
			final ConnectionFailureIncident incident = state.incident();
			if (incident == null || policy == null) {
				return new ConnectionRecoveryVisit(null);
			}
			// A member can fail or recover between selection and the actual claim.
			final Eligibility current = evaluate(incident, policy);
			if (!current.permitsSelection()) {
				return new ConnectionRecoveryVisit(current.skippedIncident());
			}
			visit = new ConnectionRecoveryVisit(null);
			state = new ConnectionRecheckInProgress(state.generation + 1, incident, visit);
		}
		signalCapacityChange();
		return visit;
	}

	private static long recheckIntervalNanos(final FailoverPolicy policy, final int failedRechecks) {
		long interval = policy.getPrimaryRecheckInterval().toNanos();
		final long maximum = policy.getPrimaryMaximumRecheckInterval().toNanos();
		final int multiplier = policy.getPrimaryRecheckBackoffMultiplier();
		for (int index = 0; multiplier > 1 && index < failedRechecks && interval < maximum; index++) {
			interval = interval > maximum / multiplier ? maximum : Math.min(maximum, interval * multiplier);
		}
		return interval;
	}

	synchronized boolean allowsBackgroundConnections() {
		return !usesCoordinatedFailover || state.incident() == null;
	}

	/** Report the remedy once per incident, independently of how many operations encounter it. */
	synchronized boolean markFailoverReported(final ConnectionFailureIncident observed) {
		final ConnectionFailureIncident incident = state.incident();
		if (incident == null || incident.notice != observed.notice || incident.notice.reported) {
			return false;
		}
		incident.notice.reported = true;
		return true;
	}

	/** Background or unrelated connection work has its own lifetime, never that of an ambient recheck. */
	synchronized ConnectionRecoveryObservation observeConnection() {
		return new ConnectionRecoveryObservation(state.generation, null);
	}

	private abstract static class ConnectionRecoveryState {
		final long generation;

		ConnectionRecoveryState(final long generation) {
			this.generation = generation;
		}

		@Nullable abstract ConnectionFailureIncident incident();

		@Nullable ConnectionRecoveryVisit recheckOwner() {
			return null;
		}

		/** A failure preserves both the current generation and any visit still entitled to retry. */
		ConnectionRecoveryState withFailure(final ConnectionFailureIncident failure) {
			return new ConnectionFailureRecorded(generation, failure);
		}
	}

	private static final class ConnectionAttemptsAllowed extends ConnectionRecoveryState {
		ConnectionAttemptsAllowed(final long generation) {
			super(generation);
		}

		@Override ConnectionFailureIncident incident() {
			return null;
		}
	}

	private static class ConnectionFailureRecorded extends ConnectionRecoveryState {
		private final ConnectionFailureIncident incident;

		ConnectionFailureRecorded(final long generation, final ConnectionFailureIncident incident) {
			super(generation);
			this.incident = incident;
		}

		@Override ConnectionFailureIncident incident() {
			return incident;
		}
	}

	private static final class ConnectionRecheckInProgress extends ConnectionFailureRecorded {
		private final ConnectionRecoveryVisit owner;

		ConnectionRecheckInProgress(final long generation, final ConnectionFailureIncident incident, final ConnectionRecoveryVisit owner) {
			super(generation, incident);
			this.owner = owner;
		}

		@Override ConnectionRecoveryVisit recheckOwner() {
			return owner;
		}

		@Override ConnectionRecoveryState withFailure(final ConnectionFailureIncident failure) {
			return new ConnectionRecheckInProgress(generation, failure, owner);
		}
	}

	/** All snapshots of one outage share this notice. Only the recovery monitor may claim it. */
	private static final class ContinuationNotice {
		private boolean reported;
	}

	/** Failure evidence is a snapshot. Later observations cannot change an earlier pool inspection. */
	static final class ConnectionFailureIncident {
		private final ContinuationNotice notice;
		private final FailureHistory history = new FailureHistory();
		final ConnectionSetupFailure latest;
		@Nullable private final ConnectionSetupFailure cleanupFailure;
		private final long failedAt;
		private final int failedRechecks;

		private ConnectionFailureIncident(@Nullable final ConnectionFailureIncident previous, final ConnectionSetupFailure failure,
				final boolean cleanupCompleted, final long failedAt, final int failedRechecks) {
			notice = previous == null ? new ContinuationNotice() : previous.notice;
			if (previous != null) {
				history.include(previous.history);
			}
			latest = failure;
			history.record(failure);
			final ConnectionSetupFailure earlierCleanup = previous == null ? null : previous.cleanupFailure;
			cleanupFailure = cleanupCompleted ? earlierCleanup : failure;
			this.failedAt = failedAt;
			this.failedRechecks = failedRechecks;
		}

		private ConnectionFailurePublication changeSince(@Nullable final ConnectionFailureIncident previous) {
			if (cleanupFailure != null && (previous == null || previous.cleanupFailure == null)) {
				return ConnectionFailurePublication.CLEANUP_FAILED;
			}
			if (previous == null) {
				return ConnectionFailurePublication.FIRST_INCIDENT;
			}
			return previous.history.containsKindOf(latest) ? ConnectionFailurePublication.REPEATED_FAILURE
					: ConnectionFailurePublication.CHANGED_INCIDENT;
		}

		void includeIn(final FailureHistory destination) {
			destination.include(history);
			if (cleanupFailure != null) {
				destination.recordCleanupFailure(cleanupFailure);
			}
		}

		@Nullable
		private ConnectionSetupFailure blockingFailure(final FailoverPolicy policy) {
			return cleanupFailure != null ? cleanupFailure : history.blockingFailure(policy);
		}

		/** A due check may try the primary even when bypassing it would still be prohibited. */
		void requireBypassPermission(final FailoverPolicy policy, final ConnectionSetupFailure current) {
			final ConnectionSetupFailure blocked = blockingFailure(policy);
			if (blocked != null) {
				final var failure = new MailerException(MailFailureKind.CONNECTION,
						cleanupFailure != null
								? "The relay is still unavailable and cleanup of an earlier connection failed. Failover has stopped."
								: "The relay is still unavailable and this policy forbids bypassing an earlier failure. No email was submitted.",
						blocked);
				if (blocked != current) {
					failure.addSuppressed(current);
				}
				throw failure;
			}
		}
	}

	/** Internal publication result lets logging distinguish a repeated incident from a discarded late result. */
	enum ConnectionFailurePublication { FIRST_INCIDENT, CHANGED_INCIDENT, CLEANUP_FAILED, REPEATED_FAILURE, IGNORED }

	final class ConnectionRecoveryObservation {
		private final long generation;
		@Nullable private final ConnectionRecoveryVisit owner;
		private boolean completed;

		private ConnectionRecoveryObservation(final long generation, @Nullable final ConnectionRecoveryVisit owner) {
			this.generation = generation;
			this.owner = owner;
		}

		boolean recordSuccessfulConnection() {
			final boolean recovered;
			synchronized (ConnectionRecovery.this) {
				if (!claimPublication()) {
					return false;
				}
				recovered = state.incident() != null;
				// A usable connection clears the incident and fences all overlapping older failures.
				state = new ConnectionAttemptsAllowed(state.generation + 1);
			}
			if (recovered) {
				signalCapacityChange();
			}
			return recovered;
		}

		ConnectionFailurePublication recordFailedConnection(final ConnectionSetupFailure failure) {
			// Inspect the settled exception once, before taking any recovery or pool selection lock.
			final boolean cleanupCompleted = !failure.hasUnresolvedCleanup();
			final ConnectionFailurePublication publication;
			synchronized (ConnectionRecovery.this) {
				if (!claimPublication()) {
					return ConnectionFailurePublication.IGNORED;
				}
				final ConnectionFailureIncident previous = state.incident();
				final ConnectionFailureIncident incident = new ConnectionFailureIncident(previous, failure, cleanupCompleted,
						clock.getAsLong(), failedRecheckCount(previous));
				state = state.withFailure(incident);
				if (owner != null) {
					owner.published = incident.notice;
				}
				publication = incident.changeSince(previous);
			}
			signalCapacityChange();
			return publication;
		}

		private int failedRecheckCount(@Nullable final ConnectionFailureIncident previous) {
			final int count = previous == null ? 0 : previous.failedRechecks;
			// Only the first failure published by the due visit advances its interval.
			if (owner == null || state.recheckOwner() != owner || owner.published != null) {
				return count;
			}
			return count == Integer.MAX_VALUE ? count : count + 1;
		}

		void abandon() {
			synchronized (ConnectionRecovery.this) {
				completed = true;
			}
		}

		/** Called only under the recovery monitor; visit retirement does not fence independent work. */
		private boolean claimPublication() {
			if (completed || generation != state.generation || (owner != null && owner.closed)) {
				return false;
			}
			completed = true;
			return true;
		}
	}

	/** A visit explicitly owns its observations, including immediate retries, but never another visit's work. */
	final class ConnectionRecoveryVisit implements AutoCloseable {
		@Nullable final ConnectionFailureIncident skipped;
		@Nullable private ContinuationNotice published;
		private boolean closed;

		private ConnectionRecoveryVisit(@Nullable final ConnectionFailureIncident skipped) {
			this.skipped = skipped;
		}

		boolean shouldAttemptConnection() {
			return skipped == null;
		}

		/**
		 * A late connection can lose the right to publish while it waits for the greeting.
		 * Its caller must still respect every current restriction before moving on.
		 * Only a visit that contributed evidence may announce the remedy for this incident.
		 */
		@Nullable
		ConnectionFailureIncident checkContinuation(final FailoverPolicy policy, final ConnectionSetupFailure failure,
				@Nullable final FailureHistory cluster) {
			final ConnectionFailureIncident current;
			final boolean contributed;
			synchronized (ConnectionRecovery.this) {
				current = state.incident();
				if (current == null) {
					return null;
				}
				contributed = published == current.notice;
			}
			current.requireBypassPermission(policy, failure);
			if (cluster != null) {
				current.includeIn(cluster);
			}
			return contributed ? current : null;
		}

		ConnectionRecoveryObservation observeConnection() {
			if (!shouldAttemptConnection()) {
				throw new IllegalStateException("A skipped destination has no connection attempt to observe.");
			}
			synchronized (ConnectionRecovery.this) {
				return new ConnectionRecoveryObservation(state.generation, this);
			}
		}

		@Override
		public void close() {
			synchronized (ConnectionRecovery.this) {
				closed = true;
				if (state.recheckOwner() != this) {
					return;
				}
				state = new ConnectionFailureRecorded(state.generation, state.incident());
			}
			signalCapacityChange();
		}
	}
}
