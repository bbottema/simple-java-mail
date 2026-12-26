package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.mailer.internal.ConnectionRecovery.ConnectionFailureIncident;
import org.simplejavamail.mailer.internal.ConnectionSetupFailure.FailureHistory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/** One inspection of the current route, including the sources that can change the answer. */
final class PoolCapacity {
    private enum ClusterCapacity { AVAILABLE, BUSY, BLOCKED, SKIP_DURING_RECOVERY }

    private List<SelectedPoolTransport> busyMembers = List.of();
    private final Set<ConnectionRecovery> recoveries = new HashSet<>();
    private final Map<UUID, FailureHistory> clusters = new HashMap<>();
    private ClusterCapacity capacity = ClusterCapacity.BLOCKED;
    @Nullable private ConnectionRecovery.Eligibility nextRecheck;

    /** Keep partial observations available to a listener even when a later destination cannot be inspected. */
    PoolCapacity inspect(final MailerImpl mailer) {
        return inspect(mailer, null);
    }

    PoolCapacity inspect(final MailerImpl mailer, @Nullable final List<SelectedPoolTransport> previous) {
        capacity = inspectRoute(mailer, previous);
        return this;
    }

    PoolCapacity inspectSelection(final MailerImpl stage, final FailoverPolicy policy, @Nullable final Set<PoolConnectionObserver> pinned) {
        capacity = inspectCluster(stage.poolModule(), stage.getOperationalConfig().getClusterKey(), policy, stage, pinned, null);
        return this;
    }

    /** The shared strategy lock permits only reads of registration-owned state. */
    static boolean canServe(final PoolConnectionObserver observer, final MailerImpl admittedStage) {
        return liveRecovery(observer, admittedStage) != null;
    }

    /** The caller already checked the original registration. Closing stops new claims, not existing obligations. */
    static void requireBypassPermission(final PoolConnectionObserver observer, final FailoverPolicy policy) {
        if (observer instanceof DestinationConnectionObserver) {
            ((DestinationConnectionObserver) observer).recovery().requireBypassPermission(policy);
        }
    }

    /** One pool call. Keep its final eligibility evidence private until the shared strategy lock has been released. */
    static final class Selection implements Predicate<PoolConnectionObserver> {
        private final MailerImpl stage;
        final FailoverPolicy policy;
        @Nullable final Set<PoolConnectionObserver> remaining;
        private boolean permitted;
        private final Map<PoolConnectionObserver, ConnectionFailureIncident> skipped = new IdentityHashMap<>();

        Selection(final MailerImpl stage, final FailoverPolicy policy, @Nullable final Set<PoolConnectionObserver> remaining) {
            this.stage = stage;
            this.policy = policy;
            this.remaining = remaining;
        }

        /** A batch makes one immediate inspection. Preserve the facts behind a due recheck even if a peer retires. */
        Predicate<PoolConnectionObserver> forRetainedRoute(final FailureHistory observed) {
            return member -> test(member, observed);
        }

        @Override
        public boolean test(final PoolConnectionObserver member) {
            return test(member, null);
        }

        private boolean test(final PoolConnectionObserver member, @Nullable final FailureHistory observed) {
            if (remaining != null && !remaining.contains(member)) {
                return false;
            }
            final ConnectionRecovery recovery = liveRecovery(member, stage);
            if (recovery == null) {
                return false;
            }
            final ConnectionRecovery.Eligibility eligibility = observed == null
                    ? recovery.eligibility(policy) : recovery.inspectForRetainedRoute(policy, observed);
            if (eligibility.permitsSelection()) {
                // A recheck can become due while the selector waits for a place.
                permitted = true;
                skipped.remove(member);
                return true;
            }
            skipped.put(member, eligibility.skippedIncident());
            return false;
        }

        /** An immediate selection visits each original member once, even when none has room. */
        boolean hadEligibleMember() {
            return permitted;
        }

        /** The binding step can omit a retired peer, but its refusal still matters to a stricter stage. */
        void recordExclusions(final FailureHistory history) {
            skipped.values().forEach(incident -> incident.includeIn(history));
        }

        @Nullable
        ConnectionFailureIncident skippedIncident(final PoolConnectionObserver member) {
            return skipped.get(member);
        }
    }

    /** Both observation and selection use the registered participant. An admitted stage can still drain its own work. */
    @Nullable
    private static ConnectionRecovery liveRecovery(final PoolConnectionObserver observer, @Nullable final MailerImpl admittedStage) {
        if (!(observer instanceof DestinationConnectionObserver)) {
            return null;
        }
        final DestinationConnectionObserver member = (DestinationConnectionObserver) observer;
        final boolean admitted = admittedStage != null && member == admittedStage.connectionObserver();
        return admitted || !member.isClosing() ? member.recovery() : null;
    }

