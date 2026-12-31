package org.simplejavamail.api.internal.batchsupport;

import org.jetbrains.annotations.ApiStatus;

/**
 * A diagnostic can need the very connection its caller has to return. Count the pooled connections
 * held on this thread, including a batch's replacement while the earlier connection is being returned.
 * The two can leave in either order. The count retains no Mailer, callback or transport.
 *
 * @see PoolCallbackScope
 * @hidden
 */
@ApiStatus.Internal
public final class PoolLeaseScope {
    private static final ThreadLocal<Integer> HELD = new ThreadLocal<>();

    private PoolLeaseScope() { }

    public static boolean isActive() {
        return HELD.get() != null;
    }

    /** The borrowing thread owns handback, even if a different thread requests cancellation. */
    public static void acquired() {
        final Integer count = HELD.get();
        HELD.set(count == null ? 1 : count + 1);
    }

    /** Call on the borrowing thread in a finally block after release or invalidation. */
    public static void returned() {
        final int count = HELD.get();
        if (count == 1) {
            HELD.remove();
        } else {
            HELD.set(count - 1);
        }
    }
}
