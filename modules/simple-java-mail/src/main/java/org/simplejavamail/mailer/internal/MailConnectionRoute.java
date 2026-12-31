package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.MailFailureKind;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailureIncident;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure.FailureHistory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

/** One finite connection-routing operation. It never calls another Mailer's public send API and never catches submission failures. */
final class MailConnectionRoute<T extends RoutedConnectionScope> {

	private final MailerImpl initiator;
	@Nullable private final MailSendAttempt attempt;
	private final MailSendDiagnosticsRecorder diagnostics;
	private final DestinationPreparation<T> destinationPreparation;
	private final MailSendControl control;
	private final List<MailerImpl> routeStages = new ArrayList<>();
	private final List<Runnable> continuationNotices = new ArrayList<>();
	@Nullable private final Map<UUID, Set<PoolConnectionObserver>> originalMembers;
	private final Map<UUID, FailureHistory> visitedClusters = new HashMap<>();
	@Nullable private ConnectionSetupFailure lastFailure;
	private int failedAcquisitions;
	private int cachedSkips;

	MailConnectionRoute(final MailerImpl initiator, final MailSendAttempt attempt, final MailSendControl control,
			final DestinationPreparation<T> preparation) {
		this(initiator, attempt, control, preparation, null);
	}

	MailConnectionRoute(final MailerImpl initiator, @Nullable final MailSendAttempt attempt, final MailSendControl control,
			final DestinationPreparation<T> preparation, @Nullable final Map<UUID, Set<PoolConnectionObserver>> originalMembers) {
		this.initiator = initiator;
		this.attempt = attempt;
		this.diagnostics = attempt == null ? MailSendDiagnosticsRecorder.unobserved() : attempt.diagnostics();
		this.control = control;
		this.destinationPreparation = preparation;
		this.originalMembers = originalMembers;
	}

	T execute() {
		final T previous = destinationPreparation.retainedConnection();
		final T selected = visitStage(initiator, null);
		if (previous == null) {
			return selected;
		}

		// During recovery the batch still owns its old scope. Even a usable replacement
		// may bypass a stage that learned of a new refusal while we were connecting.
		try {
			checkProposedRoute(selected);
			return selected;
		} catch (RuntimeException | Error failure) {
			if (selected != previous) {
				selected.closeAfterFailure(failure);
			}
			throw failure;
		}
	}

	private void checkProposedRoute(final T proposed) {
		control.checkStopped();
		for (MailerImpl stage : proposed.routeStages) {
			if (proposed.atLastStage(stage)) {
				break;
			}
			// Every intermediate stage owns the explicit relationship to its successor.
			final FailoverPolicy policy = stage.getOperationalConfig().getFailoverPolicy();
			if (stage.supportsPoolCapacity()) {
				checkRetainedGroup(stage, policy);
			} else {
				stage.definition().recovery.requireBypassPermission(policy);
			}
		}
		control.checkStopped();
	}

	private void checkRetainedGroup(final MailerImpl stage, final FailoverPolicy policy) {
		final UUID cluster = stage.getOperationalConfig().getClusterKey();
		final FailureHistory observed = visitedClusters.get(cluster);
		if (observed != null) {
			requirePermission(observed, policy);
		}

		// Inspect original registrations only. An admitted member can be draining,
		// and a new registration under the same key cannot speak for its predecessor.
		final Set<PoolConnectionObserver> captured = originalMembers == null ? null : originalMembers.get(cluster);
		if (captured == null) {
			throw originalMembersGone();
		}
		boolean present = false;
		for (PoolConnectionObserver member : stage.poolModule().poolMembers(cluster).values()) {
			if (captured.contains(member)) {
				present = true;
				PoolCapacity.requireBypassPermission(member, policy);
			}
		}
		if (!present) {
			throw originalMembersGone();
		}
	}

