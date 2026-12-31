package org.simplejavamail.internal.batchsupport;

import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.bbottema.clusteredobjectpool.core.api.ResourceKey.ResourceClusterAndPoolKey;
import org.bbottema.clusteredobjectpool.util.CompositeFuturesAsFutureTask;
import org.bbottema.genericobjectpool.ClaimControl;
import org.bbottema.genericobjectpool.ClaimOptions;
import org.bbottema.genericobjectpool.AllocationContext;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.batch.BatchTransportOperation;
import org.simplejavamail.batch.BatchTransportPoolConfiguration;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.internal.batchsupport.PoolLeaseScope;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport.BorrowingBudget;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionSetupException;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionException;
import org.simplejavamail.smtpconnectionpool.SmtpConnectionPoolClustered;
import org.simplejavamail.smtpconnectionpool.SmtpTransportLease;
import org.simplejavamail.smtpconnectionpool.SmtpTransportSelection;
import org.simplejavamail.smtpconnectionpool.TransportConnectionObserver;

import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static java.util.Objects.requireNonNull;

/** Shared transport-lease engine for the public facade and the reflection-loaded Mailer adapter. */
public final class BatchTransportEngine<K> {
	private static final String SMTP_POOL_PROTOCOL = "smtppool";

	private final Object lifecycleMonitor = new Object();
	// The upstream allocator owns one callback for this engine; Session identifies the selected Mailer configuration to notify.
	private final Map<Session, PoolConnectionObserver> connectionObserverBySession = new ConcurrentHashMap<>();
	/** In-flight claims only; background and unrelated claims keep their independent Session observer. */
	private final Map<Object, PoolConnectionObserver> connectionObserverByClaim = new ConcurrentHashMap<>();
	private final SmtpConnectionPoolClustered<Object> smtpConnectionPool;
	private final Map<K, Cluster> clusterSettings = new HashMap<>();
	private final boolean standalone;

	// Resolve an application key once under our own monitor. The standalone pool receives an
	// identity token, so it never calls the key while holding a second registry lock. The
	// shared Mailer bridge already has UUIDs that its capacity subscriptions address directly.
	private static final class Cluster {
		private final Object poolKey;
		private final PoolSettings settings;
		private Map<Session, PoolConnectionObserver> members = Collections.emptyMap();
		private boolean requiresDeadlineSupport;

		private Cluster(final Object poolKey, final PoolSettings settings) {
			this.poolKey = poolKey;
			this.settings = settings;
		}
	}

	private final Set<SmtpTransportLease> activeLeases = Collections.newSetFromMap(new ConcurrentHashMap<SmtpTransportLease, Boolean>());
	private boolean claimsOpen = true;
	private boolean shutdownStarted;

	BatchTransportEngine(final PoolSettings defaultSettings) {
		this(defaultSettings, false);
	}

	private BatchTransportEngine(final PoolSettings defaultSettings, final boolean standalone) {
		this.standalone = standalone;
		// Allocator ownership is engine-wide upstream; dispatch observations by the selected registration's Session.
		smtpConnectionPool = new SmtpConnectionPoolClustered<>(requireNonNull(defaultSettings, "defaultSettings").<Object>toSmtpClusterConfig()
				.withTransportConnectionObserver(createTransportConnectionObserver()));
	}

	public BatchTransportEngine(final BatchTransportPoolConfiguration defaultConfiguration) {
		this(PoolSettings.from(requireNonNull(defaultConfiguration, "defaultConfiguration")), true);
	}

	public boolean register(final K clusterKey, final Session session,
			final BatchTransportPoolConfiguration configuration) {
		final var registration = prepareRegistration(clusterKey, session, configuration);
		return register(registration.clusterKey, registration.session, registration.settings, PoolConnectionObserver.NONE,
				registration.tokenSource);
	}

	/** @hidden */
	@ApiStatus.Internal
	public PreparedRegistration<K> prepareRegistration(final K clusterKey, final Session session,
			final BatchTransportPoolConfiguration configuration) {
		requireIndependentChange();
		rejectProviderOwnedPool(requireNonNull(session, "session"));
		return new PreparedRegistration<>(requireNonNull(clusterKey, "clusterKey"), session,
				PoolSettings.from(requireNonNull(configuration, "configuration")), StandaloneOAuth2TokenSource.capture(session));
	}

