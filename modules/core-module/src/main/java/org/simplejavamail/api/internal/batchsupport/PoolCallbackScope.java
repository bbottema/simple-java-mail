package org.simplejavamail.api.internal.batchsupport;

import org.jetbrains.annotations.ApiStatus;

/**
 * Marks a thread doing physical work for a pool. A callback can start a different Mailer's
 * shutdown and only later discover that its own worker is needed to finish it.
 * This marker conveys no admission rights and retains no application objects.
 * @hidden
 */
@ApiStatus.Internal
public final class PoolCallbackScope implements AutoCloseable {
    private static final ThreadLocal<Boolean> ACTIVE = new ThreadLocal<>();
    private static final PoolCallbackScope OUTERMOST = new PoolCallbackScope(true);
    private static final PoolCallbackScope NESTED = new PoolCallbackScope(false);

    private final boolean removeOnExit;

    private PoolCallbackScope(final boolean removeOnExit) {
        this.removeOnExit = removeOnExit;
    }

    /** Always close on the entering thread, including after a nested call fails. */
    public static PoolCallbackScope enter() {
        if (isActive()) {
            return NESTED;
        }
        ACTIVE.set(Boolean.TRUE);
        return OUTERMOST;
    }

    public static boolean isActive() {
        return ACTIVE.get() != null;
    }

    /** Abort can be requested on a different thread from the one that acquired the connection. */
    public static Runnable protect(final Runnable action) {
        return () -> {
            try (PoolCallbackScope ignored = enter()) {
                action.run();
            }
        };
    }

    @Override
    public void close() {
        if (removeOnExit) {
            ACTIVE.remove();
        }
    }
}
