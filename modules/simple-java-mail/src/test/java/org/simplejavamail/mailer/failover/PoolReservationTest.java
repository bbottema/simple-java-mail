package org.simplejavamail.mailer.failover;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.await;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.builder;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.email;

/** A job runner already has a turn and wants to check the pool before touching its job store. */
@Timeout(20)
class PoolReservationTest {

    @Test
    void holdsOnlyAdmissionAndRespectsEarlierReservations() throws Exception {
        final var executor = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build();
        try (var relay = new RecordingSmtpServer();
             Mailer mailer = builder(relay.port()).withAsyncExecutionConfig(executor).buildMailer()) {
            final var request = mailer.async().sendReservation();
            try (var occupied = request.reserveIfAvailable().orElseThrow()) {
                assertThat(request.reserveIfPoolHasRoom()).isEmpty();
            }
            try (var place = request.reserveIfPoolHasRoom().orElseThrow()) {
                assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
                assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
                assertThat(relay.connectionCount()).isZero();
                assertThat(place.sendMail(email()).getCompletion().get(5, SECONDS).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
            }
            assertThat(relay.messages()).hasSize(1);
        }
    }

    @Test
    void aFullPoolLeavesAdmissionFreeEvenWithTheDefaultUnboundedQueue() throws Exception {
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
        try (var relay = new RecordingSmtpServer((peer, connection) -> {
                 occupied.countDown();
                 await(release);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             Mailer mailer = builder(relay.port()).withConnectionPoolConfig(pool).buildMailer()) {
            final var request = mailer.async().sendReservation().withExpiry(Duration.ofSeconds(30));
            final var send = mailer.async().sendMail(email());
            try {
                await(occupied);
                assertThat(request.reserveIfPoolHasRoom()).isEmpty();
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            } finally {
                release.countDown();
            }
            send.getCompletion().get(5, SECONDS);
            try (var unused = request.reserveIfPoolHasRoom().orElseThrow()) {
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
            }
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
            assertThat(relay.connectionCount()).isOne();
            mailer.closeAsync().get(5, SECONDS);
            assertThatThrownBy(request::reserveIfPoolHasRoom).isInstanceOfSatisfying(MailSendRejectedException.class,
                    failure -> assertThat(failure.getReason()).isEqualTo(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN));
        }
    }

    @Test
    void aMailerWithoutAPoolExplainsWhichRequestToUse() throws Exception {
        try (Mailer mailer = builder(1).withTransportModeLoggingOnly(true).buildMailer()) {
            final var request = mailer.async().sendReservation();
            assertThatThrownBy(request::reserveIfPoolHasRoom).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("reserveIfAvailable");
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
        }
    }
}
