package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.internal.util.concurrent.MailSendControl;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Ordinary sends and reservations wait in one FIFO. While holding this monitor a caller either admits
 * a task or holds a place for later. The sum of both counts never exceeds the worker and queue limits.
 */
final class MailSendAdmission {
    private enum Lifecycle { OPEN, DRAINING, STOPPED }
    private enum PlaceState { HELD, RETIRED, EXPIRED, REVOKED }

    private final long limit;
    private final Function<AsyncQueueRejectionReason, MailSendRejectedException> reject;
    private final LongSupplier clock;
    private final ArrayDeque<Waiter> waiters = new ArrayDeque<>();
    private final Set<Place> untimed = new HashSet<>();
    private final NavigableSet<Place> expiring = new TreeSet<>(MailSendAdmission::compareExpiry);
    private long nextGrant;
    private int pendingCompletions;
    private long admitted;
    private volatile Lifecycle lifecycle = Lifecycle.OPEN;
    @Nullable private Runnable onOpening;
    private long openingSequence;
    @Nullable private Runnable opening;
    @Nullable private List<ScheduledFuture<?>> cancelledAlarms;

    MailSendAdmission(final int workerLimit, final int queueCapacity,
            final Function<AsyncQueueRejectionReason, MailSendRejectedException> reject) {
        this(workerLimit, queueCapacity, reject, System::nanoTime);
    }

    MailSendAdmission(final int workerLimit, final int queueCapacity,
            final Function<AsyncQueueRejectionReason, MailSendRejectedException> reject, final LongSupplier clock) {
        limit = queueCapacity < 0 ? Long.MAX_VALUE : (long) workerLimit + queueCapacity;
        this.reject = reject;
        this.clock = clock;
    }

    /** Only the internal dispatcher wake-up belongs here. It never executes a handler on this thread. */
    synchronized void onOpening(@Nullable final Runnable signal) {
        onOpening = lifecycle == Lifecycle.OPEN ? signal : null;
    }

    boolean hasCapacity() {
        return availablePlaces() > 0;
    }

    long availablePlaces() {
        try {
            synchronized (this) {
                return placesForOffers();
            }
        } finally {
            publishChanges();
        }
    }

    /** The caller holds this gate through its decision to offer a turn. Existing FIFO waiters get first choice. */
    long placesForOffers() {
        assert Thread.holdsLock(this);
        refreshAvailability();
        return unclaimedPlaces();
    }

    // A listener can encounter a newly available place before its wake-up runs.
    long openingSequence() {
        assert Thread.holdsLock(this);
        return openingSequence;
    }

    private void refreshAvailability() {
        expireDuePlaces();
        if (discardInactiveHeads()) {
            notifyAll();
            signalOpening();
        }
    }

    // A withdrawn caller can be asleep until after the next admission decision. Its ticket
    // cannot block a live request, including a retry racing the revocation of unused places.
    private boolean discardInactiveHeads() {
        boolean removed = false;
        while (!waiters.isEmpty() && !waiters.getFirst().isLive()) {
            waiters.removeFirst();
            removed = true;
        }
        return removed;
    }

    private long unclaimedPlaces() {
        return lifecycle == Lifecycle.OPEN && waiters.isEmpty() ? limit - admitted - heldCount() : 0;
    }

    synchronized void requireOpen() {
        checkOpen(false);
    }

    boolean isClosed() {
        return lifecycle != Lifecycle.OPEN;
    }

    int reservedCount() {
        try {
            synchronized (this) {
                expireDuePlaces();
                return heldCount();
            }
        } finally {
            publishChanges();
        }
    }

    private int heldCount() {
        return untimed.size() + expiring.size();
    }

    synchronized int pendingCompletionCount() {
        return pendingCompletions;
    }

    private boolean hasPlace() {
        return admitted + heldCount() < limit;
    }

    /** Zero asks for an immediate decision. Only callers willing to wait need a stop notification. */
    void admitTask(final long waitNanos, final boolean retry, @Nullable final MailSendControl control) throws InterruptedException {
        try (MailSendControl.Registration ignored = waitNanos == 0 || control == null ? null : control.onStop(this::wakeWaiters)) {
            if (awaitTurn(waitNanos, retry, control, () -> true, this::admit) != null) {
                return;
            }
            // A delayed deadline alarm can still end the wait. Signal it outside the admission monitor
            // and count a queue timeout only when the queue's own wait really expired.
            if (control != null) {
                control.checkStopped();
            }
            throw reject.apply(waitNanos == 0 ? AsyncQueueRejectionReason.QUEUE_FULL : AsyncQueueRejectionReason.CAPACITY_WAIT_TIMED_OUT);
        } finally {
            publishChanges();
        }
    }

