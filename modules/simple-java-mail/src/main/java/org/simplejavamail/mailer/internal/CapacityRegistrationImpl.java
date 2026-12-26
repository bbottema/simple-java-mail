package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import static java.util.Objects.requireNonNull;

/**
 * One source of jobs. Its demand, outstanding offers and admission places change under the same lock.
 * A Mailer borrowing a send executor can still report pool openings without owning admission.
 */
final class CapacityRegistrationImpl implements CapacityRegistration {
    private static final Logger LOGGER = LoggerFactory.getLogger(CapacityRegistrationImpl.class);

    private enum State { ACTIVE, PAUSED, CLOSED }
    enum Exit { HANDOFF_REJECTED, START_FAILED, POOL_UNREADABLE, EXPIRED, WAIT_FOR_WORK, DONE }

    private final CapacityDispatcher dispatcher;
    private final int parallelism;
    @Nullable private final Executor callbackExecutor;
    private final long grantExpiryNanos;
    // Removal still needs the mode after close detaches the application callback.
    private final CapacityHandler.Mode mode;
    private final Set<CapacityInvocation> inFlight = new HashSet<>();
    private final CompletableFuture<Void> drained = new CompletableFuture<>();

    @Nullable private CapacityHandler handler;
    private State state;
    private long wakeGeneration;
    private long lastOpening;
    private long lastPoolChange;
    private boolean inspect;
    private boolean refreshPool;
    private boolean poolSignalled;
    @Nullable private CapacityDispatcher.PoolCheck poolCheck;

    CapacityRegistrationImpl(final CapacityDispatcher dispatcher, final CapacityListenerBuilder options, final boolean paused) {
        this.dispatcher = dispatcher;
        parallelism = options.getParallelism();
        callbackExecutor = options.getExecutor();
        grantExpiryNanos = options.getGrantExpiry() == null ? 0 : options.getGrantExpiry().toNanos();
        handler = CapacityHandler.from(options);
        mode = handler.mode();
        validateRegistration();
        state = paused ? State.PAUSED : State.ACTIVE;
        inspect = !paused;
    }

    private void validateRegistration() {
        if (grantExpiryNanos > 0 && !mode.isGrant()) {
            throw new IllegalArgumentException("To set a grant expiry, choose onAdmissionGranted(...) or onAdmissionGrantedWhenPoolHasRoom(...).");
        }
        if (mode.isGrant() && (dispatcher.admission == null || dispatcher.mailer.getOperationalConfig().getAsyncQueueConfig().getCapacity() < 0)) {
            throw new IllegalArgumentException("Automatic pulls can move the entire backlog into memory. Use the built-in send executor "
                    + "and choose withQueueCapacity(0) for direct handoff or a positive queue capacity to limit waiting work.");
        }
        if (mode.needsAdmission() && dispatcher.admission == null) {
            throw new IllegalArgumentException("Your send executor controls admission. Choose the built-in executor for admission callbacks.");
        }
        if (mode.needsPool() && !dispatcher.mailer.supportsPoolCapacity()) {
            throw new IllegalArgumentException("Pool callbacks require SMTP with the batch module. Use an admission callback for direct sends.");
        }
        if (dispatcher.admission != null && callbackExecutor == dispatcher.mailer.getOperationalConfig().getExecutorService()) {
            throw new IllegalArgumentException("Choose a separate callback executor so the callback can wait for a send worker.");
        }
    }

    /** @see CapacityRegistration#wakeUp() */
    @Override
    public void wakeUp() {
        synchronized (dispatcher.decisions) {
            if (state == State.CLOSED) {
                return;
            }
            wakeGeneration++;
            handler.wakeUp();
            inspect = true;
            refreshPool = true;
            if (state == State.PAUSED) {
                return;
            }
        }
        dispatcher.requestInspection();
    }

