package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.simplejavamail.internal.clisupport.CliExitCode;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.privateField;

/** Network workers may finish after application grace. Ownership survives even the total deadline. */
class DaemonShutdownNetworkTest {
    @TempDir Path root;

    @Test
    void applicationDrainInterruptsAtGraceWhileNetworkTimeRemains() throws Exception {
        checkApplicationWait(20, true);
        checkApplicationWait(30, false);
    }

    private static void checkApplicationWait(final long elapsedSeconds, final boolean canFinish) throws Exception {
        final var clock = new AtomicLong(Long.MAX_VALUE - SECONDS.toNanos(15));
        final var budget = DaemonShutdown.observing(DaemonShutdown.APPLICATION_GRACE,
                DaemonShutdown.TOTAL_TIMEOUT, clock::get, null, null);
        final var server = new DaemonServer("application-budget", null, budget);
        final var applications = privateField(server, "applications", ThreadPoolExecutor.class);
        final var drain = DaemonServer.class.getDeclaredMethod("drainApplicationRequests");
        drain.setAccessible(true);
        final var drained = new FutureTask<>(() -> drain.invoke(server));
        final var controller = new Thread(drained, "application-drain-test");
        final var release = new CountDownLatch(1);
        try {
            final Future<Boolean> worker = holdWorker(applications, release);
            budget.begin();
            clock.addAndGet(SECONDS.toNanos(elapsedSeconds));
            controller.start();
            final long start = System.nanoTime();
            while (!drained.isDone() && controller.getState() != Thread.State.TIMED_WAITING
                    && System.nanoTime() - start < SECONDS.toNanos(5)) {
                Thread.sleep(1);
            }
            assertThat(controller.getState() == Thread.State.TIMED_WAITING).as("grace wait at %s s", elapsedSeconds)
                    .isEqualTo(canFinish);
            if (canFinish) { release.countDown(); }
            drained.get(5, SECONDS);
            assertThat(worker.get(5, SECONDS)).as("command completed without interruption").isEqualTo(canFinish);
            assertThat(budget.remainingNanos()).isPositive();
        } finally {
            release.countDown();
            applications.shutdownNow();
            controller.join(SECONDS.toMillis(5));
        }
    }

    @Test
    void intakeKeepsItsRemainingBudget() throws Exception {
        checkNetworkWait(true);
    }

    @Test
    void executionRepliesKeepTheirRemainingBudget() throws Exception {
        checkNetworkWait(false);
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void pendingMailerCloseAloneRetainsInstanceAfterDeadline() throws Exception {
        final AtomicLong clock = new AtomicLong();
        final DaemonShutdown budget = DaemonShutdown.observing(DaemonShutdown.APPLICATION_GRACE,
                DaemonShutdown.TOTAL_TIMEOUT, clock::get, null, null);
        // Observe consecutive checks so probing the lock cannot race the first decision to return.
        final CountDownLatch checked = new CountDownLatch(2);
        final var pendingClose = new CompletableFuture<Void>() {
            @Override public boolean isDone() {
                final boolean complete = super.isDone();
                if (!complete) { checked.countDown(); }
                return complete;
            }
        };
        final var allowRetirement = new CompletableFuture<Void>();
        final var registry = mock(DaemonMailerRegistry.class);
        when(registry.closeAfterExecutorDrainAsync()).thenAnswer(call -> {
            allowRetirement.join();
            return pendingClose;
        });
        try (var daemon = new DaemonServerFixture(root, null, () -> {
            allowRetirement.complete(null);
            pendingClose.complete(null);
        }, budget, registry)) {
            assertThat(daemon.stop().category()).isEqualTo(CliExitCode.SUCCESS);
            for (String pool : new String[]{"applications", "connections", "executionReplies"}) {
                assertThat(privateField(daemon.server, pool, ThreadPoolExecutor.class).awaitTermination(5, SECONDS))
                        .as(pool).isTrue();
            }
            // Once the timed wait expires, only the Mailer can still keep the instance lock.
            clock.set(DaemonShutdown.TOTAL_TIMEOUT.toNanos());
            allowRetirement.complete(null);
            final boolean polling = checked.await(5, SECONDS);
            final var store = new DaemonStateStore(DaemonPaths.forInstance(daemon.discovery.instance()));
            try (var competing = store.tryLock()) {
                assertThat(competing).as("only the pending Mailer close holds the instance").isNull();
            }
            assertThat(polling).as("pending cleanup checked after the deadline").isTrue();
            pendingClose.complete(null);
            assertThat(daemon.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
            try (var replacement = store.tryLock()) {
                assertThat(replacement).isNotNull();
            }
        }
    }

    private static void checkNetworkWait(final boolean holdIntake) throws Exception {
        final AtomicLong clock = new AtomicLong();
        final DaemonShutdown budget = DaemonShutdown.observing(DaemonShutdown.APPLICATION_GRACE,
                DaemonShutdown.TOTAL_TIMEOUT, clock::get, null, null);
        final DaemonServer server = new DaemonServer("network-budget", null, budget);
        final var intake = privateField(server, "connections", ThreadPoolExecutor.class);
        final var replies = privateField(server, "executionReplies", ThreadPoolExecutor.class);
        // Isolate the same two production waits from listener startup, request IO and application cleanup.
        final Method drain = DaemonServer.class.getDeclaredMethod("drainNetworkWorkers");
        drain.setAccessible(true);
        final FutureTask<Object> drained = new FutureTask<>(() -> drain.invoke(server));
        final Thread controller = new Thread(drained, "network-drain-test");
        final CountDownLatch returnIntake = new CountDownLatch(1);
        final CountDownLatch returnReply = new CountDownLatch(1);
        try {
            final Future<Boolean> intakeResult = holdIntake ? holdWorker(intake, returnIntake) : null;
            final Future<Boolean> replyResult = holdWorker(replies, returnReply);
            intake.shutdown();
            replies.shutdown();
            budget.begin();
            clock.set(SECONDS.toNanos(30));
            controller.start();
            final long limit = System.nanoTime() + SECONDS.toNanos(5);
            while (controller.getState() != Thread.State.TIMED_WAITING && !drained.isDone() && System.nanoTime() < limit) {
                Thread.sleep(1);
            }
            assertThat(controller.getState()).as("network wait at the end of application grace")
                    .isEqualTo(Thread.State.TIMED_WAITING);
            if (holdIntake) {
                // Intake used the entire remainder. The subsequent reply wait must not reuse its old sample.
                clock.set(SECONDS.toNanos(60));
                returnIntake.countDown();
                assertThat(intakeResult.get(5, SECONDS)).isTrue();
            } else {
                returnReply.countDown();
            }
            drained.get(5, SECONDS);
            assertThat(replyResult.get(5, SECONDS)).as("reply worker returned without an interrupt").isEqualTo(!holdIntake);
        } finally {
            returnIntake.countDown();
            returnReply.countDown();
            intake.shutdownNow();
            replies.shutdownNow();
            controller.join(SECONDS.toMillis(5));
        }
    }

    private static Future<Boolean> holdWorker(final ThreadPoolExecutor pool, final CountDownLatch release) throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final Future<Boolean> result = pool.submit(() -> {
            entered.countDown();
            try {
                release.await();
                return true;
            } catch (InterruptedException stopped) {
                return false;
            }
        });
        assertThat(entered.await(5, SECONDS)).isTrue();
        return result;
    }
}