    /** A zero wait is an immediate request. A zero expiry lets the caller hold its place until use or close. */
    @Nullable
    Place reserve(final long waitNanos, final long expiryNanos, final ScheduledExecutorService timers,
            final BooleanSupplier stillInterested) throws InterruptedException {
        return reserve(waitNanos, expiryNanos, timers, stillInterested, null);
    }

    @Nullable
    Place reserveForCallback(final CapacityInvocation invocation, final long expiryNanos,
            final ScheduledExecutorService timers) throws InterruptedException {
        return reserve(Long.MAX_VALUE, expiryNanos, timers, invocation::waitingForPlace, invocation);
    }

    @Nullable
    private Place reserve(final long waitNanos, final long expiryNanos, final ScheduledExecutorService timers,
            final BooleanSupplier stillInterested, @Nullable final CapacityInvocation invocation) throws InterruptedException {
        final Place place;
        try {
            place = awaitTurn(waitNanos, false, null, stillInterested, () -> grantPlace(expiryNanos, invocation));
        } finally {
            // A slow scheduler must not hide an opening left by this waiter.
            publishChanges();
        }
        if (place != null) {
            place.armExpiry(timers);
        }
        return place;
    }

    private Boolean admit() {
        admitted++;
        return Boolean.TRUE;
    }

    private Place grantPlace(final long expiryNanos, @Nullable final CapacityInvocation invocation) {
        final long grantedAt = expiryNanos == 0 ? 0 : clock.getAsLong();
        if (expiryNanos != 0) {
            expireDuePlaces(grantedAt);
        }
        final Place place = new Place(expiryNanos != 0, grantedAt + expiryNanos);
        place.reservations().add(place);
        if (invocation != null) {
            invocation.granted(place);
        }
        return place;
    }

    /**
     * Charge the task or attach the reservation to its owner before another caller can inspect the gate.
     * Only the two local allocation methods run here. Return null if this request lost its turn.
     */
    @Nullable
    private synchronized <T> T awaitTurn(final long waitNanos, final boolean retry, @Nullable final MailSendControl control,
            final BooleanSupplier interested, final Supplier<T> allocate) throws InterruptedException {
        checkOpen(retry);
        refreshAvailability();
        if (waiters.isEmpty() && hasPlace()) {
            return interested.getAsBoolean() && !stopped(control) ? allocate.get() : null;
        }
        if (waitNanos == 0) {
            return null;
        }

        final Waiter ticket = new Waiter(waitNanos, retry, control, interested);
        waiters.addLast(ticket);
        try {
            return ticket.awaitOpening() ? allocate.get() : null;
        } finally {
            // Two places can return behind one waiter. Check the surviving FIFO and room after
            // charging the winner. Withdrawal can also uncover an opening without a new release.
            if (waiters.remove(ticket)) {
                placeReturned();
            }
        }
    }

    private static boolean stopped(@Nullable final MailSendControl control) {
        return control != null && (control.isStopRequested() || control.remainingNanos() == 0);
    }

    private final class Waiter {
        private final long startedAt = clock.getAsLong();
        private final long waitNanos;
        private final boolean retry;
        @Nullable private final MailSendControl control;
        private final BooleanSupplier interested;

        private Waiter(final long waitNanos, final boolean retry, @Nullable final MailSendControl control,
                final BooleanSupplier interested) {
            this.waitNanos = waitNanos;
            this.retry = retry;
            this.control = control;
            this.interested = interested;
        }

        private boolean awaitOpening() throws InterruptedException {
            while (true) {
                final long untilExpiry = waiters.peekFirst() == this ? expireDuePlaces() : Long.MAX_VALUE;
                if (!interested.getAsBoolean()) {
                    return false;
                }
                checkOpen(retry);
                final long remaining = remainingNanos();
                if (remaining <= 0) {
                    return false;
                }
                if (waiters.peekFirst() == this && hasPlace()) {
                    return true;
                }
                TimeUnit.NANOSECONDS.timedWait(MailSendAdmission.this, Math.min(remaining, untilExpiry));
            }
        }

