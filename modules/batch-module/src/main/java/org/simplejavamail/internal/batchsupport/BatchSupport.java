package org.simplejavamail.internal.batchsupport;

import jakarta.mail.Session;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionPoolClustered;
import org.simplejavamail.smtpconnectionpool.SmtpTransportSelection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;
import static java.util.concurrent.CompletableFuture.completedFuture;

/** Reflection bridge from the optional batch module to the core Mailer module. */
@SuppressWarnings("unused") // it is used through reflection
public class BatchSupport implements BatchModule {

	private static final Logger LOGGER = LoggerFactory.getLogger(BatchSupport.class);

	// ModuleLoader retains one reflected module instance, so each loader has one shared transport engine.
	@Nullable private BatchTransportEngine<UUID> batchTransportEngine;
	// Retained as a direct field for diagnostics and compatibility with existing internal tests.
	@Nullable private SmtpConnectionPoolClustered<Object> smtpConnectionPool;
	// Guarded by this instance. A selection carries only the addressed allowance, never the map.
	private final Map<UUID, Map<Session, SendingAllowance>> sendingAllowances = new HashMap<>();

	/** @see BatchModule#validateConnectionPoolConfiguration(ConnectionPoolConfig, ConnectionPoolClusterConfig) */
	@Override
	public void validateConnectionPoolConfiguration(final ConnectionPoolConfig resolvedDefaults,
			@Nullable final ConnectionPoolClusterConfig selectedOverride) {
		PoolSettings.from(resolvedDefaults, selectedOverride);
	}

	/**
	 * @see BatchModule#registerToCluster(OperationalConfig, UUID, Session, SendingAllowance)
	 */
	@Override
	public void registerToCluster(@NotNull final OperationalConfig operationalConfig, @NotNull final UUID clusterKey,
			@NotNull final Session session, @NotNull final SendingAllowance sendingAllowance) {
		registerToCluster(operationalConfig, clusterKey, session, sendingAllowance, PoolConnectionObserver.NONE);
	}

	/** @see BatchModule#registerToCluster(OperationalConfig, UUID, Session, SendingAllowance, PoolConnectionObserver) */
	@Override
	public void registerToCluster(final OperationalConfig operationalConfig, final UUID clusterKey, final Session session,
			final SendingAllowance sendingAllowance, final PoolConnectionObserver observer) {
		registerToCluster(operationalConfig, clusterKey, session, sendingAllowance, observer,
				StandaloneOAuth2TokenSource.capture(session));
	}

	/** @see BatchModule#registerToCluster(OperationalConfig, UUID, Session, SendingAllowance, PoolConnectionObserver, Supplier) */
	@Override
	public void registerToCluster(final OperationalConfig operationalConfig, final UUID clusterKey, final Session session,
			final SendingAllowance sendingAllowance, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider) {
		prepareRegistration(operationalConfig, clusterKey, session, sendingAllowance, observer, oauth2AccessTokenProvider).activate();
	}

	@Override
	public PreparedRegistration prepareRegistration(final OperationalConfig operationalConfig, final UUID clusterKey,
			final Session session, final SendingAllowance allowance, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider) {
		final PoolSettings settings = PoolSettings.from(operationalConfig, clusterKey);
		BatchTransportEngine.rejectDeclaredProviderOwnedPool(session);
		return () -> activateRegistration(clusterKey, session, allowance, settings, observer, oauth2AccessTokenProvider);
	}

	/** Membership and deadline requirements can change after the route has been prepared. */
	private void activateRegistration(final UUID clusterKey, final Session session, final SendingAllowance sendingAllowance,
			final PoolSettings settings, final PoolConnectionObserver observer, @Nullable final Supplier<String> oauth2AccessTokenProvider) {
		var result = registerMember(clusterKey, session, sendingAllowance, settings, observer, oauth2AccessTokenProvider, false);
		if (result == BatchTransportEngine.Registration.CHECK_DEADLINE_SUPPORT) {
			// Provider discovery and closing the test transport can run arbitrary application code.
			MailTransportLifecycleResolver.requireAbortSupport(session);
			result = registerMember(clusterKey, session, sendingAllowance, settings, observer, oauth2AccessTokenProvider, true);
		}
		if (result == BatchTransportEngine.Registration.DIFFERENT_SETTINGS) {
			LOGGER.warn("SMTP Connection pool cluster {} is already configured with pool defaults from the first Mailer instance in that cluster; "
					+ "ignoring later pool settings",
					clusterKey);
		}
	}

