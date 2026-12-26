package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Can an old pool reply return a place that already belongs to the next caller? */
@Timeout(30)
class DirectPoolClaimTest {
    private enum Reply { ROOM, FULL, FAILURE }

    @ParameterizedTest
    @EnumSource(Reply.class)
    @SuppressWarnings("try") // Hold the successor from expiry through the late reply.
    void lateRecheckCannotSpendOrReturnTheSuccessorsPlace(final Reply reply) throws Exception {
        final var now = new AtomicLong();
        final var admission = new MailSendAdmission(1, 0, MailSendRejectedException::new, now::get);
        final var operations = new MailSendOperations(mock(OperationalConfig.class));
        final var mailer = mock(MailerImpl.class);
        final var capacity = mock(Mailer.Capacity.class);
        when(mailer.operations()).thenReturn(operations);
        when(mailer.requireAdmission()).thenReturn(admission);
        when(mailer.supportsPoolCapacity()).thenReturn(true);
        when(mailer.capacity()).thenReturn(capacity);

        final var checking = new CountDownLatch(1);
        final var answer = new CountDownLatch(1);
        final var failure = new IllegalStateException("Pool unavailable during recheck");
        when(capacity.hasPoolCapacity()).thenReturn(true).thenAnswer(call -> {
            checking.countDown();
            await(answer, "late pool reply");
            if (reply == Reply.FAILURE) {
                throw failure;
            }
            return reply == Reply.ROOM;
        });

        final var caller = Executors.newSingleThreadExecutor();
        final var expiry = Duration.ofHours(1);
        final var competitor = new SendReservationBuilderImpl(mailer);
        try {
            final var pending = caller.submit(new SendReservationBuilderImpl(mailer).withExpiry(expiry)::reserveIfPoolHasRoom);
            await(checking, "final pool inspection");
            assertThat(competitor.reserveIfAvailable()).isEmpty();
            now.addAndGet(expiry.toNanos());
            try (var successor = competitor.reserveIfAvailable().orElseThrow()) {
                answer.countDown();
                if (reply == Reply.FAILURE) {
                    assertThatThrownBy(() -> await(pending, "pool failure"))
                            .isInstanceOf(ExecutionException.class).cause().isSameAs(failure);
                } else {
                    assertThat(await(pending, "pool reply")).isEmpty();
                }
                assertThat(competitor.reserveIfAvailable()).isEmpty();
                assertThat(admission.reservedCount()).isOne();
            }
            try (var next = competitor.reserveIfAvailable().orElseThrow()) {
                assertThat(competitor.reserveIfAvailable()).isEmpty();
            }
        } finally {
            answer.countDown();
            caller.shutdownNow();
            admission.stop();
            await(operations.shutdown(), "close operations");
            ReplayBarrier.awaitTermination(caller);
        }
    }
}
