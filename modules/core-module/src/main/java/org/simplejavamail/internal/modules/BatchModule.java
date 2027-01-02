package org.simplejavamail.internal.modules;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolClusterConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.util.Map;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Gives the Mailer access to the optional batch module's connection pools without depending on its implementation classes.
 * The implementation is loaded through reflection; asynchronous scheduling stays with the Mailer.
 */
public interface BatchModule {

	String NAME = "Advanced batch processing module";

	/**
	 * Validates the selected cluster's effective settings without registering a Session, creating a pool or initializing workers.
	 * Uses the same resolution and constraints as registration. The caller supplies every resolved default member, with a nullable
	 * creation-age limit, and only the selected cluster's partial override. Omitted override members inherit those defaults.
	 * This boundary is invoked only when pooling is available; unused cluster configurations are not inspected.
	 *
	 * @param resolvedDefaults Completed Mailer pool defaults; ordinary omitted builder choices have already been resolved.
	 * @param selectedOverride Optional partial settings for the selected cluster, or null when it has no override.
	 */
	void validateConnectionPoolConfiguration(@NotNull ConnectionPoolConfig resolvedDefaults,
			@Nullable ConnectionPoolClusterConfig selectedOverride);

	/**
	 * Initializes the connection pool cluster if not initialized yet.
	 * <p>
	 * Creates connection pool for the cluster key and session combination if it doesn't exist yet.
	 * The module resolves the selected cluster's overrides and validates its effective settings before creating pool resources.
	 * Core configuration holders do not apply pooling rules, and the caller does not invoke this boundary when pooling is unavailable.
	 * The registration retains its sending allowance independently of Session properties. The same live pool cannot acquire a different
	 * allowance owner while limits are enabled; callers should share the factory's named group or use a separate Session.
	 */
	void registerToCluster(@NotNull OperationalConfig operationalConfig, @NotNull final UUID clusterKey, @NotNull Session session,
			@NotNull SendingAllowance sendingAllowance);

	/**
	 * Registers a pool with factory-owned connection observation. The observer records physical setup outcomes and can defer only
	 * background replenishment while a failover route waits to recheck a failed destination; it does not select destinations or retry sends.
	 * Uses the same configuration validation as {@link #registerToCluster(OperationalConfig, UUID, Session, SendingAllowance)}.
	 */
	void registerToCluster(@NotNull OperationalConfig operationalConfig, @NotNull UUID clusterKey, @NotNull Session session,
			@NotNull SendingAllowance sendingAllowance, @NotNull PoolConnectionObserver observer);

	/** Checks this member's settings before any pool in its private route can start. */
	@NotNull PreparedRegistration prepareRegistration(@NotNull OperationalConfig operationalConfig, @NotNull UUID clusterKey,
			@NotNull Session session, @NotNull SendingAllowance allowance, @NotNull PoolConnectionObserver observer,
			@Nullable Supplier<String> oauth2AccessTokenProvider);

	/** The construction attempt activates each prepared member once, in cluster registration order. */
	@FunctionalInterface
	interface PreparedRegistration {
		void activate();
	}

	/**
	 * Registers the Mailer's completed authentication choice with this Session's pool. A null provider selects ordinary
	 * Jakarta Mail authentication; legacy pool credential properties cannot replace that choice. A supplied provider is
	 * borrowed and invoked only when a physical connection needs an OAuth2 token, including reconnection or eager allocation.
	 * Registration does not copy the choice into Session properties or close an application-owned provider.
	 */
	void registerToCluster(@NotNull OperationalConfig operationalConfig, @NotNull UUID clusterKey, @NotNull Session session,
			@NotNull SendingAllowance sendingAllowance, @NotNull PoolConnectionObserver observer,
			@Nullable Supplier<String> oauth2AccessTokenProvider);

