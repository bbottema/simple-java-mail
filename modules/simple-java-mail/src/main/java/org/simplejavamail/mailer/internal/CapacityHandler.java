package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.PullResult;

import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.util.Objects.requireNonNull;

/** One callback's demand. The capacity decision lock protects transitions, while callback code runs outside it. */
final class CapacityHandler {
    enum Mode {
        ASYNC_CAPACITY, POOL_CAPACITY, ADMISSION_GRANT, ADMISSION_GRANT_WHEN_POOL_HAS_ROOM;

        boolean needsAdmission() {
            return this != POOL_CAPACITY;
        }

        boolean needsPool() {
            return this == POOL_CAPACITY || this == ADMISSION_GRANT_WHEN_POOL_HAS_ROOM;
        }

        boolean isGrant() {
            return this == ADMISSION_GRANT || this == ADMISSION_GRANT_WHEN_POOL_HAS_ROOM;
        }
    }

    private enum Event { WAKE, RESUME, ADMISSION_CHANGED, POOL_CHANGED, SIGNAL_USED, POOL_UNREADABLE, REQUIRE_WAKE }

    /** A sibling can add a stronger reason to wait. It can never undo an empty read or a failed pool check. */
    private enum Demand {
        READY, WAITING_FOR_SIGNAL, WAITING_FOR_POOL, WAITING_FOR_WORK;

        Demand after(final Event event) {
            switch (event) {
                case WAKE:
                    return READY;
                case ADMISSION_CHANGED:
                    return this == WAITING_FOR_SIGNAL ? READY : this;
                case RESUME:
                case POOL_CHANGED:
                    return this == WAITING_FOR_WORK ? this : READY;
                case SIGNAL_USED:
                    return this == READY ? WAITING_FOR_SIGNAL : this;
                case POOL_UNREADABLE:
                    return this == WAITING_FOR_WORK ? this : WAITING_FOR_POOL;
                case REQUIRE_WAKE:
                    return WAITING_FOR_WORK;
                default:
                    throw new AssertionError(event);
            }
        }
    }

    private final Mode mode;
    private final Function<AdmissionGrant, PullResult> callback;
    private long signalCount;
    private Demand demand = Demand.READY;

    private CapacityHandler(final Mode mode, final Function<AdmissionGrant, PullResult> callback) {
        this.mode = mode;
        this.callback = callback;
    }

    static CapacityHandler from(final CapacityListenerBuilder options) {
        final Runnable admission = options.getOnAsyncCapacity();
        final Runnable pool = options.getOnPoolCapacity();
        final var early = options.getOnAdmissionGranted();
        final var late = options.getOnAdmissionGrantedWhenPoolHasRoom();
        if (Stream.of(admission, pool, early, late).filter(Objects::nonNull).count() != 1) {
            throw new IllegalArgumentException("Choose one capacity callback. To listen for another signal, "
                    + "register a separate listener with mailer.capacity().listener().");
        }
        if (early != null) {
            return new CapacityHandler(Mode.ADMISSION_GRANT, early);
        }
        if (late != null) {
            return new CapacityHandler(Mode.ADMISSION_GRANT_WHEN_POOL_HAS_ROOM, late);
        }
        return admission != null ? notification(Mode.ASYNC_CAPACITY, admission) : notification(Mode.POOL_CAPACITY, requireNonNull(pool));
    }

    private static CapacityHandler notification(final Mode mode, final Runnable callback) {
        return new CapacityHandler(mode, ignored -> {
            callback.run();
            return PullResult.CONTINUE;
        });
    }

    Mode mode() {
        return mode;
    }

    void wakeUp() {
        signalCount++;
        demand = demand.after(Event.WAKE);
    }

    /** Recheck this registration without treating an empty outbox as new work. */
    void resume() {
        signalCount++;
        demand = demand.after(Event.RESUME);
    }

    void capacityChanged(final boolean admission, final boolean pool) {
        final boolean poolChanged = mode.needsPool() && pool;
        if (poolChanged || (mode.needsAdmission() && admission)) {
            signalCount++;
            demand = demand.after(poolChanged ? Event.POOL_CHANGED : Event.ADMISSION_CHANGED);
        }
    }

    boolean canRequestTurn(final long openings) {
        return demand == Demand.READY && (!mode.needsAdmission() || openings > 0);
    }

    /** General notifications consume a signal. A pull can repeat until the application reports an empty source. */
    long offered() {
        if (!mode.isGrant()) {
            demand = demand.after(Event.SIGNAL_USED);
        }
        return signalCount;
    }

    PullResult invoke(@Nullable final AdmissionGrant grant) {
        return requireNonNull(callback.apply(grant), "A pull handler must return a PullResult");
    }

    boolean waitForWork() {
        final Demand previous = demand;
        demand = demand.after(Event.REQUIRE_WAKE);
        return previous != demand;
    }

    void waitForPoolChange() {
        demand = demand.after(Event.POOL_UNREADABLE);
    }

    /** A later signal can revive a rejected handoff. Only a queue wake-up can revive an empty outbox. */
    void rejected(final long offeredAt) {
        if (offeredAt == signalCount) {
            demand = demand.after(Event.SIGNAL_USED);
        }
    }
}