    /** @see CapacityRegistration#pause() */
    @Override
    public void pause() {
        synchronized (dispatcher.decisions) {
            if (state != State.ACTIVE) {
                return;
            }
            state = State.PAUSED;
            poolCheck = null;
            poolSignalled = false;
            // Keep each queued task charged to parallelism until its executor drains or rejects it.
            inFlight.forEach(CapacityInvocation::withdraw);
        }
        publishWithdrawals();
    }

    /** @see CapacityRegistration#resume() */
    @Override
    public void resume() {
        synchronized (dispatcher.decisions) {
            if (state != State.PAUSED) {
                return;
            }
            state = State.ACTIVE;
            inspect = true;
            handler.resume();
        }
        dispatcher.requestInspection();
    }

    /** @see CapacityRegistration#close() */
    @Override
    public void close() {
        final boolean finished;
        synchronized (dispatcher.decisions) {
            if (state == State.CLOSED) {
                return;
            }
            state = State.CLOSED;
            poolCheck = null;
            inFlight.removeIf(CapacityInvocation::detachUnlessRunning);
            handler = null;
            finished = inFlight.isEmpty();
        }
        publishWithdrawals();
        dispatcher.remove(this);
        if (finished) {
            drained.complete(null);
        }
    }

    /** @see CapacityRegistration#closeAsync() */
    @Override
    public CompletableFuture<Void> closeAsync() {
        close();
        return drained.copy();
    }

    private void publishWithdrawals() {
        if (dispatcher.admission != null) {
            dispatcher.admission.wakeWaiters();
            dispatcher.admission.publishChanges();
        }
    }

    /** The dispatcher supplies the gate's facts from this visit. Execute the handoff after unlocking. */
    @Nullable
    Runnable nextOffer(final long opening, final long poolChange, final long places) {
        assert Thread.holdsLock(dispatcher.decisions);
        if (state != State.ACTIVE || dispatcher.mailer.operations().isClosing()) {
            return null;
        }
        final boolean admissionChanged = mode.needsAdmission() && lastOpening != opening;
        final boolean poolChanged = mode.needsPool() && lastPoolChange != poolChange;
        lastOpening = opening;
        lastPoolChange = poolChange;
        handler.capacityChanged(admissionChanged, poolChanged);
        inspect |= admissionChanged || poolChanged;
        refreshPool |= poolChanged;
        poolSignalled |= poolChanged;
        return offerIfReady(places);
    }

    @Nullable
    private Runnable offerIfReady(final long places) {
        if (!inspect && poolCheck == null) {
            return null;
        }
        inspect = false;
        if (inFlight.size() >= parallelism || !handler.canRequestTurn(openingsForThisSource(places))) {
            return null;
        }
        if (mode.needsPool() && !poolHasRoom()) {
            return null;
        }
        final CapacityInvocation task = new CapacityInvocation(this, handler.offered());
        inFlight.add(task);
        inspect = inFlight.size() < parallelism;
        return () -> task.handOff(callbackExecutor);
    }

    private long openingsForThisSource(final long available) {
        long places = available;
        if (mode.isGrant()) {
            // Held places have already left the gate's free count. Only outstanding requests compete here.
            for (CapacityInvocation task : inFlight) {
                if (task.expectsOpening()) {
                    places--;
                }
            }
        }
        return places;
    }

    private boolean poolHasRoom() {
        if (poolCheck == null) {
            requestPoolCheck();
        }
        // Keep a useful positive answer even during continuous arrivals. A wake or pool
        // signal during the check earns another look if that check sees no room.
        if (poolCheck.answer() == CapacityDispatcher.PoolAnswer.UNAVAILABLE && refreshPool) {
            if (canUsePublishedRoom()) {
                poolCheck = null;
                return true;
            }
            requestPoolCheck();
        }
        if (poolCheck.answer() != CapacityDispatcher.PoolAnswer.AVAILABLE) {
            return false;
        }
        poolCheck = null;
        return true;
    }