	/**
	 * @param stickySession Indicates whether transport should be from this specific Session, or any session instance from the cluster.
	 *                      Useful when testing connections.
	 *
	 * @return A (new) {@link Transport} for the given session from the SMTP connection pool.
	 */
	@NotNull
	LifecycleDelegatingTransport acquireTransport(@NotNull UUID clusterKey, @NotNull Session session, boolean stickySession, @Nullable MailSendControl control);

	/**
	 * Selects a registered destination without borrowing a connection or opening a socket. The selected Session determines
	 * destination-specific sending allowance; waiting for it must finish before {@link SelectedPoolTransport#acquireTransport(MailSendControl)}.
	 * Selection and acquisition have separate pool timeouts, both bounded by the same overall send control.
	 */
	@NotNull
	SelectedPoolTransport selectTransport(@NotNull UUID clusterKey, @NotNull Session session, boolean stickySession, @Nullable MailSendControl control);

	/**
	 * Select a destination with room, keeping its connection free while the Mailer prepares the email.
	 * If every pool is busy, the optional callback marks the start of the wait for diagnostics.
	 * Test eligibility against the registration's observer. The pool holds its shared selection lock
	 * during this test, so the predicate must not call application-owned Session properties.
	 */
	@NotNull SelectedPoolTransport selectAvailableTransport(@NotNull UUID clusterKey, @NotNull MailSendControl control,
			@NotNull Predicate<PoolConnectionObserver> eligible, @Nullable Runnable onCapacityWait);

	/** Inspect a previously captured group once. A retained batch can keep sending when no member has room. */
	@Nullable SelectedPoolTransport trySelectAvailableTransport(@NotNull UUID clusterKey, @NotNull MailSendControl control,
			@NotNull Predicate<PoolConnectionObserver> eligible, long spentSelectingNanos);

	/** Inspect the immutable membership snapshot. Each observer belongs to one registration, even if a Session is later reused. */
	@NotNull Map<Session, PoolConnectionObserver> poolMembers(@NotNull UUID clusterKey);

	/** Check whether an eligible pool has room for a borrower, without advancing the load balancer. */
	boolean hasPoolCapacity(@NotNull UUID clusterKey, @NotNull Predicate<PoolConnectionObserver> eligible);

	/**
	 * Subscribe to membership and capacity changes. The signal can come from pool bookkeeping, so it
	 * may only request another inspection. Run the returned action to detach. A null result means
	 * the cluster retired between inspection and subscription. Inspect the route again.
	 */
	@Nullable Runnable observePoolCapacity(@NotNull UUID clusterKey, @NotNull Runnable signal);

	/**
	 * Wake senders already waiting to select a member when an external restriction changes.
	 * Each sender rechecks its own policy within its remaining selection budget.
	 */
	@NotNull Runnable poolEligibilitySignal(@NotNull UUID clusterKey);

	/**
	 * Select one eligible destination with room. Charge previous selections in this traversal against
	 * the same cluster wait limit. A wait for a busy pool triggers the optional callback.
	 * Each selection pins its registration without borrowing a connection. The eligibility test has
	 * the same constraints as {@link #selectAvailableTransport(UUID, MailSendControl, Predicate, Runnable)}.
	 */
	@NotNull CandidateSelection selectTransportCandidates(@NotNull UUID clusterKey, @NotNull MailSendControl control,
			@NotNull Predicate<PoolConnectionObserver> eligible, @Nullable Runnable onCapacityWait, long spentSelectingNanos);

	/** Membership and the actual choice from a single pool inspection. An all-excluded group has no choice. */
	final class CandidateSelection {
		@NotNull public final List<SelectedPoolTransport> members;
		@Nullable public final SelectedPoolTransport chosen;

		public CandidateSelection(final List<SelectedPoolTransport> members, @Nullable final SelectedPoolTransport chosen) {
			this.members = List.copyOf(members);
			this.chosen = chosen;
		}
	}

	/**
	 * Shuts down connection pool(s) and closes remaining open connections.
	 * Waits until all connections still in use become available again to deallocate them as well.
	 */
	@NotNull
	Future<Void> shutdownConnectionPools(@NotNull Session session);
}
