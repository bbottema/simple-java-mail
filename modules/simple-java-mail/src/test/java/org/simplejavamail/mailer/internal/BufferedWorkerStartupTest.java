package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A buffered executor can return normally even though the thread factory supplied no worker. */
@Timeout(20)
class BufferedWorkerStartupTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBufferedCheckMustAcquireAWorkerOrCompleteWithFailure(final boolean rescue) throws Exception {
        final var executor = new MailSendExecutor(1, 0,
                new AsyncQueueConfig(1, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
        final var factory = executor.getThreadFactory();
        final var requests = new AtomicInteger();
        final var entries = new AtomicInteger();
        try {
            // Decline the JDK's first request and its second attempt after queueing.
            // Now the Mailer can still arrange a worker for the buffered check.
            executor.setThreadFactory(task -> requests.incrementAndGet() > 2 && rescue ? factory.newThread(task) : null);
            final var check = executor.submitConnectionCheck(entries::incrementAndGet);
            assertThat(check.isDone() || executor.getPoolSize() > 0)
                    .as("a pending connection check needs a worker").isTrue();
            if (rescue) {
                assertThat(await(check, "rescued connection check")).isOne();
                assertThat(entries).hasValue(1);
            } else {
                final var failure = await(check.handle((value, error) -> error), "failed worker start");
                assertThat(failure).isInstanceOfSatisfying(MailException.class,
                        error -> assertThat(error.getKind()).isEqualTo(MailFailureKind.CAPACITY));
                assertThat(entries).hasValue(0);
                assertThat(executor.admission.availablePlaces()).isEqualTo(2);
            }
            assertThat(executor.getQueue()).isEmpty();
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }
}
