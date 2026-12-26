package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.MailSendRejectedException;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold a worker so the gate sees both requests before deciding who gets the place. */
final class FifoReplay {
    private final MailSendAdmission gate = new MailSendAdmission(1, 0, MailSendRejectedException::new);
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1);
    private final LinkedBlockingQueue<String> winners = new LinkedBlockingQueue<>();
    private final AtomicBoolean interested = new AtomicBoolean(true);
    private Future<MailSendAdmission.Place> listener;
    private Future<MailSendAdmission.Place> direct;
    private MailSendAdmission.Place winner;

    static void run(final ExecutionScenario scenario) throws Exception {
        new FifoReplay().execute(scenario);
    }

    private void execute(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try {
            for (String input : scenario.inputs) {
                apply(input, replay);
            }
            replay.finish();
            assertThat(winners).isEmpty();
            assertThat(gate.availablePlaces()).isOne();
        } finally {
            gate.stop();
            workers.shutdownNow();
            timers.shutdownNow();
            ReplayBarrier.awaitTermination(workers);
            ReplayBarrier.awaitTermination(timers);
        }
    }

    private void apply(final String input, final ExecutionScenario.Replay replay) throws Exception {
        switch (input) {
            case "occupy":
                gate.admitTask(0, false, null);
                break;
            case "queue-listener":
                listener = enqueue("listener");
                break;
            case "queue-direct":
                direct = enqueue("direct");
                break;
            case "withdraw":
                interested.set(false);
                gate.wakeWaiters();
                assertThat(await(listener, "withdraw listener")).isNull();
                break;
            case "release-worker":
                gate.leftExecutor(() -> { });
                observeWinner(replay, "first");
                break;
            case "release-first":
                winner.close();
                observeWinner(replay, "second");
                break;
            case "release-last":
                winner.close();
                replay.observe("released", gate.reservedCount() == 0 ? "free" : "held");
                break;
            default:
                throw new AssertionError("Unknown FIFO action " + input);
        }
    }

    private Future<MailSendAdmission.Place> enqueue(final String actor) {
        final var queued = new CountDownLatch(1);
        final var task = workers.submit(() -> {
            // Both callers use the same FIFO. While the worker is occupied the gate
            // checks continued interest only after joining. The listener can withdraw.
            final var place = gate.reserve(SECONDS.toNanos(30), 0, timers, () -> {
                queued.countDown();
                return actor.equals("direct") || interested.get();
            });
            if (place != null) {
                winners.add(actor);
            }
            return place;
        });
        await(queued, actor + " entered FIFO");
        return task;
    }

    private void observeWinner(final ExecutionScenario.Replay replay, final String checkpoint) throws Exception {
        final String actor = winners.poll(8, SECONDS);
        if (actor == null) {
            throw ReplayBarrier.timeout("FIFO " + checkpoint);
        }
        replay.observe(checkpoint, actor);
        winner = await(actor.equals("direct") ? direct : listener, "winning reservation");
        assertThat(winner.isHeld()).isTrue();
        assertThat(gate.reservedCount()).isOne();
    }
}
