package org.simplejavamail.mailer.internal;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

import static java.util.concurrent.TimeUnit.SECONDS;

/** A timeout diagnoses a missing barrier. Elapsed time never decides who won a race. */
final class ReplayBarrier {
    private ReplayBarrier() {
    }

    static void await(final CountDownLatch latch, final String barrier) {
        try {
            if (!latch.await(8, SECONDS)) {
                throw timeout(barrier);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted at " + barrier, interrupted);
        }
    }

    static <T> T await(final Future<T> result, final String barrier) throws Exception {
        try {
            return result.get(8, SECONDS);
        } catch (TimeoutException stalled) {
            throw timeout(barrier);
        }
    }

    static void awaitTermination(final ExecutorService executor) {
        try {
            if (!executor.awaitTermination(8, SECONDS)) {
                throw timeout("executor termination");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted during executor shutdown", interrupted);
        }
    }

    static boolean waitingInClose(final Thread thread) {
        return thread.getState() == Thread.State.WAITING && Arrays.stream(thread.getStackTrace())
                .anyMatch(frame -> frame.getMethodName().equals("close") && frame.getClassName().equals(MailerImpl.class.getName()));
    }

    static void awaitState(final BooleanSupplier reached, final String barrier) throws InterruptedException {
        final long limit = System.nanoTime() + SECONDS.toNanos(8);
        while (!reached.getAsBoolean()) {
            if (System.nanoTime() - limit >= 0) {
                throw timeout(barrier);
            }
            Thread.sleep(1);
        }
    }

    static AssertionError timeout(final String barrier) {
        return new AssertionError("Replay barrier timed out at " + barrier);
    }
}
