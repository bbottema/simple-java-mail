package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.mailer.internal.CapacityRegistrationImpl.Exit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.Executor;

/**
 * An offered turn can spend an arbitrary time on a borrowed executor. The capacity owner decides
 * whether it may enter and owns its unused place until transfer, withdrawal or callback exit.
 */
final class CapacityInvocation implements Runnable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CapacityInvocation.class);

    private enum Stage { SCHEDULED, WAITING_FOR_PLACE, CHECKING, RUNNING, WITHDRAWN, FINISHED }

    @Nullable private volatile CapacityRegistrationImpl target;
    private Stage stage = Stage.SCHEDULED;
    @Nullable private MailSendAdmission.Place grantedPlace;
    private final long offeredAt;
    private long startedIn;
    private long checkedPoolGeneration;

    CapacityInvocation(final CapacityRegistrationImpl owner, final long offeredAt) {
        target = owner;
        this.offeredAt = offeredAt;
    }

    boolean expectsOpening() {
        return stage == Stage.SCHEDULED || waitingForPlace();
    }

    boolean waitingForPlace() {
        return stage == Stage.WAITING_FOR_PLACE;
    }

    /** Called under the admission lock in the same decision that charges the place. */
    void granted(final MailSendAdmission.Place place) {
        assert waitingForPlace();
        stage = Stage.CHECKING;
        grantedPlace = place;
    }

    boolean canRejectHandoff() {
        return stage == Stage.SCHEDULED || stage == Stage.WITHDRAWN;
    }

    boolean withdrawn() {
        return stage == Stage.WITHDRAWN;
    }

    long offeredAt() {
        return offeredAt;
    }

    boolean checkedPoolAt(final long generation) {
        return checkedPoolGeneration == generation;
    }

    boolean canPark(final long generation) {
        return stage != Stage.WITHDRAWN && stage != Stage.FINISHED && startedIn == generation;
    }

    void handOff(@Nullable final Executor executor) {
        final CapacityRegistrationImpl owner = target;
        if (owner == null) {
            return;
        }
        if (executor == null) {
            run();
            return;
        }
        try {
            executor.execute(this);
        } catch (RuntimeException failure) {
            handoffFailed(owner, failure);
        } catch (Error failure) {
            handoffFailed(owner, failure);
            throw failure;
        }
    }

    private void handoffFailed(final CapacityRegistrationImpl owner, final Throwable failure) {
        if (owner.settle(this, Exit.HANDOFF_REJECTED)) {
            warnHandoffFailed(failure);
        }
    }

    @Override
    public void run() {
        final CapacityRegistrationImpl owner = target;
        if (owner == null) {
            return;
        }
        final CapacityHandler selected;
        synchronized (owner.decisions()) {
            if (stage == Stage.WITHDRAWN) {
                selected = null;
            } else if (stage == Stage.SCHEDULED) {
                selected = owner.handlerForActiveInvocation();
                startedIn = owner.wakeGeneration();
                checkedPoolGeneration = owner.poolGeneration();
                stage = selected.mode().isGrant() ? Stage.WAITING_FOR_PLACE : Stage.CHECKING;
            } else {
                return;
            }
        }

        if (selected == null) {
            owner.settle(this, Exit.DONE);
            return;
        }
        runOnce(owner, selected);
    }

    private void runOnce(final CapacityRegistrationImpl owner, final CapacityHandler selected) {
        final Completion result;
        try {
            result = prepareAndInvoke(owner, selected);
        } catch (RuntimeException | Error unexpected) {
            // Even an unexpected failure during entry must return the grant and callback slot.
            owner.settle(this, selected.mode().isGrant() ? Exit.WAIT_FOR_WORK : Exit.DONE);
            throw unexpected;
        }
        if (owner.settle(this, result.exit)) {
            reportAfterRelease(result.exit, result.warning);
        }
    }

    private Completion prepareAndInvoke(final CapacityRegistrationImpl owner, final CapacityHandler selected) {
        final MailSendAdmission.Place place;
        try {
            if (owner.closeIfRunningOnSendWorker()) {
                return Completion.DONE;
            }
            // Join FIFO only when the callback executor actually runs the task.
            place = selected.mode().isGrant() ? owner.reserveForCallback(this) : null;
        } catch (MailSendRejectedException closing) {
            return Completion.DONE;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new Completion(Exit.START_FAILED, interrupted);
        } catch (RuntimeException failure) {
            return new Completion(Exit.START_FAILED, failure);
        }
        if (selected.mode().isGrant() && place == null) {
            return Completion.DONE;
        }
        if (place != null && selected.mode().needsPool()) {
            try {
                // A full pool retains demand even when the grant expired during the check.
                if (!owner.mailer().capacity().hasPoolCapacity()) {
                    return Completion.DONE;
                }
            } catch (RuntimeException failure) {
                return new Completion(Exit.POOL_UNREADABLE, failure);
            }
        }
        return enterCallback(owner, selected, place);
    }

    private Completion enterCallback(final CapacityRegistrationImpl owner, final CapacityHandler selected,
                                     @Nullable final MailSendAdmission.Place place) {
        final Completion refusal = entryRefusal(owner, place);
        if (refusal != null) {
            return refusal;
        }
        try {
            return invoke(owner, selected, place) == PullResult.CONTINUE ? Completion.DONE : Completion.EMPTY;
        } catch (RuntimeException failure) {
            return new Completion(selected.mode().isGrant() ? Exit.WAIT_FOR_WORK : Exit.DONE, failure);
        }
    }

    /** Log only after settling the exit. Successful turns share these immutable results. */
    private static final class Completion {
        static final Completion DONE = new Completion(Exit.DONE, null);
        static final Completion EMPTY = new Completion(Exit.WAIT_FOR_WORK, null);
        static final Completion EXPIRED = new Completion(Exit.EXPIRED, null);
        private final Exit exit;
        @Nullable private final Exception warning;

        private Completion(final Exit exit, @Nullable final Exception warning) {
            this.exit = exit;
            this.warning = warning;
        }
    }

    /** A null result means that the callback now owns the turn, even if close follows immediately. */
    @Nullable
    private Completion entryRefusal(final CapacityRegistrationImpl owner, @Nullable final MailSendAdmission.Place place) {
        synchronized (owner.decisions()) {
            if (stage != Stage.CHECKING || owner.mailer().operations().isClosing()) {
                return Completion.DONE;
            }
            if (place != null && !place.availableForEntry()) {
                return Completion.EXPIRED;
            }
            stage = Stage.RUNNING;
            startedIn = owner.wakeGeneration();
            return null;
        }
    }

    private PullResult invoke(final CapacityRegistrationImpl owner, final CapacityHandler selected,
            @Nullable final MailSendAdmission.Place place) {
        final var grant = place == null ? null : new SendReservationBuilderImpl.CallbackGrant(owner.mailer(), place);
        try {
            return selected.invoke(grant);
        } finally {
            if (grant != null) {
                grant.retire();
            }
        }
    }

    // Even a synchronous log appender should see the place and callback slot returned.
    private static void reportAfterRelease(final Exit exit, @Nullable final Throwable failure) {
        if (exit == Exit.EXPIRED) {
            LOGGER.warn("A grant expired before its callback could start. Wake the registration to try again "
                    + "or use a longer grant expiry.");
        } else if (exit == Exit.POOL_UNREADABLE) {
            LOGGER.warn("Could not recheck SMTP capacity. A pool change, resume or application wake-up will retry the check.", failure);
        } else if (exit == Exit.START_FAILED) {
            warnHandoffFailed(failure);
        } else if (failure != null) {
            LOGGER.warn("Capacity callback failed. Wake the registration when its source is ready again.", failure);
        }
    }

    private static void warnHandoffFailed(final Throwable failure) {
        LOGGER.warn("Capacity callback could not start. Wake the registration when its executor can accept work.", failure);
    }

    void withdraw() {
        if (stage != Stage.RUNNING) {
            stage = Stage.WITHDRAWN;
            returnPlace();
        }
    }

    boolean detachUnlessRunning() {
        if (stage == Stage.RUNNING) {
            return false;
        }
        detach();
        return true;
    }

    void detach() {
        returnPlace();
        stage = Stage.FINISHED;
        target = null;
    }

    private void returnPlace() {
        if (grantedPlace != null) {
            grantedPlace.returnUnused();
            grantedPlace = null;
        }
    }
}
