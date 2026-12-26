package org.simplejavamail.mailer.internal;

import org.jetbrains.annotations.Nullable;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.Objects.requireNonNull;

/** One worker chooses the next registration. It passes that job on before running a callback. */
final class CapacityDispatcher implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(CapacityDispatcher.class);
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    static final int MAX_CALLBACK_WORKERS = 10;

    enum PoolAnswer { PENDING, AVAILABLE, UNAVAILABLE }
    enum Inspection { IDLE, REQUESTED, INSPECTING }

    // Every registration on this dispatcher must decide under the same gate, including grant withdrawal.
    final MailerImpl mailer;
    @Nullable final MailSendAdmission admission;
    final Object decisions;
    private final ArrayDeque<CapacityRegistrationImpl> registrations = new ArrayDeque<>();
    // A full gate can stop the admission rotation while the scan still visits pool notifications.
    private final ArrayDeque<CapacityRegistrationImpl> admissionOrder = new ArrayDeque<>();
    private final AtomicReference<Inspection> inspection = new AtomicReference<>(Inspection.IDLE);
    private final AtomicInteger occupied = new AtomicInteger();
    private final AtomicLong poolChanges = new AtomicLong();
    @Nullable private PoolCapacityWatch watch;
    private int poolListeners;
    private int poolGrantListeners;
    @Nullable private PoolCheck pending;
    @Nullable private PoolCheck running;
    private volatile ThreadPoolExecutor workers;
    private volatile boolean closed;

    CapacityDispatcher(final MailerImpl mailer) {
        this.mailer = mailer;
        admission = mailer.ownsMailSendExecutor() ? mailer.requireAdmission() : null;
        decisions = admission == null ? this : admission;
    }

    CapacityListenerBuilder builder() {
        checkOpen();
        return new CapacityListenerBuilderImpl(this);
    }

    CapacityRegistration register(final CapacityListenerBuilder options, final boolean paused) {
        checkOpen();
        final CapacityRegistrationImpl registration = new CapacityRegistrationImpl(this, options, paused);
        synchronized (decisions) {
            checkOpen();
            startDispatchIfNeeded();
            if (registrations.isEmpty() && admission != null) {
                admission.onOpening(this::requestInspection);
            }
            if (registration.needsPool()) {
                subscribeToPool(registration);
            }
            // Publish only after every future opening can reach this registration.
            registrations.addLast(registration);
            if (registration.needsAdmission()) {
                admissionOrder.addLast(registration);
            }
        }
        if (!paused) {
            requestInspection();
        }
        return registration;
    }

    private void subscribeToPool(final CapacityRegistrationImpl registration) {
        assert Thread.holdsLock(decisions);
        if (++poolListeners == 1) {
            watch = new PoolCapacityWatch(mailer, this::poolCapacityChanged);
        }
        // Any sibling can cause the shared inspection that observes a busy route.
        if (registration.needsAdmission() && ++poolGrantListeners == 1) {
            requireNonNull(watch).followBusyMembers();
        }
    }

    private void checkOpen() {
        if (closed || mailer.operations().isClosing()) {
            throw new IllegalStateException("This Mailer is closing. Register capacity callbacks on a running Mailer.");
        }
    }

    private void startDispatchIfNeeded() {
        if (workers != null) {
            return;
        }
        // Only one inspection can wait in this executor. Demand stays with the registrations.
        workers = new ThreadPoolExecutor(1, MAX_CALLBACK_WORKERS, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(1), mailer.operations().serviceThreads(
                        () -> "sjm-capacity-" + THREAD_SEQUENCE.incrementAndGet()));
        workers.allowCoreThreadTimeOut(true);
    }

    private void poolCapacityChanged() {
        poolChanges.incrementAndGet();
        requestInspection();
    }

    void requestInspection() {
        // Only the first request posts work. An inspector already reading the registrations
        // will see REQUESTED if it tries to go idle after passing the changed source.
        if (!closed && inspection.getAndSet(Inspection.REQUESTED) == Inspection.IDLE) {
            scheduleInspection();
        }
    }

    private void scheduleInspection() {
        try {
            // ThreadPoolExecutor starts a new core worker on every execute until it reaches the
            // configured size, even if workers are idle. Allow one inspector beside occupied offers.
            final int needed = Math.min(MAX_CALLBACK_WORKERS, occupied.get() + 1);
            if (workers.getCorePoolSize() != needed) {
                workers.setCorePoolSize(needed);
            }
            workers.execute(this::offerNext);
        } catch (RejectedExecutionException stopped) {
            inspection.set(Inspection.IDLE);
            if (!workers.isShutdown()) {
                throw stopped;
            }
        }
    }

    private void offerNext() {
        inspection.set(Inspection.INSPECTING);
        final Runnable offer = nextOffer();
        if (offer == null) {
            if (!inspection.compareAndSet(Inspection.INSPECTING, Inspection.IDLE) && !closed) {
                scheduleInspection();
            }
            return;
        }
        // Pass the cursor on before entering application code. A slow executor or callback can
        // occupy this worker without keeping a ready peer from using the next one.
        occupied.incrementAndGet();
        try {
            if (!closed) {
                inspection.set(Inspection.REQUESTED);
                scheduleInspection();
            }
            offer.run();
        } finally {
            occupied.decrementAndGet();
        }
    }

    @Nullable
    private Runnable nextOffer() {
        try {
            return inspectRound();
        } finally {
            if (admission != null) {
                admission.publishChanges();
            }
        }
    }

    @Nullable
    private Runnable inspectRound() {
        final int count;
        synchronized (decisions) {
            final PoolCheck check = nextPoolCheck();
            if (check != null) {
                return check;
            }
            count = registrations.size();
        }
        // Give each source one decision. Release the gate between sources, including empty ones.
        for (int checked = 0; checked < count; checked++) {
            final Runnable offer = inspectNext();
            if (offer != null) {
                return offer;
            }
        }
        synchronized (decisions) {
            return nextPoolCheck();
        }
    }

    @Nullable
    Runnable inspectNext() {
        synchronized (decisions) {
            final CapacityRegistrationImpl registration = registrations.pollFirst();
            if (registration == null) {
                return null;
            }
            registrations.addLast(registration);
            if (!registration.needsAdmission()) {
                return registration.nextOffer(0, poolChanges.get(), 0);
            }
            return inspectAdmission(requireNonNull(admission));
        }
    }

    /**
     * Visiting an admission listener while the gate is full spends no turn. Removing it passes
     * that turn to its original successor, even if the notification scan has already passed both.
     */
    @Nullable
    private Runnable inspectAdmission(final MailSendAdmission gate) {
        assert Thread.holdsLock(decisions);
        final long places = gate.placesForOffers();
        if (places == 0) {
            return null;
        }
        final CapacityRegistrationImpl next = admissionOrder.removeFirst();
        admissionOrder.addLast(next);
        return next.nextOffer(gate.openingSequence(), poolChanges.get(), places);
    }

    PoolCheck requestPoolCheck() {
        assert Thread.holdsLock(decisions);
        if (pending == null) {
            pending = new PoolCheck(requireNonNull(watch));
        }
        return pending;
    }

    /** Inspecting the actual SMTP route happens on a worker, outside the decision lock. */
    @Nullable
    private PoolCheck nextPoolCheck() {
        if (running != null || pending == null) {
            return null;
        }
        running = pending;
        pending = null;
        return running;
    }

    /** A later signal can require a second look if this one finds no room. */
    final class PoolCheck implements Runnable {
        private final PoolCapacityWatch observed;
        private PoolAnswer answer = PoolAnswer.PENDING;

        private PoolCheck(final PoolCapacityWatch observed) {
            this.observed = observed;
        }

        boolean hasPublishedRoom() {
            assert Thread.holdsLock(decisions);
            return observed.hasPublishedRoom();
        }

        PoolAnswer answer() {
            assert Thread.holdsLock(decisions);
            return answer;
        }

        @Override
        public void run() {
            boolean room = false;
            try {
                room = observed.refreshAndCheckCapacity();
            } catch (RuntimeException failure) {
                if (finish(false)) {
                    LOGGER.warn("Could not check the SMTP pool. Wake the registration to try again.", failure);
                }
                return;
            } catch (Error failure) {
                finish(false);
                throw failure;
            }
            finish(room);
        }

        private boolean finish(final boolean room) {
            synchronized (decisions) {
                if (running != this) {
                    return false;
                }
                answer = room ? PoolAnswer.AVAILABLE : PoolAnswer.UNAVAILABLE;
                running = null;
            }
            requestInspection();
            return !closed;
        }
    }

    void remove(final CapacityRegistrationImpl registration) {
        PoolCapacityWatch retired = null;
        synchronized (decisions) {
            if (!registrations.remove(registration)) {
                return;
            }
            if (registration.needsAdmission()) {
                admissionOrder.remove(registration);
            }
            if (registrations.isEmpty() && admission != null) {
                admission.onOpening(null);
            }
            if (registration.needsPool()) {
                if (registration.needsAdmission() && --poolGrantListeners == 0) {
                    requireNonNull(watch).forgetBusyMembers();
                }
                if (--poolListeners == 0) {
                    retired = watch;
                    watch = null;
                    pending = null;
                    running = null;
                }
            }
        }
        if (retired != null) {
            retired.close();
        }
    }

    @Override
    public void close() {
        final CapacityRegistrationImpl[] retiring;
        synchronized (decisions) {
            closed = true;
            retiring = registrations.toArray(new CapacityRegistrationImpl[0]);
        }
        for (CapacityRegistrationImpl registration : retiring) {
            registration.close();
        }
        if (workers != null) {
            workers.shutdown();
        }
    }
}