	/**
	 * Publish an inspected Session after the standalone facade has rechecked admission.
	 * @hidden
	 */
	@ApiStatus.Internal
	public void registerPrepared(final PreparedRegistration<K> registration) {
		registerPrepared(registration, () -> { });
	}

	/**
	 * Recheck admission after acquiring the registry monitor. A claim holding that monitor
	 * can call shutdown, so the facade must not hold its own monitor while waiting for it.
	 * @hidden
	 */
	@ApiStatus.Internal
	public void registerPrepared(final PreparedRegistration<K> registration, final Runnable checkAdmission) {
		final var result = tryRegister(registration.clusterKey, registration.session, registration.settings,
				PoolConnectionObserver.NONE, registration.tokenSource, false, checkAdmission);
		if (result == Registration.CHECK_DEADLINE_SUPPORT) {
			throw new IllegalStateException("Prepared standalone registration requires an engine without deadline-controlled claims");
		}
	}

	/** @hidden */
	@ApiStatus.Internal
	public static final class PreparedRegistration<K> {
		private final K clusterKey;
		private final Session session;
		private final PoolSettings settings;
		@Nullable private final Supplier<String> tokenSource;

		private PreparedRegistration(final K clusterKey, final Session session, final PoolSettings settings,
				@Nullable final Supplier<String> tokenSource) {
			this.clusterKey = clusterKey;
			this.session = session;
			this.settings = settings;
			this.tokenSource = tokenSource;
		}
	}

	/** @return true when an earlier registration fixed different settings for this cluster */
	boolean register(final K clusterKey, final Session session, final PoolSettings settings) {
		return register(clusterKey, session, settings, PoolConnectionObserver.NONE);
	}

	boolean register(final K clusterKey, final Session session, final PoolSettings settings, final PoolConnectionObserver observer) {
		rejectDeclaredProviderOwnedPool(session);
		return register(clusterKey, session, settings, observer, StandaloneOAuth2TokenSource.capture(session));
	}

	private boolean register(final K clusterKey, final Session session, final PoolSettings settings, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider) {
		Registration result = tryRegister(clusterKey, session, settings, observer, oauth2AccessTokenProvider, false);
		if (result == Registration.CHECK_DEADLINE_SUPPORT) {
			MailTransportLifecycleResolver.requireAbortSupport(session);
			result = tryRegister(clusterKey, session, settings, observer, oauth2AccessTokenProvider, true);
		}
		return result == Registration.DIFFERENT_SETTINGS;
	}

	enum Registration { REGISTERED, DIFFERENT_SETTINGS, CHECK_DEADLINE_SUPPORT }

	/** Check the provider outside both registry locks. Only a fully validated member may become selectable. */
	Registration tryRegister(final K clusterKey, final Session session, final PoolSettings settings, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider, final boolean verifiedDeadlineSupport) {
		return tryRegister(clusterKey, session, settings, observer, oauth2AccessTokenProvider, verifiedDeadlineSupport, () -> { });
	}