	private BatchTransportEngine.Registration registerMember(final UUID clusterKey, final Session session,
			final SendingAllowance allowance, final PoolSettings settings, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider, final boolean verifiedDeadlineSupport) {
		final boolean starting;
		final BatchTransportEngine.Registration result;
		synchronized (this) {
			requireCompatibleAllowance(clusterKey, session, allowance);
			starting = batchTransportEngine == null;
			if (starting) {
				// Every cluster supplies explicit settings. Do not validate unused global size pairs.
				batchTransportEngine = new BatchTransportEngine<>(settings);
				smtpConnectionPool = batchTransportEngine.getSmtpConnectionPool();
			}
			result = requireNonNull(batchTransportEngine).tryRegister(clusterKey, session, settings, observer,
					oauth2AccessTokenProvider, verifiedDeadlineSupport);
			if (result != BatchTransportEngine.Registration.CHECK_DEADLINE_SUPPORT) {
				retainSendingAllowance(clusterKey, session, allowance);
			}
		}
		// Logging may itself register a Session. Publish the engine and its first member before calling out.
		if (starting) {
			LOGGER.warn("Starting SMTP connection pool cluster: JVM won't shutdown until the pool is manually closed with mailer.closeAsync() "
					+ "(for each mailer in the cluster)");
		}
		return result;
	}

	private void requireCompatibleAllowance(final UUID clusterKey, final Session session, final SendingAllowance allowance) {
		final Map<Session, SendingAllowance> cluster = sendingAllowances.get(clusterKey);
		final SendingAllowance existing = cluster == null ? null : cluster.get(session);
		if (existing != null && existing != allowance && (existing.isEnabled() || allowance.isEnabled())) {
			throw new IllegalArgumentException("This Session already has sending limits registered in this connection-pool cluster. "
					+ "Reuse the Mailer, share the same rate-limit group within one factory, or use a separate Session for the other SMTP configuration.");
		}
	}

	private void retainSendingAllowance(final UUID clusterKey, final Session session, final SendingAllowance allowance) {
		sendingAllowances.computeIfAbsent(clusterKey, key -> new IdentityHashMap<>()).putIfAbsent(session, allowance);
	}

	/**
	 * @see BatchModule#acquireTransport(UUID, Session, boolean, MailSendControl)
	 */
	@NotNull
	@Override
	public LifecycleDelegatingTransport acquireTransport(@NotNull final UUID clusterKey, @NotNull final Session session, boolean stickySession,
			@Nullable final MailSendControl control) {
		final BatchTransportEngine<UUID> engine = requireNonNull(batchTransportEngine,
				"Connection pool used before it was initialized. This shouldn't be possible.");
		final var budget = control == null ? null : new PoolBorrowingBudget(engine.borrowingLimitNanos(clusterKey), System::nanoTime);
		final var lease = engine.claim(clusterKey, stickySession ? session : null, control, budget);
		return LifecycleDelegatingTransportImpl.pickup(engine, lease, control, budget);
	}

	/** @see BatchModule#poolMembers(UUID) */
	@Override
	public synchronized Map<Session, PoolConnectionObserver> poolMembers(final UUID clusterKey) {
		return requireNonNull(batchTransportEngine).poolMembers(clusterKey);
	}

	/** @see BatchModule#hasPoolCapacity(UUID, Predicate) */
	@Override
	public boolean hasPoolCapacity(final UUID clusterKey, final Predicate<PoolConnectionObserver> eligible) {
		return requireNonNull(batchTransportEngine).hasCapacity(clusterKey, eligible);
	}

	/** @see BatchModule#observePoolCapacity(UUID, Runnable) */
	@Override
	@Nullable
	public Runnable observePoolCapacity(final UUID clusterKey, final Runnable signal) {
		try {
			return requireNonNull(smtpConnectionPool).onCapacityChange(clusterKey, signal)::close;
		} catch (IllegalStateException retired) {
			// The upstream subscription rejects a missing cluster. A fallback can close after inspection.
			return null;
		}
	}

	/** @see BatchModule#poolEligibilitySignal(UUID) */
	@Override
	public Runnable poolEligibilitySignal(final UUID clusterKey) {
		return requireNonNull(smtpConnectionPool).eligibilitySignal(clusterKey);
	}

