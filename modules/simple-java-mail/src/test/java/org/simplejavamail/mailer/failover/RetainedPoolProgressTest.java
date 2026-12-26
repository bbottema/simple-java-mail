package org.simplejavamail.mailer.failover;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.*;

/** Each batch reaches the other cluster before its own preferred relay recovers. */
@Timeout(30)
class RetainedPoolProgressTest {
    @Test
    void twoBatchesCanKeepSendingWhileHoldingEachOthersPreferredConnection() throws Exception {
        final var east = singlePlace();
        final var west = singlePlace();
        final var bothUnavailable = new CyclicBarrier(2);
        final var bothSending = new CyclicBarrier(2);
        final var eastReports = new AtomicInteger();
        final var westReports = new AtomicInteger();
        final var recheck = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(1)).build();
        final var stayDown = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofMinutes(1)).build();
        try (var eastRelay = recoveringRelay(bothUnavailable);
             var eastEntry = unavailableRelay(bothUnavailable);
             var westRelay = recoveringRelay(bothUnavailable);
             var westEntry = unavailableRelay(bothUnavailable);
             var last = new RecordingSmtpServer();
             var fallback = builder(last.port()).buildMailer();
             var eastMember = builder(eastRelay.port()).withConnectionPoolConfig(east).withFailoverMailer(fallback, recheck).buildMailer();
             var westMember = builder(westRelay.port()).withConnectionPoolConfig(west).withFailoverMailer(fallback, recheck).buildMailer();
             var fromEast = builder(eastEntry.port()).withConnectionPoolConfig(east).withFailoverMailer(westMember, stayDown)
                     .withSendHandlers(afterFirstEmail(eastReports, bothSending)).buildMailer();
             var fromWest = builder(westEntry.port()).withConnectionPoolConfig(west).withFailoverMailer(eastMember, stayDown)
                     .withSendHandlers(afterFirstEmail(westReports, bothSending)).buildMailer()) {
            final var firstEast = MAIL.emailBuilder().copying(email()).withSubject("first from east").buildEmail();
            final var one = fromEast.async().sendMailsInSimpleBatch(List.of(firstEast, email()));
            final var firstWest = MAIL.emailBuilder().copying(email()).withSubject("first from west").buildEmail();
            final var two = fromWest.async().sendMailsInSimpleBatch(List.of(firstWest, email()));
            one.getCompletion().get(10, SECONDS);
            two.getCompletion().get(10, SECONDS);
            assertThat(eastReports.get()).isEqualTo(2);
            assertThat(westReports.get()).isEqualTo(2);
            assertThat(new String(eastRelay.messages().get(0), UTF_8)).contains("Subject: first from west");
            assertThat(new String(westRelay.messages().get(0), UTF_8)).contains("Subject: first from east");
            assertThat(eastRelay.messages().size() + westRelay.messages().size()).isEqualTo(4);
            assertThat(last.messages()).isEmpty();
        }
    }

    private static ConnectionPoolConfig singlePlace() {
        return ConnectionPoolConfig.builder().withMaxSize(1).withCoreSize(0).withClusterKey(UUID.randomUUID())
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).withClaimTimeout(Duration.ofSeconds(4)).build();
    }

    private static RecordingSmtpServer unavailableRelay(final CyclicBarrier bothUnavailable) throws Exception {
        final var calls = new AtomicInteger();
        return new RecordingSmtpServer((peer, connection) -> {
            // A recheck by the other cluster is independent of the two initial visits.
            if (calls.incrementAndGet() == 1) {
                bothUnavailable.await(8, SECONDS);
            }
            peer.reply("421 temporarily unavailable");
        });
    }

    private static RecordingSmtpServer recoveringRelay(final CyclicBarrier bothUnavailable) throws Exception {
        final var calls = new AtomicInteger();
        return new RecordingSmtpServer((peer, connection) -> {
            if (calls.incrementAndGet() == 1) {
                bothUnavailable.await(8, SECONDS);
                peer.reply("421 temporarily unavailable");
            } else {
                connection.greet(peer, "250 localhost");
                connection.acceptMessages(peer);
            }
        });
    }

    private static MailSendHandlers afterFirstEmail(final AtomicInteger reports, final CyclicBarrier bothSending) {
        return MailSendHandlers.builder().withResultObserver(result -> {
            if (reports.incrementAndGet() == 1) {
                assertThat(result.isSuccessful()).isTrue();
                try {
                    bothSending.await(8, SECONDS);
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
            }
        }).build();
    }
}