	private Registration tryRegister(final K clusterKey, final Session session, final PoolSettings settings, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider, final boolean verifiedDeadlineSupport, final Runnable checkAdmission) {
		requireNonNull(clusterKey, "clusterKey");
		requireNonNull(settings, "settings");
		requireNonNull(observer, "observer");
		requireIndependentChange();
		// Publication may invoke a cluster key or the registering thread's class loader. Both can call
		// close while holding locks needed by shutdown. Disconnected provider inspection stays outside.
		try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
			synchronized (lifecycleMonitor) {
				checkAdmission.run();
				ensureClaimsOpen("register a Session");
				final Cluster current = clusterSettings.get(clusterKey);
				if (!verifiedDeadlineSupport && current != null && current.requiresDeadlineSupport) {
					return Registration.CHECK_DEADLINE_SUPPORT;
				}
				return publishMember(clusterKey, session, settings, observer, oauth2AccessTokenProvider, current);
			}
		}
	}

	/**
	 * Reject a nested registration or claim before it can inspect a provider or change a selection.
	 * @hidden
	 */
	@ApiStatus.Internal
	public void requireIndependentChange() {
		if (Thread.holdsLock(lifecycleMonitor)) {
			throw new IllegalStateException("A cluster key cannot change membership or claim a connection while the pool is comparing it.");
		}
	}

	private Registration publishMember(final K clusterKey, final Session session, final PoolSettings settings,
			final PoolConnectionObserver observer, @Nullable final Supplier<String> oauth2AccessTokenProvider,
			@Nullable final Cluster current) {
		final Cluster cluster = current == null ? new Cluster(standalone ? new Object() : clusterKey, settings) : current;
		addMember(clusterKey, cluster, current == null, session, observer, oauth2AccessTokenProvider);
		return cluster.settings.equals(settings) ? Registration.REGISTERED : Registration.DIFFERENT_SETTINGS;
	}

	private void addMember(final K clusterKey, final Cluster cluster, final boolean first, final Session session,
			final PoolConnectionObserver observer, @Nullable final Supplier<String> oauth2AccessTokenProvider) {
		// A throwing comparison after physical registration would leave an unaddressable pool.
		if (first) { clusterSettings.put(clusterKey, cluster); }
		try {
			if (first) {
				smtpConnectionPool.registerResourceCluster(cluster.poolKey, cluster.settings.<Object>toSmtpClusterConfig().getConfigBuilder().build());
			}
			registerPool(cluster, session, observer, oauth2AccessTokenProvider);
		} catch (RuntimeException | Error failure) {
			if (first) { rollbackEmptyCluster(cluster, failure); }
			throw failure;
		}
	}

	private void rollbackEmptyCluster(final Cluster cluster, final Throwable failure) {
		try {
			if (!smtpConnectionPool.isClusterRegistered(cluster.poolKey) || smtpConnectionPool.removeEmptyCluster(cluster.poolKey)) {
				// Remove by identity. The key itself may have caused the failure.
				clusterSettings.values().remove(cluster);
			}
		} catch (RuntimeException | Error cleanup) {
			if (failure != cleanup) { failure.addSuppressed(cleanup); }
		}
	}

	private void registerPool(final Cluster cluster, final Session session, final PoolConnectionObserver observer,
			@Nullable final Supplier<String> oauth2AccessTokenProvider) {
		final ResourceClusterAndPoolKey<Object, Session> key = new ResourceClusterAndPoolKey<>(cluster.poolKey, session);
		final PoolConnectionObserver existing = connectionObserverBySession.putIfAbsent(session, observer);
		try {
			// A timed claim validates the exact snapshot it started with. Even re-registering
			// the same Session must replace that snapshot.
			final var members = new IdentityHashMap<>(cluster.members);
			members.put(session, existing == null ? observer : existing);
			if (!smtpConnectionPool.isPoolRegistered(key)) {
				smtpConnectionPool.registerResourcePool(key, oauth2AccessTokenProvider);
			}
			cluster.members = members;
		} catch (RuntimeException | Error failure) {
			if (existing == null) { connectionObserverBySession.remove(session, observer); }
			throw failure;
		}
	}

	public <T, E extends Exception> T execute(final K clusterKey, final Session stickySession,
			final BatchTransportOperation<T, E> operation) throws E {
		final SmtpTransportLease lease = claim(clusterKey, stickySession);
		// Standalone operations own handback here. Mailer sends have their own execution scope.
		PoolLeaseScope.acquired();
		try {
			return executeOnLease(lease, operation);
		} finally {
			PoolLeaseScope.returned();
		}
	}

	private <T, E extends Exception> T executeOnLease(final SmtpTransportLease lease,
			final BatchTransportOperation<T, E> operation) throws E {
		Throwable operationFailure = null;
		boolean completedNormally = false;
		try {
			final T result = operation.execute(lease.getSession(), lease.getTransport());
			completedNormally = true;
			return result;
		} catch (RuntimeException | Error failure) {
			operationFailure = failure;
			throw failure;
		} catch (Exception failure) {
			operationFailure = failure;
			@SuppressWarnings("unchecked") final E typedFailure = (E) failure;
			throw typedFailure;
		} finally {
			if (completedNormally) {
				release(lease);
			} else {
				try {
					invalidate(lease);
				} catch (RuntimeException cleanupFailure) {
					if (operationFailure != null) {
						operationFailure.addSuppressed(cleanupFailure);
					} else {
						throw cleanupFailure;
					}
				}
			}
		}
	}

	SmtpTransportLease claim(final K clusterKey, final Session stickySession) {
		// The standalone batch executor keeps its original, untimed upstream claim.
		return claimRegistered(clusterKey, stickySession, null, null, null, null);
	}

	SmtpTransportLease claim(final K clusterKey, final Session stickySession, @Nullable final MailSendControl control,
			@Nullable final BorrowingBudget budget) {
		return claimRegistered(clusterKey, stickySession, control, null, null, budget);
	}

	SmtpTransportLease claimSelected(final K clusterKey, final SmtpTransportSelection selected, @Nullable final MailSendControl control,
			@Nullable final PoolConnectionObserver observer, @Nullable final BorrowingBudget budget) {
		return claimRegistered(clusterKey, selected.getSession(), control, selected, observer, budget);
	}

	/** The pool pins the destination so its sending limits can be applied before borrowing a transport. */
	SmtpTransportSelection select(final K clusterKey, @Nullable final Session stickySession, @Nullable final MailSendControl control,
			@Nullable final Runnable onCapacityWait) {
		return select(clusterKey, stickySession, control, observer -> true, onCapacityWait);
	}

	SmtpTransportSelection select(final K clusterKey, @Nullable final Session stickySession, @Nullable final MailSendControl control,
			final Predicate<PoolConnectionObserver> eligible, @Nullable final Runnable onCapacityWait) {
		final Cluster cluster = validateClaim(clusterKey, stickySession, control, null);
		final ClaimControl claimControl = new ClaimControl();
		try (MailSendControl.Registration ignored = control == null ? null : control.onStop(claimControl::requestCancellation)) {
			final ClaimOptions options = selectionOptions(cluster.settings.getClaimTimeoutMillis(), control, claimControl, onCapacityWait, 0);
			return stickySession == null ? smtpConnectionPool.selectTransportFromCluster(cluster.poolKey, options, eligibilityOf(eligible))
					: smtpConnectionPool.selectTransport(new ResourceClusterAndPoolKey<>(cluster.poolKey, stickySession), options);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while selecting an SMTP destination; no connection was borrowed", interrupted);
		} catch (RuntimeException failure) {
			final RuntimeException mapped = new BatchTransportException(MailFailureKind.CAPACITY, "Unable to select an SMTP destination; no connection was borrowed", failure);
			throw control == null ? mapped : control.translateFailure(mapped);
		}
	}

	/** A batch already has a usable lease. Do not join the ordinary selection wait while holding it. */
	@Nullable
	SmtpTransportSelection trySelect(final K clusterKey, final MailSendControl control,
			final Predicate<PoolConnectionObserver> eligible, final long spentSelectingNanos) {
		final Cluster cluster = validateClaim(clusterKey, null, control, null);
		final ClaimControl cancellation = new ClaimControl();
		try (var ignored = control.onStop(cancellation::requestCancellation)) {
			final ClaimOptions options = claimOptions(cluster.settings.getClaimTimeoutMillis(), control, cancellation, spentSelectingNanos);
			return smtpConnectionPool.trySelectTransportFromCluster(cluster.poolKey, options, eligibilityOf(eligible)).orElse(null);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while checking for another SMTP destination", interrupted);
		} catch (MailException blocked) {
			throw blocked;
		} catch (TimeoutException | RuntimeException failure) {
			throw control.translateFailure(new BatchTransportException(MailFailureKind.CAPACITY, "Could not check the preferred SMTP pool", failure));
		}
	}

	List<SmtpTransportSelection> selectCandidates(final K clusterKey, final MailSendControl control,
			final Predicate<Session> eligible, @Nullable final Runnable onCapacityWait, final long spentSelectingNanos) {
		final Cluster cluster = validateClaim(clusterKey, null, control, null);
		final ClaimControl claimControl = new ClaimControl();
		try (MailSendControl.Registration ignored = control.onStop(claimControl::requestCancellation)) {
			final ClaimOptions options = selectionOptions(cluster.settings.getClaimTimeoutMillis(), control, claimControl, onCapacityWait, spentSelectingNanos);
			return smtpConnectionPool.selectTransportCandidates(cluster.poolKey, options, eligible);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while selecting SMTP destinations; no connection was borrowed", interrupted);
		} catch (MailException blocked) {
			// A cached failure can prohibit further routing even if a different member has room.
			throw blocked;
		} catch (RuntimeException failure) {
			final RuntimeException mapped = new BatchTransportException(MailFailureKind.CAPACITY, "Unable to select an SMTP pool with room", failure);
			throw control.translateFailure(mapped);
		}
	}

	/** Membership changes replace this map, so callers can inspect a stable snapshot outside the monitor. */
	Map<Session, PoolConnectionObserver> poolMembers(final K clusterKey) {
		synchronized (lifecycleMonitor) {
			final Cluster current = clusterSettings.get(clusterKey);
			return current == null ? Collections.emptyMap() : Collections.unmodifiableMap(current.members);
		}
	}

	boolean hasCapacity(final K clusterKey, final Predicate<PoolConnectionObserver> eligible) {
		if (!standalone) { return smtpConnectionPool.hasCapacity(clusterKey, eligibilityOf(eligible)); }
		final Cluster cluster;
		synchronized (lifecycleMonitor) { cluster = clusterSettings.get(clusterKey); }
		return cluster != null && smtpConnectionPool.hasCapacity(cluster.poolKey, eligibilityOf(eligible));
	}

	/** Re-read the live registration on every turn, including members that joined while selection waited. */
	private Predicate<Session> eligibilityOf(final Predicate<PoolConnectionObserver> eligible) {
		return session -> eligible.test(connectionObserverFor(session));
	}

	private TransportConnectionObserver createTransportConnectionObserver() {
		return new TransportConnectionObserver() {
			@Override
			public boolean isBackgroundConnectionAllowed(final Session session) {
				return connectionObserverFor(session).isBackgroundConnectionAllowed();
			}

			@Override
			public Attempt connectionStarting(final Session session, final Transport transport, @Nullable final AllocationContext context) {
				final PoolConnectionObserver observer = context == null ? connectionObserverFor(session)
						: connectionObserverByClaim.getOrDefault(context.getClaimIdentity(), connectionObserverFor(session));
				return forwardConnectionAttempt(observer.connectionStarting(transport));
			}
		};
	}

	PoolConnectionObserver connectionObserverFor(final Session session) {
		return connectionObserverBySession.getOrDefault(session, PoolConnectionObserver.NONE);
	}

	private static TransportConnectionObserver.Attempt forwardConnectionAttempt(final PoolConnectionObserver.Attempt observedAttempt) {
		return new TransportConnectionObserver.Attempt() {
			@Override
			public void connected() {
				observedAttempt.connected();
			}

			@Override
			public void failed(final Throwable failure) {
				observedAttempt.failed(failure);
			}

			@Override
			public void abandoned() {
				observedAttempt.abandoned();
			}
		};
	}

	private Cluster validateClaim(final K clusterKey, final Session stickySession, @Nullable final MailSendControl control,
			@Nullable final BorrowingBudget budget) {
		requireNonNull(clusterKey, "clusterKey");
		requireIndependentChange();
		Map<Session, PoolConnectionObserver> checked = null;
		while (true) {
			checkBorrowingTime(control, budget);
			try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
				synchronized (lifecycleMonitor) {
					final Cluster current = requireMembers(clusterKey, stickySession);
					if (control == null || !control.isDeadlineEnabled()) { return current; }
					if (current.members == checked) {
						current.requiresDeadlineSupport = true;
						return current;
					}
					checked = current.members;
				}
			}
			// A provider may block or even register another member during discovery.
			for (final var member : checked.entrySet()) {
				checkBorrowingTime(control, budget);
				member.getValue().checkDeadlineSupport(() -> MailTransportLifecycleResolver.requireAbortSupport(member.getKey()));
			}
		}
	}

	private static void checkBorrowingTime(@Nullable final MailSendControl control, @Nullable final BorrowingBudget budget) {
		if (control != null) {
			control.checkStopped();
		}
		if (budget != null) {
			budget.claimNanos();
		}
	}

	private Cluster requireMembers(final K clusterKey, @Nullable final Session stickySession) {
		ensureClaimsOpen("claim a transport");
		final var cluster = clusterSettings.get(clusterKey);
		if (cluster == null || cluster.members.isEmpty()) {
			throw new BatchTransportException(MailFailureKind.CONFIGURATION, "No Sessions are registered for the requested cluster", null);
		}
		if (stickySession != null && !cluster.members.containsKey(stickySession)) {
			throw new BatchTransportException(MailFailureKind.CONFIGURATION, "The requested Session is not registered for the requested cluster", null);
		}
		return cluster;
	}

	/** All members use the settings fixed when this cluster was registered. No provider lookup is needed. */
	long borrowingLimitNanos(final K clusterKey) {
		synchronized (lifecycleMonitor) {
			return TimeUnit.MILLISECONDS.toNanos(requireMembers(clusterKey, null).settings.getClaimTimeoutMillis());
		}
	}

	/** A positive request has one borrowing budget across all misses. A zero-wait request has already had its chance. */
	void awaitCapacity(final SmtpTransportSelection selected, final MailSendControl control,
			final BorrowingBudget budget, final Runnable beforeWait) {
		control.checkStopped();
		final ClaimControl cancellation = new ClaimControl();
		try (var ignored = control.onStop(cancellation::requestCancellation)) {
			// A wait on a pinned registration cannot open a transport. Leave provider
			// checks to the actual claim and use the original cluster's remaining time.
			final long remainingNanos = budget.remainingNanos();
			if (remainingNanos <= 0) {
				throw new TimeoutException("No time remains to wait for a connection in the selected SMTP pool.");
			}
			final ClaimOptions options = ClaimOptions.withTimeout(Math.min(remainingNanos, control.remainingNanos()), TimeUnit.NANOSECONDS)
					.withClaimControl(cancellation).onCapacityWait(beforeWait);
			if (!selected.awaitCapacity(options)) {
				throw new TimeoutException("No place became available within the configured pool wait.");
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while waiting for SMTP pool capacity", interrupted);
		} catch (TimeoutException | RuntimeException failure) {
			throw control.translateFailure(new BatchTransportException(MailFailureKind.CAPACITY, "Unable to wait for the selected SMTP pool", failure));
		}
	}

	@Nullable
	SmtpTransportLease tryClaimSelected(final K clusterKey, final SmtpTransportSelection selected,
			final MailSendControl control, final PoolConnectionObserver observer, final BorrowingBudget budget) {
		validateClaim(clusterKey, selected.getSession(), control, budget);
		final ClaimControl cancellation = new ClaimControl();
		final SmtpTransportLease lease;
		try (var ignored = control.onStop(cancellation::requestCancellation);
			 PoolCallbackScope physical = PoolCallbackScope.enter()) {
			final ClaimOptions options = claimOptions(budget.claimNanos(), control, cancellation);
			lease = claimWithObserver(selected, options.start(), observer, false);
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while borrowing an SMTP transport", interrupted);
		} catch (RuntimeException failure) {
			throwIfRecordedConnectionSetupFailed(failure);
			throw control.translateFailure(new BatchTransportException(MailFailureKind.CAPACITY, "Unable to claim an SMTP transport", failure));
		}
		return lease == null ? null : trackLease(lease, control, budget);
	}

	private SmtpTransportLease claimRegistered(final K clusterKey, final Session stickySession, @Nullable final MailSendControl control,
			@Nullable final SmtpTransportSelection selected, @Nullable final PoolConnectionObserver observer,
			@Nullable final BorrowingBudget budget) {
		final Cluster cluster = validateClaim(clusterKey, stickySession, control, budget);
		final SmtpTransportLease lease;
		final ClaimControl claimControl = new ClaimControl();
		try (MailSendControl.Registration ignored = control == null ? null : control.onStop(claimControl::requestCancellation)) {
			final ClaimOptions options = budget == null ? null : claimOptions(budget.claimNanos(), control, claimControl);
			// Foreground preparation holds the same allocator lock used to return a healthy lease.
			try (PoolCallbackScope physical = PoolCallbackScope.enter()) {
				lease = observer == null ? acquireLease(cluster.poolKey, stickySession, selected, options)
						: requireNonNull(claimWithObserver(selected, options.start(), observer, true));
			}
		} catch (InterruptedException interrupted) {
			Thread.currentThread().interrupt();
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Interrupted while waiting for an SMTP transport", interrupted);
		} catch (RuntimeException failure) {
			if (control != null && selected != null) {
				throwIfRecordedConnectionSetupFailed(failure);
			}
			final RuntimeException mapped = new BatchTransportException(MailFailureKind.CAPACITY, "Unable to claim an SMTP transport", failure);
			throw control == null ? mapped : control.translateFailure(mapped);
		}

		return trackLease(lease, control, budget);
	}

	private SmtpTransportLease trackLease(final SmtpTransportLease lease, @Nullable final MailSendControl control,
			@Nullable final BorrowingBudget budget) {
		final boolean tracked;
		synchronized (lifecycleMonitor) {
			tracked = claimsOpen;
			if (tracked) {
				activeLeases.add(lease);
			}
		}
		// Even a late return from upstream is ours to settle. Never run stop actions or disposal under the registry lock.
		try {
			if (!tracked) {
				throw new BatchTransportException(MailFailureKind.CAPACITY, "The batch transport executor is shutting down", null);
			}
			checkBorrowingTime(control, budget);
			return lease;
		} catch (RuntimeException | Error failure) {
			LifecycleDelegatingTransportImpl.returnBeforePickup(this, lease, tracked, failure);
			throw failure;
		}
	}

	@Nullable
	private SmtpTransportLease claimWithObserver(final SmtpTransportSelection selected, final AllocationContext context,
			final PoolConnectionObserver observer, final boolean waitForCapacity) throws InterruptedException {
		connectionObserverByClaim.put(context.getClaimIdentity(), observer);
		try {
			return waitForCapacity ? selected.claimTransportWithContext(context) : selected.tryClaimTransportWithContext(context).orElse(null);
		} catch (TimeoutException expired) {
			throw new BatchTransportException(MailFailureKind.CAPACITY, "Time ran out while acquiring the selected SMTP transport", expired);
		} finally {
			// Claim settlement includes disposal/allocator callback retirement, even when cancellation wins handoff.
			connectionObserverByClaim.remove(context.getClaimIdentity());
		}
	}

	private static void throwIfRecordedConnectionSetupFailed(final RuntimeException failure) {
		// A capacity wait has no setup evidence and must remain an ordinary pool failure, not trigger another destination.
		final Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
			if (cause instanceof SmtpConnectionException) {
				throw new PoolConnectionSetupException(cause);
			}
		}
	}

	private SmtpTransportLease acquireLease(final Object clusterKey, @Nullable final Session stickySession,
			@Nullable final SmtpTransportSelection selected, @Nullable final ClaimOptions options) throws InterruptedException {
		if (selected != null) {
			return options == null ? selected.claimTransport() : selected.claimTransport(options);
		}
		if (stickySession != null) {
			final ResourceClusterAndPoolKey<Object, Session> key = new ResourceClusterAndPoolKey<>(clusterKey, stickySession);
			return options == null ? smtpConnectionPool.claimTransport(key) : smtpConnectionPool.claimTransport(key, options);
		}
		return options == null ? smtpConnectionPool.claimTransportFromCluster(clusterKey) : smtpConnectionPool.claimTransportFromCluster(clusterKey, options);
	}

	private static ClaimOptions selectionOptions(final int claimTimeoutMillis, @Nullable final MailSendControl control,
			final ClaimControl cancellation, @Nullable final Runnable onCapacityWait, final long spentSelectingNanos) {
		final ClaimOptions options = claimOptions(claimTimeoutMillis, control, cancellation, spentSelectingNanos);
		return onCapacityWait == null ? options : options.onCapacityWait(onCapacityWait);
	}

	private static ClaimOptions claimOptions(final int claimTimeoutMillis, @Nullable final MailSendControl control,
			final ClaimControl claimControl, final long spentNanos) {
		// The cluster applies zero as "do not wait for room". A zero total budget would also prevent an idle claim.
		final long poolBudget = claimTimeoutMillis == 0 ? Long.MAX_VALUE
				: Math.max(0, TimeUnit.MILLISECONDS.toNanos(claimTimeoutMillis) - spentNanos);
		return claimOptions(poolBudget, control, claimControl);
	}

	private static ClaimOptions claimOptions(final long poolBudget, @Nullable final MailSendControl control, final ClaimControl claimControl) {
		if (control == null) {
			return ClaimOptions.withTimeout(poolBudget, TimeUnit.NANOSECONDS);
		}
		control.checkStopped();
		return ClaimOptions.withTimeout(Math.min(control.remainingNanos(), poolBudget), TimeUnit.NANOSECONDS).withClaimControl(claimControl);
	}

	void release(final SmtpTransportLease lease) {
		try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
			lease.release();
		} catch (RuntimeException failure) {
			throw new BatchTransportException(MailFailureKind.CLEANUP, "Unable to return an SMTP transport to the pool", failure);
		} finally {
			activeLeases.remove(lease);
		}
	}

	void invalidate(final SmtpTransportLease lease) {
		try (PoolCallbackScope ignored = PoolCallbackScope.enter()) {
			lease.invalidate();
		} catch (RuntimeException failure) {
			throw new BatchTransportException(MailFailureKind.CLEANUP, "Unable to invalidate a failed SMTP transport", failure);
		} finally {
			activeLeases.remove(lease);
		}
	}

	public void stopClaimsAndInvalidateActiveLeases() {
		final SmtpTransportLease[] snapshot;
		synchronized (lifecycleMonitor) {
			claimsOpen = false;
			snapshot = activeLeases.toArray(new SmtpTransportLease[0]);
		}
		for (SmtpTransportLease lease : snapshot) {
			try {
				invalidate(lease);
			} catch (RuntimeException ignored) {
				// Whole-pool shutdown below remains the final cleanup boundary.
			}
		}
	}

	public Future<?> shutdown() {
		requireIndependentChange();
		synchronized (lifecycleMonitor) {
			claimsOpen = false;
			if (shutdownStarted) {
				throw new IllegalStateException("Batch transport engine shutdown was already started");
			}
			shutdownStarted = true;
			return smtpConnectionPool.shutDown();
		}
	}

	Future<Void> shutdownPool(final Session session) {
		requireIndependentChange();
		synchronized (lifecycleMonitor) {
			final Future<Void> shutdown = smtpConnectionPool.shutdownPool(session);
			connectionObserverBySession.remove(session);
			for (final Cluster cluster : clusterSettings.values()) {
				if (cluster.members.containsKey(session)) {
					final var remaining = new IdentityHashMap<>(cluster.members);
					remaining.remove(session);
					cluster.members = remaining;
					if (remaining.isEmpty()) { cluster.requiresDeadlineSupport = false; }
				}
			}
			// Disposal can outlive registration removal. Forget settings only after upstream retirement has actually finished.
			return CompositeFuturesAsFutureTask.ofFutures(Collections.singletonList(shutdown), this::forgetRetiredClusters);
		}
	}

	private void forgetRetiredClusters() {
		synchronized (lifecycleMonitor) {
			clusterSettings.values().removeIf(cluster -> cluster.members.isEmpty() && smtpConnectionPool.removeEmptyCluster(cluster.poolKey));
		}
	}

	SmtpConnectionPoolClustered<Object> getSmtpConnectionPool() {
		return smtpConnectionPool;
	}

	private void ensureClaimsOpen(final String operation) {
		if (!claimsOpen) {
			throw new BatchTransportException("Cannot " + operation + " after shutdown has begun");
		}
	}

	private static void rejectProviderOwnedPool(final Session session) {
		rejectDeclaredProviderOwnedPool(session);

		Transport selectedTransport = null;
		try {
			selectedTransport = session.getTransport();
			final URLName urlName = selectedTransport.getURLName();
			if (urlName != null && isSmtpPool(urlName.getProtocol())) {
				throw doublePoolingException();
			}
		} catch (BatchTransportException failure) {
			throw failure;
		} catch (MessagingException failure) {
			throw new BatchTransportException(MailFailureKind.CONFIGURATION, "Unable to inspect the Session's default transport provider", failure);
		} finally {
			if (selectedTransport != null) {
				try {
					selectedTransport.close();
				} catch (MessagingException ignored) {
					// A disconnected provider probe has no pooled resource to recover.
				}
			}
		}
	}

	static void rejectDeclaredProviderOwnedPool(final Session session) {
		final Properties properties = session.getProperties();
		if (isSmtpPool(properties.getProperty("mail.transport.protocol"))
				|| isSmtpPool(properties.getProperty("mail.transport.protocol.rfc822"))) {
			throw doublePoolingException();
		}
	}

	private static boolean isSmtpPool(final String protocol) {
		return protocol != null && SMTP_POOL_PROTOCOL.equalsIgnoreCase(protocol.trim());
	}

	private static BatchTransportException doublePoolingException() {
		return new BatchTransportException(MailFailureKind.CONFIGURATION, "The Session selects the smtppool provider; exactly one component may own the physical connection pool", null);
	}
}
