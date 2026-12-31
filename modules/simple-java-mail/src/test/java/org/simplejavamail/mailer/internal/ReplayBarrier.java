package org.simplejavamail.mailer.internal;

import java.lang.management.ManagementFactory;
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

    /** The same monitor can guard capture, admission and return. Check the actual blocking frame as well as the owner. */
    static void awaitMonitor(final Thread caller, final Object monitor, final Class<?> owner, final String method)
            throws InterruptedException {
        awaitState(() -> blockedAtMonitor(caller, monitor, owner, method), owner.getSimpleName() + "." + method);
    }

    static boolean blockedAtMonitor(final Thread caller, final Object monitor, final Class<?> owner, final String method) {
        final var info = ManagementFactory.getThreadMXBean().getThreadInfo(caller.getId(), 1);
        if (info == null || info.getThreadState() != Thread.State.BLOCKED
                || info.getLockOwnerId() != Thread.currentThread().getId()
                || info.getLockInfo().getIdentityHashCode() != System.identityHashCode(monitor)) {
            return false;
        }
        final StackTraceElement[] frames = info.getStackTrace();
        return frames.length == 1 && frames[0].getClassName().equals(owner.getName())
                && frames[0].getMethodName().equals(method);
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
