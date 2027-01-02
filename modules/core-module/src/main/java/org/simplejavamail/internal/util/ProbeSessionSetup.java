package org.simplejavamail.internal.util;

import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;

/** Tracks the managed adapter's intentional changes to one private probe Session. */
@ApiStatus.Internal
public interface ProbeSessionSetup {
    /** A replacement may decorate only the original object selected for this inspection. */
    void replacing(String property, @Nullable Object original, Object replacement);

    /** Check the completed settings after the provider has installed its diagnostic hooks. */
    void verifySetup();

    /** The managed adapter failed before it could issue any SMTP commands. */
    final class Failure extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        public Failure(Throwable cause) {
            super("Could not prepare the dedicated probe transport.", cause);
        }
    }
}
