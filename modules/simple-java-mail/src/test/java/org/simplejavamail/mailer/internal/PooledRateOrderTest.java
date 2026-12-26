package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The delayed invoice must yield to the next eligible sender on stop, retirement or another lost opening. */
@Timeout(25)
class PooledRateOrderTest {
    @ParameterizedTest
    @EnumSource(value = SharedPoolTurn.Change.class, mode = EnumSource.Mode.EXCLUDE, names = "NONE")
    void delayedBorrowerCanLosePriority(final SharedPoolTurn.Change change) throws Exception {
        new SharedPoolTurn().run(change, null);
    }
}