	private static void requirePermission(final FailureHistory earlier, final FailoverPolicy policy) {
		final ConnectionSetupFailure blocked = earlier.blockingFailure(policy);
		if (earlier.hasCleanupFailure()) {
			throw new MailerException(MailFailureKind.CONNECTION, "A connection in this SMTP cluster failed and its cleanup also failed. "
					+ "The batch has stopped before reading the next email. Check the suppressed cleanup failure.", blocked);
		}
		if (blocked != null) {
			throw new MailerException(MailFailureKind.CONNECTION, "An earlier attempt in this SMTP cluster failed. "
					+ "The next Mailer's failover policy does not allow continuing after that failure. No email was submitted.", blocked);
		}
	}

	private static MailerException originalMembersGone() {
		return new MailerException(MailFailureKind.CAPACITY,
				"No original SMTP pool member can accept this send. No email was submitted.", null);
	}

	private T visitStage(final MailerImpl stage, @Nullable final FailoverPolicy inheritedPolicy) {
		control.checkStopped();
		if (routeStages.contains(stage)) {
			throw new IllegalStateException("The failover route returned to a Mailer already visited by this send. No message was replayed.");
		}
		routeStages.add(stage);
		final T retained = destinationPreparation.retainedConnection();
		if (retained == null && stage != initiator) {
			return stage.withDelegatedOperation(() -> visitStageAfterLifecycleAdmission(stage, inheritedPolicy));
		}
		// A batch follows its original path from the start. Every stage up to the retained
		// connection already admitted it. A draining stage can finish on that connection.
		if (retained != null && (retained.atLastStage(stage) || stage.operations().isClosing())) {
			return retained;
		}
		return visitStageAfterLifecycleAdmission(stage, inheritedPolicy);
	}

	private T visitStageAfterLifecycleAdmission(final MailerImpl stage, @Nullable final FailoverPolicy inheritedPolicy) {
		final FailoverPolicy configuredPolicy = stage.getOperationalConfig().getFailoverPolicy();
		final FailoverPolicy effectivePolicy = configuredPolicy != null ? configuredPolicy : inheritedPolicy;
		final T result = visitCandidateGroup(stage, effectivePolicy);
		if (result != null) {
			return result;
		}
		if (stage.failoverMailer() != null) {
			leavingDestination();
			return visitStage(stage.failoverMailer(), effectivePolicy);
		}
		throw connectionRouteExhausted();
	}

	@Nullable
	private T visitCandidateGroup(final MailerImpl stage, @Nullable final FailoverPolicy policy) {
		if (!stage.supportsPoolCapacity()) {
			return visitCandidate(stage, null, policy, null);
		}
		if (policy == null) {
			final Runnable onWait = diagnostics.observesPoolWait() ? diagnostics::waitingForPool : null;
			return visitSelectedCandidate(stage, stage.connectionCandidate(control, onWait), null, null);
		}
		final UUID cluster = stage.getOperationalConfig().getClusterKey();
		final FailureHistory earlier = visitedClusters.get(cluster);
		if (earlier != null) {
			// Reuse the evidence from the pinned registrations, never the first stage's permission to continue.
			requirePermission(earlier, policy);
			return null;
		}
		final FailureHistory failures = new FailureHistory();
		visitedClusters.put(cluster, failures);
		return new ClusterVisits(stage, cluster, policy, failures).execute();
	}

	/** Confined to this traversal's executing thread. Only identities survive a selection, never an order of alternatives. */
	private final class ClusterVisits {
		private final MailerImpl stage;
		private final UUID cluster;
		private final FailoverPolicy policy;
		private final FailureHistory failures;
		@Nullable private Set<PoolConnectionObserver> remaining;
		private long spentSelectingNanos;

		private ClusterVisits(final MailerImpl stage, final UUID cluster, final FailoverPolicy policy,
				final FailureHistory failures) {
			this.stage = stage;
			this.cluster = cluster;
			this.policy = policy;
			this.failures = failures;
			if (originalMembers != null && originalMembers.containsKey(cluster)) {
				remaining = Collections.newSetFromMap(new IdentityHashMap<>());
				remaining.addAll(originalMembers.get(cluster));
			}
		}