    private ClusterCapacity inspectRoute(final MailerImpl mailer, @Nullable final List<SelectedPoolTransport> previous) {
        FailoverPolicy policy = null;
        for (MailerImpl stage = mailer; stage != null; stage = stage.failoverMailer()) {
            if (!stage.supportsPoolCapacity() || stage.operations().isClosing()) {
                return ClusterCapacity.BLOCKED;
            }
            final FailoverPolicy configuredPolicy = stage.getOperationalConfig().getFailoverPolicy();
            if (configuredPolicy != null) {
                policy = configuredPolicy;
            }
            final UUID cluster = stage.getOperationalConfig().getClusterKey();
            final FailureHistory earlier = clusters.get(cluster);
            if (earlier != null) {
                if (earlier.blockingFailure(policy) != null) {
                    return ClusterCapacity.BLOCKED;
                }
                continue;
            }

            // A busy cluster stays on the current route. Only recovery can make us look at the next stage.
            final ClusterCapacity current = inspectCluster(stage.poolModule(), cluster, policy, null, null, previous);
            if (current != ClusterCapacity.SKIP_DURING_RECOVERY) {
                return current;
            }
        }
        return ClusterCapacity.BLOCKED;
    }

    private ClusterCapacity inspectCluster(final BatchModule batch, final UUID cluster,
            @Nullable final FailoverPolicy policy, @Nullable final MailerImpl admittedStage,
            @Nullable final Set<PoolConnectionObserver> pinned, @Nullable final List<SelectedPoolTransport> previous) {
        final Map<Session, PoolConnectionObserver> members = batch.poolMembers(cluster);
        final Set<PoolConnectionObserver> eligible = Collections.newSetFromMap(new IdentityHashMap<>());
        final FailureHistory failures = new FailureHistory();
        if (admittedStage == null) {
            clusters.put(cluster, failures);
        }
        for (PoolConnectionObserver member : members.values()) {
            if (pinned != null && !pinned.contains(member)) {
                continue;
            }
            final ConnectionRecovery recovery = liveRecovery(member, admittedStage);
            if (recovery == null) {
                continue;
            }
            recoveries.add(recovery);
            final ConnectionRecovery.Eligibility eligibility = recovery.eligibility(policy);
            if (eligibility.isReady()) {
                eligible.add(member);
            } else {
                if (eligibility.hasDeadline() && (nextRecheck == null
                        || eligibility.remainingDelayNanos() < nextRecheck.remainingDelayNanos())) {
                    nextRecheck = eligibility;
                }
                if (!eligibility.maySkip()) {
                    return ClusterCapacity.BLOCKED;
                }
                eligibility.skippedIncident().includeIn(failures);
            }
        }
        if (eligible.isEmpty()) {
            return failures.isEmpty() ? ClusterCapacity.BLOCKED : ClusterCapacity.SKIP_DURING_RECOVERY;
        }
        final boolean available = batch.hasPoolCapacity(cluster, eligible::contains);
        if (previous != null) {
            // A notification can see the connection return before admission opens. Keep matching
            // registrations for waiting grants, without looking up new handles on a positive answer.
            busyMembers = available ? stillEligible(previous, eligible) : captureBusyMembers(batch, cluster, members, eligible);
        }
        return available ? ClusterCapacity.AVAILABLE : ClusterCapacity.BUSY;
    }

    private static List<SelectedPoolTransport> stillEligible(final List<SelectedPoolTransport> previous,
            final Set<PoolConnectionObserver> eligible) {
        if (previous.isEmpty()) {
            return List.of();
        }
        final List<SelectedPoolTransport> retained = new ArrayList<>();
        for (SelectedPoolTransport member : previous) {
            if (member.isCurrent() && eligible.contains(member.getConnectionObserver())) {
                retained.add(member);
            }
        }
        return List.copyOf(retained);
    }

    /** Address each original member outside admission. No lease, strategy advance or recovery visit is involved. */
    private static List<SelectedPoolTransport> captureBusyMembers(final BatchModule batch, final UUID cluster,
            final Map<Session, PoolConnectionObserver> members, final Set<PoolConnectionObserver> eligible) {
        final List<SelectedPoolTransport> selectedMembers = new ArrayList<>(eligible.size());
        for (var member : members.entrySet()) {
            if (eligible.contains(member.getValue())) {
                final SelectedPoolTransport selected = batch.selectTransport(cluster, member.getKey(), true, null);
                // A Session can be registered again between the membership snapshot and the addressed lookup.
                if (selected.getConnectionObserver() == member.getValue()) {
                    selectedMembers.add(selected);
                }
            }
        }
        return List.copyOf(selectedMembers);
    }

    List<SelectedPoolTransport> busyMembers() {
        return busyMembers;
    }

    boolean isAvailable() {
        return capacity == ClusterCapacity.AVAILABLE;
    }

    boolean isBusy() {
        return capacity == ClusterCapacity.BUSY;
    }

    Set<ConnectionRecovery> recoveries() {
        return recoveries;
    }

    @Nullable
    ConnectionRecovery.Eligibility nextRecheck() {
        return nextRecheck;
    }
}
