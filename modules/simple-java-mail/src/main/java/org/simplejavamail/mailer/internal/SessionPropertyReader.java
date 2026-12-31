package org.simplejavamail.mailer.internal;

import java.util.function.Supplier;

/**
 * A caller's Properties can run code on every lookup, even when we fall back to an inherited value.
 * A probe records interruption around each call. Normal configuration checks read the same values directly.
 */
@FunctionalInterface
interface SessionPropertyReader {
    SessionPropertyReader DIRECT = Supplier::get;

    <T> T read(Supplier<T> lookup);

    default void run(final Runnable operation) {
        read(() -> {
            operation.run();
            return null;
        });
    }
}
