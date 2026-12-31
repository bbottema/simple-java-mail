package org.simplejavamail.batch;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import testutil.execution.ShutdownViews;

import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class BatchShutdownContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reentrantViewsFollowExactlyOneLaunchAttempt(final boolean failFirst) throws Exception {
        final FutureTask<Void> exercise = new FutureTask<>(() -> {
            exerciseLaunch(failFirst);
            return null;
        });
        final Thread caller = new Thread(exercise, "standalone shutdown contract");
        caller.setDaemon(true);
        caller.start();
        exercise.get(12, SECONDS);
    }

    private void exerciseLaunch(final boolean failFirst) throws Exception {
        final var configuration = BatchTransportPoolConfiguration.builder().withCorePoolSize(0).withMaxPoolSize(1).build();
        final AtomicReference<BatchTransportExecutor<String>> owner = new AtomicReference<>();
        final AtomicReference<ShutdownViews> followers = new AtomicReference<>();
        final AtomicReference<Throwable> selfWait = new AtomicReference<>();
        final AtomicInteger launches = new AtomicInteger();
        final AtomicInteger cleanups = new AtomicInteger();
        final AssertionError unavailable = new AssertionError("controlled startup failure");
        final var pool = new BatchTransportExecutor<String>(configuration, Map.of(), null, 1, 0, task -> {
            if (launches.incrementAndGet() == 1) {
                followers.set(new ShutdownViews(owner.get()::shutdown));
                selfWait.set(catchThrowable(owner.get()::close));
                if (failFirst) { throw unavailable; }
            }
            new Thread(null, () -> {
                cleanups.incrementAndGet();
                task.run();
            }, "batch cleanup", 0, false).start();
        });
        owner.set(pool);
        final var attempt = pool.shutdown();
        assertThat(selfWait.get()).isInstanceOf(IllegalStateException.class);
        assertThat(pool.isShutdown()).isTrue();
        if (failFirst) {
            followers.get().verifyFailure(unavailable);
            assertThat(cleanups).hasValue(0);
            pool.shutdownNow().get(8, SECONDS);
            followers.get().verifyFailure(unavailable);
            assertThat(attempt).hasFailedWithThrowableThat().hasRootCause(unavailable);
        } else {
            followers.get().verifySuccess(attempt);
        }
        pool.close();
        assertThat(launches).hasValue(failFirst ? 2 : 1);
        assertThat(cleanups).hasValue(1);
    }
}