    /** Bulk can take the only connection before every shared read. Give Orders a turn when
     * an eligible member has since published room. Its grant task still checks the live route. */
    private boolean canUsePublishedRoom() {
        return mode.isGrant() && poolSignalled && requireNonNull(poolCheck).hasPublishedRoom();
    }

    private void requestPoolCheck() {
        poolSignalled = false;
        refreshPool = false;
        poolCheck = dispatcher.requestPoolCheck();
    }

    boolean needsPool() {
        return mode.needsPool();
    }

    boolean needsAdmission() {
        return mode.needsAdmission();
    }

    /** An invocation checks that it is still active under the decision lock before reading the handler. */
    CapacityHandler handlerForActiveInvocation() {
        assert Thread.holdsLock(dispatcher.decisions);
        return requireNonNull(handler);
    }

    Object decisions() {
        return dispatcher.decisions;
    }

    long wakeGeneration() {
        return wakeGeneration;
    }

    long poolGeneration() {
        return lastPoolChange;
    }

    MailerImpl mailer() {
        return dispatcher.mailer;
    }

    @Nullable
    MailSendAdmission.Place reserveForCallback(final CapacityInvocation task) throws InterruptedException {
        return dispatcher.admission.reserveForCallback(task, grantExpiryNanos, dispatcher.mailer.operations().timers());
    }

    // A method reference or delegating executor can hide this dependency at registration time.
    boolean closeIfRunningOnSendWorker() {
        if (dispatcher.admission == null || !MailSendExecutor.isCurrentWorker(dispatcher.mailer.getOperationalConfig().getExecutorService())) {
            return false;
        }
        close();
        LOGGER.warn("Closed a capacity listener running on its own Mailer's send worker. "
                + "Register again using the default callback workers or a separate executor.");
        return true;
    }

    /**
     * Finish an offer once. The result, sibling withdrawals, grant and callback slot all become
     * visible together. The caller can log a failure after this method returns true.
     */
    boolean settle(final CapacityInvocation task, final Exit exit) {
        final boolean finished;
        final boolean report;
        synchronized (dispatcher.decisions) {
            // An executor can run the callback inline and throw after it has already started.
            if (exit == Exit.HANDOFF_REJECTED && !task.canRejectHandoff()) {
                return false;
            }
            if (!inFlight.remove(task)) {
                return false;
            }
            report = applyResult(task, exit);
            task.detach();
            finished = state == State.CLOSED && inFlight.isEmpty();
            inspect = state == State.ACTIVE;
        }
        publishWithdrawals();
        if (finished) {
            drained.complete(null);
        } else {
            dispatcher.requestInspection();
        }
        return report;
    }

    private boolean applyResult(final CapacityInvocation task, final Exit exit) {
        if (state == State.CLOSED || task.withdrawn()) {
            // A running handler retains its result even if it closed its own registration.
            return !task.withdrawn();
        }
        switch (exit) {
            case HANDOFF_REJECTED:
                handler.rejected(task.offeredAt());
                return true;
            case START_FAILED:
                if (task.waitingForPlace()) {
                    handler.rejected(task.offeredAt());
                    return true;
                }
                // Failed alarm installation also returns a place. Don't spin on that opening.
                return parkUntilWake(task);
            case POOL_UNREADABLE:
                if (task.canPark(wakeGeneration) && task.checkedPoolAt(lastPoolChange)) {
                    handler.waitForPoolChange();
                }
                return true;
            case EXPIRED:
                return parkUntilWake(task);
            case WAIT_FOR_WORK:
                parkUntilWake(task);
                return true;
            case DONE:
                return true;
            default:
                throw new AssertionError(exit);
        }
    }

    private boolean parkUntilWake(final CapacityInvocation task) {
        if (!task.canPark(wakeGeneration) || !handler.waitForWork()) {
            return false;
        }
        inFlight.forEach(CapacityInvocation::withdraw);
        return true;
    }
}
