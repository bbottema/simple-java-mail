package org.simplejavamail.mailer.failover;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.await;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.builder;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.email;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.policy;

/** Zero applies to waiting for room. An available connection still has time to open or be checked. */
@Timeout(30)
class ZeroWaitPoolContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aColdPoolCanOpenAndThenReuseItsOnlyConnection(final boolean withDeadline) throws Exception {
        try (RecordingSmtpServer relay = new RecordingSmtpServer()) {
            final var configured = builder(relay.port()).withConnectionPoolConfig(immediatePool());
            if (withDeadline) {
                configured.withMailSendTimeout(Duration.ofSeconds(5));
            }
            try (Mailer mailer = configured.buildMailer()) {
                assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
                assertThat(mailer.sync().sendMail(email()).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
                assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
                assertThat(mailer.async().sendMail(email()).getCompletion().get(6, SECONDS).getStatus())
                        .isEqualTo(MailSubmissionStatus.ACCEPTED);
                assertThat(relay.connectionCount()).isOne();
                assertThat(relay.messages()).hasSize(2);
            }
        }
    }

    @Test
    void aZeroCapacityWaitStillAllowsCancellationDuringConnectionSetup() throws Exception {
        final CountDownLatch connected = new CountDownLatch(1);
        final CountDownLatch aborted = new CountDownLatch(1);
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) -> {
                 if (connection.number() == 1) {
                     connected.countDown();
                     peer.expectClosed();
                     aborted.countDown();
                 } else {
                     connection.greet(peer, "250 localhost");
                     connection.acceptMessages(peer);
                 }
             });
             Mailer mailer = builder(server.port()).withConnectionPoolConfig(immediatePool()).buildMailer()) {
            final var pending = mailer.async().sendMail(email());
            await(connected);
            pending.requestCancellation();
            assertThat(catchThrowable(() -> pending.getCompletion().get(6, SECONDS)))
                    .hasCauseInstanceOf(MailSendCancelledException.class);
            await(aborted);
            assertThat(mailer.sync().sendMail(email()).getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
            assertThat(server.messages()).hasSize(1);
        }
    }

    @Test
    void aFullPoolRejectsWithoutWaitingForReleaseOrTryingAnotherRoute() throws Exception {
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch allowGreeting = new CountDownLatch(1);
        try (RecordingSmtpServer primary = new RecordingSmtpServer((peer, connection) -> {
                 occupied.countDown();
                 await(allowGreeting);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             RecordingSmtpServer other = new RecordingSmtpServer();
             Mailer failover = builder(other.port()).buildMailer();
             Mailer mailer = builder(primary.port()).withConnectionPoolConfig(immediatePool())
                     .withFailoverMailer(failover, policy()).buildMailer()) {
            final var first = mailer.async().sendMail(email());
            try {
                await(occupied);
                assertThat(mailer.capacity().hasPoolCapacity()).isFalse();
                final Throwable failure = catchThrowable(() -> mailer.sync().sendMail(email()));
                assertThat(failure).isInstanceOfSatisfying(MailException.class,
                        rejected -> assertThat(rejected.getKind()).isEqualTo(MailFailureKind.CAPACITY));
                assertThat(other.connectionCount()).isZero();
                assertThat(first.getCompletion()).isNotDone();
            } finally {
                allowGreeting.countDown();
            }
            first.getCompletion().get(5, SECONDS);
            mailer.sync().sendMail(email());
            assertThat(primary.messages()).hasSize(2);
            assertThat(other.connectionCount()).isZero();
        }
    }

    private static ConnectionPoolConfig immediatePool() {
        return ConnectionPoolConfig.builder()
                .withCoreSize(0)
                .withMaxSize(1)
                .withClaimTimeout(Duration.ZERO)
                .withExpireAfter(Duration.ofMinutes(1))
                .build();
    }
}