	/** @see BatchModule#selectTransportCandidates(UUID, MailSendControl, Predicate, Runnable, long) */
	@Override
	public CandidateSelection selectTransportCandidates(final UUID clusterKey, final MailSendControl control,
			final Predicate<PoolConnectionObserver> eligible, @Nullable final Runnable onCapacityWait, final long spentSelectingNanos) {
		final BatchTransportEngine<UUID> engine = requireNonNull(batchTransportEngine, "Connection pools have not been initialized");
		// 5.1 returns the entire membership even if every pool was excluded. Keep the final predicate
		// answers local to this call. Re-reading eligibility afterwards could mistake recovery for a choice.
		final Set<Session> permitted = Collections.newSetFromMap(new IdentityHashMap<>());
		final List<SmtpTransportSelection> candidates = engine.selectCandidates(clusterKey, control, session -> {
			final boolean allowed = eligible.test(engine.connectionObserverFor(session));
			if (allowed) {
				permitted.add(session);
			} else {
				permitted.remove(session);
			}
			return allowed;
		}, onCapacityWait, spentSelectingNanos);
		final SmtpTransportSelection first = candidates.get(0);
		final boolean choseFirst = permitted.contains(first.getSession());
		final List<SelectedPoolTransport> members = new ArrayList<>(candidates.size());
		synchronized (this) {
			// The chosen registration must still bind. A retired alternative can simply leave the group.
			for (SmtpTransportSelection selection : candidates) {
				if ((choseFirst && selection == first) || selection.isCurrent()) {
					members.add(bindSelection(engine, clusterKey, selection, null));
				}
			}
		}
		return new CandidateSelection(members, choseFirst ? members.get(0) : null);
	}

	/** @see BatchModule#selectAvailableTransport(UUID, MailSendControl, Predicate, Runnable) */
	@Override
	public SelectedPoolTransport selectAvailableTransport(final UUID clusterKey, final MailSendControl control,
			final Predicate<PoolConnectionObserver> eligible, @Nullable final Runnable onCapacityWait) {
		final BatchTransportEngine<UUID> engine = requireNonNull(batchTransportEngine, "Connection pools have not been initialized");
		final SmtpTransportSelection selected = engine.select(clusterKey, null, control, eligible, onCapacityWait);
		return bindSelection(engine, clusterKey, selected, null);
	}

	@Override
	@Nullable
	public SelectedPoolTransport trySelectAvailableTransport(final UUID clusterKey, final MailSendControl control,
			final Predicate<PoolConnectionObserver> eligible, final long spentSelectingNanos) {
		final BatchTransportEngine<UUID> engine = requireNonNull(batchTransportEngine);
		final SmtpTransportSelection selected = engine.trySelect(clusterKey, control, eligible, spentSelectingNanos);
		return selected == null ? null : bindSelection(engine, clusterKey, selected, null);
	}

	/** @see BatchModule#selectTransport(UUID, Session, boolean, MailSendControl) */
	@NotNull
	@Override
	public SelectedPoolTransport selectTransport(@NotNull final UUID clusterKey, @NotNull final Session session, final boolean stickySession,
			@Nullable final MailSendControl control) {
		final BatchTransportEngine<UUID> engine = requireNonNull(batchTransportEngine,
				"Connection pool used before it was initialized. This shouldn't be possible.");
		final SendingAllowance addressed = stickySession ? sendingAllowanceFor(clusterKey, session) : null;
		final SmtpTransportSelection selected = engine.select(clusterKey, stickySession ? session : null, control, null);
		return bindSelection(engine, clusterKey, selected, addressed);
	}

	@Nullable
	private synchronized SendingAllowance sendingAllowanceFor(final UUID clusterKey, final Session session) {
		final Map<Session, SendingAllowance> registered = sendingAllowances.get(clusterKey);
		return registered == null ? null : registered.get(session);
	}

	/** A member can join while selection waits. Bind its allowance under the same lock as registration and retirement. */
	private synchronized SelectedTransport bindSelection(final BatchTransportEngine<UUID> engine, final UUID clusterKey,
			final SmtpTransportSelection selected, @Nullable final SendingAllowance addressed) {
		final Map<Session, SendingAllowance> cluster = sendingAllowances.get(clusterKey);
		final SendingAllowance allowance = cluster == null ? null : cluster.get(selected.getSession());
		if (!selected.isCurrent() || allowance == null || (addressed != null && addressed != allowance)) {
			throw new BatchTransportException(MailFailureKind.CAPACITY,
					"The selected SMTP destination closed or was replaced before the Mailer could use its pool. "
					+ "No email was submitted. Keep participating Mailers open until their sends have finished.", null);
		}
		return new SelectedTransport(engine, clusterKey, selected, allowance);
	}

	/**
	 * @see BatchModule#shutdownConnectionPools(Session)
	 */
	@NotNull
	@Override
	public Future<Void> shutdownConnectionPools(@NotNull Session session) {
		final Future<Void> shutdown;
		final List<SendingAllowance> retired = new ArrayList<>();
		synchronized (this) {
			if (batchTransportEngine == null) {
				LOGGER.warn("user requested connection pool shutdown, but there is no connection pool to shut down (yet)");
				return completedFuture(null);
			}
			shutdown = batchTransportEngine.shutdownPool(session);
			removeSendingAllowances(session, retired);
		}
		// A younger sender can be waiting on an opening published just before retirement.
		retired.forEach(SendingAllowance::wakeWaiters);
		return shutdown;
	}