		@Nullable
		private T execute() {
			final Runnable onWait = diagnostics.observesPoolWait() ? diagnostics::waitingForPool : null;
			while (remaining == null || !remaining.isEmpty()) {
				leavingDestination();
				final PoolCapacity.Selection eligibility = new PoolCapacity.Selection(stage, policy, remaining);
				final T retained = destinationPreparation.retainedConnection();
				final SelectedPoolTransport selected = selectMember(eligibility, onWait, retained);
				if (selected == null) {
					if (retained != null) {
						control.checkStopped();
						if (eligibility.hadEligibleMember()) {
							return retained;
						}
						// No eligible member. Only actual failure evidence permits considering the next stage.
						break;
					}

					// Retirement alone cannot justify failover. Once a live member has failed or
					// been skipped, a departed peer's refusal can still restrict the next stage.
					if (!failures.isEmpty()) {
						eligibility.recordExclusions(failures);
					}
					break;
				}
				// Commit this identity before preparation. Only this visit may use it, including its bounded setup retries.
				if (!remaining.remove(selected.getConnectionObserver())) {
					throw new IllegalStateException("The pool returned a registration outside this traversal.");
				}
				final T connected = visitSelectedCandidate(stage, selected, policy, failures);
				if (connected != null) {
					return connected;
				}
				if (retained == null) {
					eligibility.recordExclusions(failures);
				}
			}
			if (failures.isEmpty()) {
				throw originalMembersGone();
			}
			return null;
		}

		@Nullable
		private SelectedPoolTransport selectMember(final PoolCapacity.Selection eligibility, @Nullable final Runnable onWait,
				@Nullable final T retained) {
			control.checkStopped();
			final long started = System.nanoTime();
			if (retained != null) {
				// Original membership is fixed. Distinguish a full group from a group excluded by recovery policy.
				final SelectedPoolTransport choice = stage.poolModule()
						.trySelectAvailableTransport(cluster, control, eligibility.forRetainedRoute(failures), spentSelectingNanos);
				spentSelectingNanos += System.nanoTime() - started;
				return choice;
			}
			final BatchModule.CandidateSelection result = stage.connectionCandidates(control, eligibility, onWait, spentSelectingNanos);
			spentSelectingNanos += System.nanoTime() - started;
			if (remaining == null) {
				capture(result.members);
			}
			if (result.chosen == null) {
				recordDefinitiveSkips(result.members, eligibility);
			}
			return result.chosen;
		}

		private void capture(final List<SelectedPoolTransport> members) {
			remaining = Collections.newSetFromMap(new IdentityHashMap<>());
			members.forEach(candidate -> remaining.add(candidate.getConnectionObserver()));
			if (originalMembers != null) {
				final Set<PoolConnectionObserver> captured = Collections.newSetFromMap(new IdentityHashMap<>());
				captured.addAll(remaining);
				originalMembers.put(cluster, captured);
			}
		}

		/** A member can recover before a later choice. Only count definitive skips at exhaustion. */
		private void recordDefinitiveSkips(final List<SelectedPoolTransport> members, final PoolCapacity.Selection eligibility) {
			for (SelectedPoolTransport candidate : members) {
				final ConnectionFailureIncident cached = eligibility.skippedIncident(candidate.getConnectionObserver());
				if (cached == null || !candidate.isCurrent()) {
					continue;
				}
				control.checkStopped();
				withCurrentMember(stage, candidate, member -> {
					cached.includeIn(failures);
					recordCachedSkip(member, cached);
					return null;
				}, () -> null);
			}
		}
	}

