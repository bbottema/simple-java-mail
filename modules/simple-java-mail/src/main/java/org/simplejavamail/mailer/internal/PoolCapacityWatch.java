package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.config.FailoverPolicy;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Follow a route without reserving a recovery attempt. One alarm covers its earliest eligibility change. */
final class PoolCapacityWatch implements AutoCloseable {
    private final MailerImpl mailer;
    private final Runnable signal;
    // Null while only pool notifications are registered. Recovery and retirement can invalidate
    // an inspection without waiting for the thread reading the route.
    private final AtomicReference<BusyRoute> busyRoute = new AtomicReference<>();
    private final Map<UUID, Runnable> clusterSubscriptions = new HashMap<>();
    private final Map<ConnectionRecovery, Runnable> recoverySubscriptions = new HashMap<>();
    private final Set<ConnectionRecovery> configured = new HashSet<>();
    private final AtomicReference<ConnectionRecovery.Eligibility> pendingRecheck = new AtomicReference<>();
    @Nullable private ScheduledFuture<?> alarm;
    private boolean subscribed;
    private boolean closed;

    PoolCapacityWatch(final MailerImpl mailer, final Runnable signal) {
        this.mailer = mailer;
        this.signal = signal;
    }

    void followBusyMembers() {
        busyRoute.set(new BusyRoute(List.of()));
    }

    void forgetBusyMembers() {
        busyRoute.set(null);
    }

    boolean hasPublishedRoom() {
        final BusyRoute observed = busyRoute.get();
        return observed != null && observed.hasRoom() && busyRoute.get() == observed;
    }

    boolean refreshAndCheckCapacity() {
        try {
            return inspectRoute();
        } catch (RuntimeException | Error failure) {
            invalidateBusyRoute();
            throw failure;
        }
    }

    private boolean inspectRoute() {
        final boolean first;
        synchronized (this) {
            if (closed) {
                return false;
            }
            first = subscribeToRoute();
        }
        final BusyRoute before = busyRoute.get();
        final PoolCapacity observed = snapshot(before);
        synchronized (this) {
            if (closed) {
                return false;
            }
            if (!followMembers(observed) && !first) {
                return publish(observed, before);
            }
        }

        // A member could recover between inspection and subscription. Never hold the retirement lock during either read.
        final BusyRoute subscribed = busyRoute.get();
        final PoolCapacity current = snapshot(subscribed);
        synchronized (this) {
            if (closed) {
                return false;
            }
            if (followMembers(current)) {
                signal.run();
            }
            return publish(current, subscribed);
        }
    }

    private boolean publish(final PoolCapacity observation, @Nullable final BusyRoute before) {
        scheduleRecheck(observation.nextRecheck());
        if (before != null) {
            // The grant listener can leave or the route can change while we read membership.
            busyRoute.compareAndSet(before, new BusyRoute(observation.busyMembers()));
        }
        return observation.isAvailable();
    }

    private void recoveryChanged() {
        invalidateBusyRoute();
        signal.run();
    }

    private void invalidateBusyRoute() {
        busyRoute.updateAndGet(previous -> previous == null ? null : new BusyRoute(List.of()));
    }

    /** Only registration-local reads here. The dispatcher can hold the admission lock. */
    private static final class BusyRoute {
        private final List<SelectedPoolTransport> members;

        private BusyRoute(final List<SelectedPoolTransport> members) {
            this.members = members;
        }

        boolean hasRoom() {
            for (SelectedPoolTransport member : members) {
                final DestinationConnectionObserver owner = (DestinationConnectionObserver) member.getConnectionObserver();
                if (member.hasCapacity() && !owner.isClosing()) {
                    return true;
                }
            }
            return false;
        }
    }

