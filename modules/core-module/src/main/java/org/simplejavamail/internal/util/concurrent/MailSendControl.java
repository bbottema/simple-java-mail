package org.simplejavamail.internal.util.concurrent;

import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static java.util.Objects.requireNonNull;

/**
 * Internal stop signal shared across queue, pool and transport boundaries. It never invokes application observers or completes futures.
 * Every resource registration is fenced before reuse; callback execution stays outside the signal's monitor.
 */
public final class MailSendControl implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(MailSendControl.class);
    private enum StopReason { CANCELLED, TIMED_OUT }

    private final ScheduledExecutorService watcher;
    private final boolean timed;
    private final List<Registration> registrations = new ArrayList<>();
    @Nullable private volatile StopReason stopReason;
    @Nullable private StopReason stopAtFailure;
    // Both final stop exceptions use identity equality. Weak keys keep a retained handle from retaining every cause.
    @Nullable private Set<MailSendException> issuedStops;
    private boolean failureRecorded;
    @Nullable private volatile Deadline deadline;
    private long pausedBudget;
    private int deadlinePauses;
    private boolean finished;

    public MailSendControl(@Nullable final Duration timeout, @NotNull final ScheduledExecutorService watcher) {
        this.watcher = requireNonNull(watcher, "watcher");
        timed = timeout != null;
        if (timeout != null) {
            final Deadline initial = new Deadline(System.nanoTime() + positiveTimeoutNanos(timeout));
            deadline = initial;
            scheduleAlarm(initial);
        }
    }

    /** Validates both Java configuration and parsed property values without overflowing deadline arithmetic. */
    public static long positiveTimeoutNanos(@NotNull final Duration timeout) {
        final long nanos;
        try {
            nanos = requireNonNull(timeout, "timeout").toNanos();
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Mail-send timeout is too large", overflow);
        }
        if (nanos <= 0) {
            throw new IllegalArgumentException("Mail-send timeout must be positive");
        }
        return nanos;
    }

    public void requestCancellation() {
        requestStop(StopReason.CANCELLED);
    }

    /** Remaining budget for acquisition/admission. Disabled or paused deadlines impose no additional wait limit. */
    public long remainingNanos() {
        final Deadline current = deadline;
        return current == null ? Long.MAX_VALUE : current.remainingNanos();
    }

    public boolean isStopRequested() {
        return stopReason != null;
    }

    public boolean isDeadlineEnabled() {
        return timed;
    }

    /** Checks elapsed time as well as the signal, so a busy scheduler cannot admit work after its budget expired. */
    public void checkStopped() {
        if (remainingNanos() == 0) {
            requestStop(StopReason.TIMED_OUT);
        }
        if (stopReason != null) {
            throw stoppedFailure(null);
        }
    }

    /** Register only short control actions, such as waking a claimant or closing a captured socket. */
    @NotNull
    public Registration onStop(@NotNull final Runnable action) {
        final Registration registration = new Registration(requireNonNull(action, "action"));
        final boolean stopped;
        synchronized (this) {
            if (finished) {
                registration.closed = true;
                return registration;
            }
            registrations.add(registration);
            stopped = stopReason != null;
        }
        if (stopped) {
            registration.fire();
        }
        return registration;
    }

    /** A failure before submission supplies no receipt, even when it came from another mail operation. */
    @NotNull
    public RuntimeException translateFailure(@NotNull final RuntimeException failure) {
        return translateFailure(failure, null);
    }

    /** For a failure already established as this send's own result, such as a refusal pending retry. */
    @NotNull
    public RuntimeException translateKnownFailure(@NotNull final RuntimeException failure) {
        return translateFailure(failure, receiptOf(failure));
    }

    /** A callback can propagate a different email's failure. Keep the cause, but use only this send's receipt on a new stop exception. */
    @NotNull
    public RuntimeException translateFailure(@NotNull final RuntimeException failure, @Nullable final MailSubmissionReceipt receipt) {
        if (remainingNanos() == 0) {
            requestStop(StopReason.TIMED_OUT);
        }
        synchronized (this) {
            freezeFailure();
            // A stop request does not turn application callback failures or programming errors into library-owned failures.
            if (!(failure instanceof MailException) || stopAtFailure == null || ownsStop(failure)) {
                return failure;
            }
            return stoppedFailure(stopAtFailure, failure, receipt);
        }
    }

    /**
     * Decide stop versus failure at the same instant the operation retires a turn. A later
     * translation can then attach evidence without changing the winner or running callbacks here.
     * @return whether the stop preceded the failure
     */
    public synchronized boolean freezeFailure() {
        if (!failureRecorded) {
            stopAtFailure = stopReason == null && remainingNanos() == 0 ? StopReason.TIMED_OUT : stopReason;
            failureRecorded = true;
        }
        return stopAtFailure != null;
    }

    @NotNull
    public RuntimeException stoppedFailure(@Nullable final Throwable cause) {
        if (stopReason == null) {
            throw new IllegalStateException("No mail-send stop was requested");
        }
        return stoppedFailure(stopReason, cause, receiptOf(cause));
    }

    @Nullable
    private static MailSubmissionReceipt receiptOf(@Nullable final Throwable cause) {
        return cause instanceof MailException ? ((MailException) cause).getSubmissionReceipt().orElse(null) : null;
    }

    private boolean ownsStop(final RuntimeException failure) {
        return issuedStops != null && (failure instanceof MailSendCancelledException || failure instanceof MailSendTimeoutException)
                && issuedStops.contains(failure);
    }

    private synchronized RuntimeException stoppedFailure(final StopReason reason, @Nullable final Throwable cause,
            @Nullable final MailSubmissionReceipt receipt) {
        final MailSendException stopped = reason == StopReason.TIMED_OUT
                ? new MailSendTimeoutException(cause, receipt) : new MailSendCancelledException(cause, receipt);
        if (issuedStops == null) {
            issuedStops = Collections.newSetFromMap(new WeakHashMap<>());
        }
        issuedStops.add(stopped);
        return stopped;
    }

    /** Observer handoff/execution is outside the send budget, including between emails of a simple batch. */
    @NotNull
    public DeadlinePause pauseDeadline() {
        final boolean expired;
        final ScheduledFuture<?> old;
        synchronized (this) {
            old = detachAlarm();
            if (deadline != null) {
                pausedBudget = deadline.remainingNanos();
                deadline = null;
            }
            expired = timed && !finished && deadlinePauses == 0 && pausedBudget == 0;
            deadlinePauses++;
        }
        cancelAlarm(old);
        if (expired) {
            requestStop(StopReason.TIMED_OUT);
        }
        return new DeadlinePause();
    }

    private void resumeDeadline() {
        final Deadline next;
        synchronized (this) {
            if (--deadlinePauses != 0 || !timed || finished || stopReason != null) {
                return;
            }
            next = new Deadline(System.nanoTime() + pausedBudget);
            deadline = next;
        }
        scheduleAlarm(next);
    }

    // Admission may inspect the immutable time bound while holding its own lock. Each resume
    // publishes a fresh identity, so an alarm that was already running cannot affect a new budget.
    private static final class Deadline {
        private final long expiresAt;
        @Nullable private ScheduledFuture<?> alarm;

        private Deadline(final long expiresAt) { this.expiresAt = expiresAt; }
        private long remainingNanos() { return Math.max(0, expiresAt - System.nanoTime()); }
    }

    private void scheduleAlarm(final Deadline expected) {
        final ScheduledFuture<?> scheduled = watcher.schedule(() -> expire(expected), expected.remainingNanos(), TimeUnit.NANOSECONDS);
        synchronized (this) {
            if (deadline == expected && !finished && stopReason == null) {
                expected.alarm = scheduled;
                return;
            }
        }
        scheduled.cancel(false);
    }

    private void expire(final Deadline expected) {
        final List<Registration> pending;
        final Deadline next;
        synchronized (this) {
            if (deadline != expected || finished || stopReason != null) {
                return;
            }
            if (expected.remainingNanos() > 0) {
                next = new Deadline(expected.expiresAt);
                deadline = next;
                pending = null;
            } else {
                next = null;
                stopReason = StopReason.TIMED_OUT;
                pending = new ArrayList<>(registrations);
            }
        }
        if (next != null) {
            scheduleAlarm(next);
        } else {
            pending.forEach(Registration::fire);
        }
    }

    private void requestStop(final StopReason reason) {
        final List<Registration> pending;
        final ScheduledFuture<?> old;
        synchronized (this) {
            if (finished || stopReason != null) {
                return;
            }
            stopReason = stopAtFailure != null ? stopAtFailure : reason;
            old = detachAlarm();
            pending = new ArrayList<>(registrations);
        }
        cancelAlarm(old);
        pending.forEach(Registration::fire);
    }

    @Nullable
    private ScheduledFuture<?> detachAlarm() {
        if (deadline == null) {
            return null;
        }
        final ScheduledFuture<?> old = deadline.alarm;
        deadline.alarm = null;
        return old;
    }

    private static void cancelAlarm(@Nullable final ScheduledFuture<?> old) {
        if (old != null) {
            old.cancel(false);
        }
    }

    /** Retire deadline and resource callbacks before observer notification or operation completion. */
    @Override
    public void close() {
        final List<Registration> pending;
        final ScheduledFuture<?> old;
        synchronized (this) {
            if (finished) {
                return;
            }
            finished = true;
            old = detachAlarm();
            pending = new ArrayList<>(registrations);
        }
        cancelAlarm(old);
        pending.forEach(Registration::close);
    }

    /** Closing waits for any already-running action, preventing a stale action from escaping into the next lease generation. */
    public final class Registration implements AutoCloseable {
        private final Runnable action;
        private boolean closed;
        @Nullable private Thread executingThread;

        private Registration(final Runnable action) {
            this.action = action;
        }

        private void fire() {
            synchronized (this) {
                if (closed || executingThread != null) {
                    return;
                }
                executingThread = Thread.currentThread();
            }
            try {
                action.run();
            } catch (RuntimeException failure) {
                LOGGER.warn("Mail-send stop action failed", failure);
            } finally {
                synchronized (this) {
                    executingThread = null;
                    notifyAll();
                }
            }
        }

        @Override
        public void close() {
            boolean interrupted = false;
            synchronized (this) {
                closed = true;
                while (executingThread != null && executingThread != Thread.currentThread()) {
                    try {
                        wait();
                    } catch (InterruptedException interruption) {
                        interrupted = true;
                    }
                }
            }
            synchronized (MailSendControl.this) {
                registrations.remove(this);
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public final class DeadlinePause implements AutoCloseable {
        private boolean closed;

        private DeadlinePause() {
        }

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                resumeDeadline();
            }
        }
    }
}