	@Nullable
	private T visitSelectedCandidate(final MailerImpl stage, final SelectedPoolTransport selection,
			@Nullable final FailoverPolicy policy, @Nullable final FailureHistory failures) {
		control.checkStopped();
		if (selection.getSession() == stage.getSession()) {
			return visitCandidate(stage, selection, policy, failures);
		}

		return withCurrentMember(stage, selection, member -> visitCandidate(member, selection, policy, failures), () -> {
			// This member already won selection. Retirement now is a local capacity failure.
			throw new MailerException(MailFailureKind.CAPACITY, "The selected SMTP destination closed before it could accept this send. "
					+ "No email was submitted. Keep participating Mailers open until their sends have finished.", null);
		});
	}

	/** Even reading the owner can invoke application Properties. Protect the registration captured at selection first. */
	@Nullable
	private T withCurrentMember(final MailerImpl stage, final SelectedPoolTransport selection,
			final Function<MailerImpl, T> visit, final Supplier<T> retired) {
		final PoolConnectionObserver registration = selection.getConnectionObserver();
		if (!(registration instanceof DestinationConnectionObserver)) {
			return retired.get();
		}
		final MailSendOperations operations = ((DestinationConnectionObserver) registration).operations();
		final boolean admitted = registration == stage.connectionObserver();
		try (MailSendOperations.Scope scope = admitted ? null : operations.tryOpenScope()) {
			if ((!admitted && scope == null) || !selection.isCurrent()) {
				return retired.get();
			}
			return operations.withinOperation(() -> {
				final MailerImpl member = MailerImpl.selectedOwnerOrNull(selection.getSession());
				if (member == null || member.connectionObserver() != registration) {
					return retired.get();
				}
				return visit.apply(member);
			});
		}
	}

	@Nullable
	private T visitCandidate(final MailerImpl destination, @Nullable final SelectedPoolTransport selection,
			@Nullable final FailoverPolicy policy, @Nullable final FailureHistory failures) {
		try (ConnectionRecovery.ConnectionRecoveryVisit visit = destination.definition().recovery.openVisit(policy);
			 MailSendControl.Registration ignored = control.onStop(visit::close)) {
			if (visit.skipped != null) {
				if (failures != null) {
					visit.skipped.includeIn(failures);
				}
				recordCachedSkip(destination, visit.skipped);
				return null;
			}
			final T candidate = tryConnectionAttempts(destination, selection, policy, destination.connectionObserver().forVisit(visit), failures);
			if (candidate != null) {
				return candidate;
			}
			// Only a policy-permitted acquisition failure can exhaust the attempts.
			final ConnectionFailureIncident notice = visit.checkContinuation(policy, lastFailure, failures);
			if (notice != null) {
				rememberContinuation(destination, notice);
			}
			return null;
		}
	}

	private void rememberContinuation(final MailerImpl destination, final ConnectionFailureIncident incident) {
		continuationNotices.add(() -> destination.connectionObserver().reportFailoverContinuation(incident));
	}

	private void recordCachedSkip(final MailerImpl destination, final ConnectionFailureIncident incident) {
		lastFailure = incident.latest;
		cachedSkips++;
		rememberContinuation(destination, incident);
		if (diagnostics.retainsConnectionHistory()) {
			diagnostics.skippedConnection(destination.definition().name, destination.logicalHost(), destination.logicalPort(),
					"Skipped after an earlier connection failure; the next recheck is not due or is already running.");
		}
	}