    private PoolCapacity snapshot(@Nullable final BusyRoute previous) {
        final PoolCapacity observed = new PoolCapacity();
        try {
            return observed.inspect(mailer, previous == null ? null : previous.members);
        } catch (RuntimeException failure) {
            // If a later cluster failed, an earlier primary may already have supplied the only future wake-up.
            synchronized (this) {
                if (!closed) {
                    followMembers(observed);
                    final ConnectionRecovery.Eligibility next = observed.nextRecheck();
                    if (next != null) {
                        scheduleRecheck(next);
                    }
                }
            }
            throw failure;
        }
    }

    /** Keep configured stages subscribed across route changes, even when the first read of a new route fails. */
    private boolean subscribeToRoute() {
        if (subscribed) {
            return false;
        }
        for (MailerImpl stage = mailer; stage != null; stage = stage.failoverMailer()) {
            if (stage.supportsPoolCapacity() && !stage.operations().isClosing()) {
                final UUID cluster = stage.getOperationalConfig().getClusterKey();
                if (!clusterSubscriptions.containsKey(cluster)) {
                    final Runnable detach = stage.poolModule().observePoolCapacity(cluster, signal);
                    if (detach != null) {
                        clusterSubscriptions.put(cluster, detach);
                    }
                }
            }
            configured.add(stage.definition().recovery);
        }
        subscribe(configured);
        subscribed = true;
        return true;
    }

    /** Selectors already hear about membership and returned leases. Only add the relevant recovery signals. */
    void wakeSelectorOnRecovery(final FailoverPolicy policy, @Nullable final Set<PoolConnectionObserver> pinned) {
        final PoolCapacity observed = new PoolCapacity().inspectSelection(mailer, policy, pinned);
        final PoolCapacity current = followMembers(observed) ? new PoolCapacity().inspectSelection(mailer, policy, pinned) : observed;
        if (!current.isBusy() || !recoverySubscriptions.keySet().equals(current.recoveries())) {
            signal.run();
        } else {
            scheduleRecheck(current.nextRecheck());
        }
    }

    private boolean followMembers(final PoolCapacity observed) {
        final boolean added = subscribe(observed.recoveries());
        recoverySubscriptions.entrySet().removeIf(entry -> {
            if (configured.contains(entry.getKey()) || observed.recoveries().contains(entry.getKey())) {
                return false;
            }
            entry.getValue().run();
            return true;
        });
        return added;
    }

    private boolean subscribe(final Set<ConnectionRecovery> sources) {
        final int previous = recoverySubscriptions.size();
        for (ConnectionRecovery recovery : sources) {
            recoverySubscriptions.computeIfAbsent(recovery, key -> key.observeChanges(this::recoveryChanged));
        }
        return previous < recoverySubscriptions.size();
    }

    private void scheduleRecheck(@Nullable final ConnectionRecovery.Eligibility next) {
        // Another listener may be inspecting the route after the deadline but before the timer
        // worker runs. Refresh everyone still relying on that earlier negative answer.
        final ConnectionRecovery.Eligibility previous = pendingRecheck.getAndSet(next);
        cancelRecheck();
        if (previous != null && previous.remainingDelayNanos() == 0) {
            recoveryChanged();
        }
        if (next == null) {
            return;
        }
        try {
            alarm = mailer.operations().timers().schedule(() -> deliverRecheck(next), next.remainingDelayNanos(), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException stopped) {
            pendingRecheck.compareAndSet(next, null);
            if (!mailer.operations().isClosing()) {
                throw stopped;
            }
        }
    }

    private void deliverRecheck(final ConnectionRecovery.Eligibility expected) {
        // Only the timer or its replacement may publish this deadline, even when cancellation is late.
        if (pendingRecheck.compareAndSet(expected, null)) {
            recoveryChanged();
        }
    }

    private void cancelRecheck() {
        if (alarm != null) {
            alarm.cancel(false);
            alarm = null;
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        forgetBusyMembers();
        pendingRecheck.set(null);
        cancelRecheck();
        clusterSubscriptions.values().forEach(Runnable::run);
        recoverySubscriptions.values().forEach(Runnable::run);
        clusterSubscriptions.clear();
        recoverySubscriptions.clear();
        configured.clear();
    }
}
