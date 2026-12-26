package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.MailSendRejectedException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.MINUTES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN;
import static org.simplejavamail.api.mailer.AsyncQueueRejectionReason.RESERVATION_EXPIRED;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Drive a real timed reservation. The scheduler decides only when and how to reply. */
final class AlarmReplay implements AutoCloseable {
    private static final long EXPIRY = MINUTES.toNanos(1);

    private final AtomicLong clock = new AtomicLong();
    private final MailSendAdmission admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
    private final PausedAlarm timer = new PausedAlarm();
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private Future<MailSendAdmission.Place> request;
    private MailSendAdmission.Place place;
    private Future<MailSendAdmission.Place> waiting;

    void run(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        for (String input : scenario.inputs) {
            switch (input) {
                case "queue-timed":
                    queueBeforeGrant();
                    replay.observe("waiting", reservation());
                    break;
                case "request":
                    request = workers.submit(() -> admission.reserve(0, EXPIRY, timer, () -> true));
                    await(timer.installing, "scheduler request");
                    replay.observe("installing", reservation());
                    break;
                case "shutdown":
                    shutDown();
                    replay.observe("closed", balance());
                    break;
                case "reject":
                    timer.reject();
                    observeRejection(replay);
                    break;
                case "race-reject":
                    raceShutdownWithRejection(replay);
                    break;
                case "install":
                    timer.install();
                    place = await(request, "alarm installation");
                    replay.observe("installed", alarmState());
                    break;
                case "expire":
                    expire(replay);
                    break;
                default:
                    throw new AssertionError("Unknown timer action " + input);
            }
        }
        replay.finish();
        assertThat(admission.reservedCount()).isZero();
        assertThat(admission.isClosed()).isTrue();
    }

    private void queueBeforeGrant() throws Exception {
        // Java can join and win immediately. Occupy the worker to expose the waiting interval.
        admission.admitTask(0, false, null);
        final var queued = new CountDownLatch(1);
        waiting = workers.submit(() -> admission.reserve(EXPIRY, EXPIRY, timer, () -> {
            queued.countDown();
            return true;
        }));
        await(queued, "timed reservation queued");
    }

    private void shutDown() throws Exception {
        admission.beginDraining();
        if (waiting != null) {
            assertThatThrownBy(() -> await(waiting, "waiting request rejected")).cause()
                    .isInstanceOfSatisfying(MailSendRejectedException.class,
                            failure -> assertThat(failure.getReason()).isEqualTo(EXECUTOR_SHUT_DOWN));
            admission.leftExecutor(() -> { });
        }
        if (request == null) {
            assertThatThrownBy(() -> admission.reserve(0, EXPIRY, timer, () -> true))
                    .isInstanceOfSatisfying(MailSendRejectedException.class,
                            failure -> assertThat(failure.getReason()).isEqualTo(EXECUTOR_SHUT_DOWN));
            assertThat(timer.installing.getCount()).isOne();
        } else if (place != null) {
            assertThat(timer.detached()).isTrue();
        }
    }

    private void raceShutdownWithRejection(final ExecutionScenario.Replay replay) throws Exception {
        final var race = new CountDownLatch(1);
        final var shutdown = workers.submit(() -> {
            await(race, "start drain");
            // Sample and drain as one gate decision. The scheduler throwing does not tell
            // us whether admission has already handled the rejection and freed the place.
            synchronized (admission) {
                final boolean revoking = admission.reservedCount() == 1;
                admission.beginDraining();
                return revoking;
            }
        });
        race.countDown();
        timer.reject();
        replay.observe("decision", await(shutdown, "drain") ? "revoked" : "released");
        observeRejection(replay);
    }

    private void observeRejection(final ExecutionScenario.Replay replay) throws Exception {
        try {
            await(request, "scheduler rejection");
            throw new AssertionError("A rejected alarm produced a reservation");
        } catch (ExecutionException failed) {
            final Throwable cause = failed.getCause();
            if (cause == timer.refusal) {
                replay.observe("rejection", "scheduler-rejected");
            } else if (cause instanceof MailSendRejectedException) {
                replay.observe("rejection", "mailer-closed");
                assertThat(((MailSendRejectedException) cause).getReason()).isEqualTo(EXECUTOR_SHUT_DOWN);
                assertThat(cause.getSuppressed()).containsExactly(timer.refusal);
            } else {
                throw failed;
            }
        }
        replay.observe("settled", balance());
        assertThat(admission.hasCapacity()).isEqualTo(!admission.isClosed());
    }

    private void expire(final ExecutionScenario.Replay replay) throws Exception {
        clock.set(EXPIRY);
        timer.fire();
        replay.observe("expired", alarmState());
        // A late invocation of the old alarm must leave its successor alone.
        try (var next = admission.reserve(0, 0, timer, () -> true)) {
            timer.fire();
            assertThat(next.isHeld()).isTrue();
            assertThatThrownBy(place::consume)
                    .isInstanceOfSatisfying(MailSendRejectedException.class,
                            failure -> assertThat(failure.getReason()).isEqualTo(RESERVATION_EXPIRED));
        }
    }

    private String reservation() {
        final int count = admission.reservedCount();
        assertThat(count).isBetween(0, 1);
        return count == 0 ? "free" : "held";
    }

    private String balance() {
        return (admission.isClosed() ? "draining/" : "open/") + reservation();
    }

    private String alarmState() {
        return (timer.detached() ? "detached/" : "armed/") + reservation();
    }

    @Override public void close() {
        timer.install();
        admission.stop();
        workers.shutdownNow();
        timer.shutdownNow();
        ReplayBarrier.awaitTermination(workers);
        ReplayBarrier.awaitTermination(timer);
    }
}