	@Nullable
	private T tryConnectionAttempts(final MailerImpl destination, @Nullable final SelectedPoolTransport selection,
			@Nullable final FailoverPolicy policy, final PoolConnectionObserver observer,
			@Nullable final FailureHistory failures) {
		final int maximumConnectionAttempts = policy == null ? 1 : policy.getPrimaryConnectionAttempts();
		for (int attemptNumber = 0; attemptNumber < maximumConnectionAttempts; attemptNumber++) {
			if (attemptNumber > 0) {
				waitBeforeRetry(policy.getPrimaryConnectionRetryDelay());
			}
			control.checkStopped();
			recordFailoverContinuation();
			// Governance and allowance waiting are not connection failures, even if application code throws a similarly named exception.
			final T candidate = destinationPreparation.prepare(destination, selection, routeStages);
			try {
				final T retained = destinationPreparation.retainedConnection();
				if (retained != null && selection != null) {
					// A different borrower may have taken the last place since selection.
					return candidate.tryReplacement(selection, control, observer) ? candidate : retained;
				}
				candidate.acquireConnection(selection, control, observer);
				return candidate;
			} catch (ConnectionSetupFailure failure) {
				verifySafeFailoverContinuation(failure, policy);
				if (failures != null) {
					failures.record(failure);
				}
				lastFailure = failure;
				failedAcquisitions++;
			}
		}
		return null;
	}

	private void leavingDestination() {
		if (attempt != null && failedAcquisitions > 0) {
			attempt.leavingDestination();
		}
	}

	private void recordFailoverContinuation() {
		diagnostics.continuingAfterConnectionFailure();
		// A routing remedy is meaningful only when another destination is actually about to be used, not at exhaustion.
		continuationNotices.forEach(Runnable::run);
		continuationNotices.clear();
	}

	private void verifySafeFailoverContinuation(final ConnectionSetupFailure failure, @Nullable final FailoverPolicy policy) {
		diagnostics.failedConnectionStep(failure.explanation());
		checkStoppedAfterConnectionFailure(failure);
		if (failure.hasUnresolvedCleanup()) {
			throw new MailerException(MailFailureKind.CONNECTION, "The SMTP connection failed, and cleaning it up also failed. Failover has stopped so another "
					+ "connection isn't started while the first one's cleanup is unresolved. Check the cause and its suppressed cleanup failure.", failure);
		}
		if (Thread.currentThread().isInterrupted() || policy == null || !failure.policyAllowsFailureKind(policy)) {
			throw failure;
		}
	}

	private void checkStoppedAfterConnectionFailure(final ConnectionSetupFailure failure) {
		try {
			control.checkStopped();
		} catch (MailSendCancelledException | MailSendTimeoutException stopped) {
			// Preserve setup and suppressed cleanup evidence. A failure that routing can remedy must not freeze the operation's failure state.
			throw control.stoppedFailure(failure);
		}
	}

	private void waitBeforeRetry(final Duration delay) {
		final long nanos = delay.toNanos();
		final long waitStartedAt = System.nanoTime();
		final Thread waitingThread = Thread.currentThread();
		try (MailSendControl.Registration ignored = control.onStop(() -> LockSupport.unpark(waitingThread))) {
			long remainingNanos = nanos;
			while (remainingNanos > 0) {
				control.checkStopped();
				if (waitingThread.isInterrupted()) {
					throw new MailerException(MailFailureKind.CONNECTION, "Interrupted while waiting to retry an SMTP connection; no message was submitted.", null);
				}
				LockSupport.parkNanos(this, Math.min(remainingNanos, control.remainingNanos()));
				remainingNanos = nanos - (System.nanoTime() - waitStartedAt);
			}
		}
	}

	private MailerException connectionRouteExhausted() {
		return new MailerException(MailFailureKind.CONNECTION, "No configured SMTP destination could provide a usable connection. This send had " + failedAcquisitions
				+ " failed connection acquisition(s) and skipped " + cachedSkips + " destination(s) with an earlier failure awaiting recheck. "
				+ "No message was submitted. Check the final cause and the configured failover destinations.",
				lastFailure);
	}

	@FunctionalInterface
	interface DestinationPreparation<T extends RoutedConnectionScope> {
		T prepare(MailerImpl destination, @Nullable SelectedPoolTransport selected, List<MailerImpl> routeStages);

		/** A batch can reconsider the stages leading to its retained connection between emails. */
		@Nullable
		default T retainedConnection() {
			return null;
		}
	}
}