        private boolean isLive() {
            return (lifecycle == Lifecycle.OPEN || (retry && lifecycle == Lifecycle.DRAINING))
                    && interested.getAsBoolean() && remainingNanos() > 0;
        }

        private long remainingNanos() {
            final long remaining = waitNanos - (clock.getAsLong() - startedAt);
            if (control == null) {
                return remaining;
            }
            return control.isStopRequested() ? 0 : Math.min(remaining, control.remainingNanos());
        }
    }

    synchronized void wakeWaiters() {
        notifyAll();
    }

    private void checkOpen(final boolean retry) {
        if (lifecycle == Lifecycle.STOPPED || (lifecycle == Lifecycle.DRAINING && !retry)) {
            throw reject.apply(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
        }
    }

    // Removal and worker exit are mutually exclusive. Either can race the start of reporting.
    void leftExecutor(final Runnable task) {
        synchronized (this) {
            if (task instanceof MailSendOperation.Turn && ((MailSendOperation.Turn) task).holdPlaceUntilReporting(this)) {
                pendingCompletions++;
                return;
            }
            releaseTurn();
        }
        publishChanges();
    }

    void reportingStarted() {
        synchronized (this) {
            pendingCompletions--;
            releaseTurn();
        }
        publishChanges();
    }

    private void releaseTurn() {
        admitted--;
        placeReturned();
    }

    private void placeReturned() {
        discardInactiveHeads();
        notifyAll();
        signalOpening();
    }

    private void signalOpening() {
        if (onOpening != null && unclaimedPlaces() > 0) {
            openingSequence++;
            opening = onOpening;
        }
    }

    // Only the decisions above run under the gate. A timer or a listener can start more work inline.
    void publishChanges() {
        final Runnable notify;
        final List<ScheduledFuture<?>> alarms;
        synchronized (this) {
            notify = opening;
            opening = null;
            alarms = cancelledAlarms;
            cancelledAlarms = null;
        }
        if (alarms != null) {
            alarms.forEach(alarm -> alarm.cancel(false));
        }
        if (notify != null) {
            notify.run();
        }
    }

    // The alarm wakes idle dispatchers. Callers also enforce expiry when the shared timer is delayed.
    private long expireDuePlaces() {
        return expiring.isEmpty() ? Long.MAX_VALUE : expireDuePlaces(clock.getAsLong());
    }

    private long expireDuePlaces(final long now) {
        boolean released = false;
        long remaining = Long.MAX_VALUE;
        while (!expiring.isEmpty()) {
            final long delay = expiring.first().expiresAt - now;
            if (delay > 0) {
                remaining = delay;
                break;
            }
            expiring.first().retire(PlaceState.EXPIRED);
            released = true;
        }
        if (released) {
            placeReturned();
        }
        return remaining;
    }

    private static int compareExpiry(final Place left, final Place right) {
        // Compare monotonic deadlines by difference across nanoTime wrap. Equal deadlines still own distinct places.
        final long distance = left.expiresAt - right.expiresAt;
        return distance == 0 ? Long.compare(left.sequence, right.sequence) : Long.signum(distance);
    }

    /** Retries of previously admitted emails still need a worker while the Mailer drains. */
    void beginDraining() {
        sealForShutdown();
        publishChanges();
    }

    /** The shutdown owner publishes its completion before releasing this gate. Cancel alarms afterwards. */
    synchronized void sealForShutdown() {
        if (lifecycle == Lifecycle.OPEN) {
            lifecycle = Lifecycle.DRAINING;
            revokeReservations();
        }
    }

    void stop() {
        synchronized (this) {
            lifecycle = Lifecycle.STOPPED;
            revokeReservations();
        }
        publishChanges();
    }

    private void revokeReservations() {
        opening = null;
        onOpening = null;
        revokeAll(untimed);
        revokeAll(expiring);
        discardInactiveHeads();
        notifyAll();
    }

    private void revokeAll(final Set<Place> held) {
        final Iterator<Place> cursor = held.iterator();
        while (cursor.hasNext()) {
            cursor.next().retire(PlaceState.REVOKED, cursor);
        }
    }

    static long positiveNanos(final Duration value, final String purpose) {
        if (value == null || value.isNegative() || value.isZero()) {
            throw new IllegalArgumentException(purpose + " must be a positive duration");
        }
        try {
            return value.toNanos();
        } catch (ArithmeticException tooLarge) {
            throw new IllegalArgumentException(purpose + " must fit in nanoseconds", tooLarge);
        }
    }

    final class Place implements AutoCloseable {
        private final boolean timed;
        private final long expiresAt;
        private final long sequence;
        private PlaceState state = PlaceState.HELD;
        @Nullable private ScheduledFuture<?> alarm;

        private Place(final boolean timed, final long expiresAt) {
            this.timed = timed;
            this.expiresAt = expiresAt;
            sequence = nextGrant++;
        }

        private Set<Place> reservations() {
            return timed ? expiring : untimed;
        }

        private void armExpiry(final ScheduledExecutorService timers) {
            if (!timed) {
                return;
            }
            final ScheduledFuture<?> installed;
            try {
                installed = timers.schedule(this::expire, Math.max(0, expiresAt - clock.getAsLong()), TimeUnit.NANOSECONDS);
            } catch (RuntimeException | Error failure) {
                synchronized (MailSendAdmission.this) {
                    // Drain can revoke this place and stop its timer between admission and scheduling.
                    if (state == PlaceState.REVOKED && failure instanceof RejectedExecutionException) {
                        final MailSendRejectedException closed = reject.apply(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
                        closed.addSuppressed(failure);
                        throw closed;
                    }
                    returnUnused();
                }
                publishChanges();
                throw failure;
            }
            synchronized (MailSendAdmission.this) {
                if (state == PlaceState.HELD) {
                    alarm = installed;
                    return;
                }
            }
            // Expiry, withdrawal or shutdown already won while the scheduler was accepting this task.
            installed.cancel(false);
        }

        boolean isHeld() {
            try {
                synchronized (MailSendAdmission.this) {
                    return availableForEntry();
                }
            } finally {
                publishChanges();
            }
        }

        /** Check elapsed time in the same decision that lets the handler enter. */
        boolean availableForEntry() {
            assert Thread.holdsLock(MailSendAdmission.this);
            if (timed && expiresAt - clock.getAsLong() <= 0) {
                releaseUnderLock(PlaceState.EXPIRED);
            }
            return state == PlaceState.HELD;
        }

        void consume() {
            try {
                synchronized (MailSendAdmission.this) {
                    if (availableForEntry()) {
                        retire(PlaceState.RETIRED);
                        admitted++;
                    } else if (state == PlaceState.EXPIRED) {
                        throw reject.apply(AsyncQueueRejectionReason.RESERVATION_EXPIRED);
                    } else if (state == PlaceState.REVOKED) {
                        throw reject.apply(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
                    } else {
                        throw new IllegalStateException("This admission place has already been used or released.");
                    }
                }
            } finally {
                publishChanges();
            }
        }

        private void expire() {
            synchronized (MailSendAdmission.this) {
                releaseUnderLock(PlaceState.EXPIRED);
            }
            publishChanges();
        }

        @Override
        public void close() {
            synchronized (MailSendAdmission.this) {
                returnUnused();
            }
            publishChanges();
        }

        void returnUnused() {
            assert Thread.holdsLock(MailSendAdmission.this);
            releaseUnderLock(PlaceState.RETIRED);
        }

        private void releaseUnderLock(final PlaceState reason) {
            if (retire(reason)) {
                placeReturned();
            }
        }

        private boolean retire(final PlaceState reason) {
            return retire(reason, null);
        }

        // Expiry, return and shutdown can all arrive after a transfer. Only the first
        // retirement removes the place and detaches its alarm. Drain walks the index once.
        private boolean retire(final PlaceState reason, @Nullable final Iterator<Place> drain) {
            assert Thread.holdsLock(MailSendAdmission.this);
            if (state != PlaceState.HELD) {
                return false;
            }
            if (drain == null) {
                reservations().remove(this);
            } else {
                drain.remove();
            }
            state = reason;
            if (alarm != null) {
                if (cancelledAlarms == null) {
                    cancelledAlarms = new ArrayList<>();
                }
                cancelledAlarms.add(alarm);
                alarm = null;
            }
            return true;
        }
    }
}