	private void removeSendingAllowances(final Session session, final List<SendingAllowance> retired) {
		final Iterator<Map.Entry<UUID, Map<Session, SendingAllowance>>> clusters = sendingAllowances.entrySet().iterator();
		while (clusters.hasNext()) {
			final Map<Session, SendingAllowance> members = clusters.next().getValue();
			final SendingAllowance removed = members.remove(session);
			if (removed != null) {
				retired.add(removed);
			}
			if (members.isEmpty()) {
				clusters.remove();
			}
		}
	}

	private static final class SelectedTransport implements SelectedPoolTransport {
		private final BatchTransportEngine<UUID> engine;
		private final UUID clusterKey;
		private final SmtpTransportSelection selection;
		private final SendingAllowance sendingAllowance;
		private final long borrowingLimitNanos;
		private final PoolConnectionObserver observer;

		private SelectedTransport(final BatchTransportEngine<UUID> engine, final UUID clusterKey, final SmtpTransportSelection selection,
				final SendingAllowance sendingAllowance) {
			this.engine = engine;
			this.clusterKey = clusterKey;
			this.selection = selection;
			this.sendingAllowance = sendingAllowance;
			this.observer = engine.connectionObserverFor(selection.getSession());
			this.borrowingLimitNanos = engine.borrowingLimitNanos(clusterKey);
		}

		/** @see SelectedPoolTransport#getConnectionObserver() */
		@Override
		@NotNull
		public PoolConnectionObserver getConnectionObserver() {
			return observer;
		}

		/** @see SelectedPoolTransport#getSendingAllowance() */
		@NotNull
		@Override
		public SendingAllowance getSendingAllowance() {
			return sendingAllowance;
		}

		/** @see SelectedPoolTransport#getSession() */
		@NotNull
		@Override
		public Session getSession() {
			return selection.getSession();
		}

		/** @see SelectedPoolTransport#isCurrent() */
		@Override
		public boolean isCurrent() {
			return selection.isCurrent();
		}

		@Override
		public boolean hasCapacity() {
			return selection.hasCapacity();
		}

		@Override
		@NotNull
		public BorrowingBudget startBorrowing(final LongSupplier clock) {
			return new PoolBorrowingBudget(borrowingLimitNanos, clock);
		}

		/** @see SelectedPoolTransport#acquireTransport(MailSendControl) */
		@NotNull
		@Override
		public LifecycleDelegatingTransport acquireTransport(@Nullable final MailSendControl control) {
			final BorrowingBudget budget = control == null ? null : startBorrowing(System::nanoTime);
			final var lease = engine.claimSelected(clusterKey, selection, control, null, budget);
			return LifecycleDelegatingTransportImpl.pickup(engine, lease, control, budget);
		}

		/** @see SelectedPoolTransport#acquireTransport(MailSendControl, PoolConnectionObserver, BorrowingBudget) */
		@Override
		@NotNull
		public LifecycleDelegatingTransport acquireTransport(@Nullable final MailSendControl control, @NotNull final PoolConnectionObserver observer,
				final BorrowingBudget budget) {
			final var lease = engine.claimSelected(clusterKey, selection, control, observer, budget);
			return LifecycleDelegatingTransportImpl.pickup(engine, lease, control, budget);
		}

		@Override
		@Nullable
		public LifecycleDelegatingTransport tryAcquireTransport(final MailSendControl control,
				final PoolConnectionObserver observer, final BorrowingBudget budget) {
			final var lease = engine.tryClaimSelected(clusterKey, selection, control, observer, budget);
			return lease == null ? null : LifecycleDelegatingTransportImpl.pickup(engine, lease, control, budget);
		}

		@Override
		public void awaitCapacity(final MailSendControl control, final BorrowingBudget budget, final Runnable beforeWait) {
			engine.awaitCapacity(selection, control, budget, beforeWait);
		}

		@Override
		public RuntimeException retainSubmissionReceipt(final RuntimeException failure, final MailSubmissionReceipt receipt) {
			return failure instanceof BatchTransportException && ((BatchTransportException) failure).getSubmissionReceipt().isEmpty()
					? new BatchFailureWithReceipt((BatchTransportException) failure, receipt) : failure;
		}
	}

	/** Keeps the supported batch failure type while its optional producer owns receipt-aware construction. */
	private static final class BatchFailureWithReceipt extends BatchTransportException {
		private static final long serialVersionUID = 1L;

		private BatchFailureWithReceipt(final BatchTransportException failure, final MailSubmissionReceipt receipt) {
			super(failure, receipt);
		}
	}
}
