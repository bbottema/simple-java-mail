package org.simplejavamail.mailer.failover;

import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendProgress;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.UNKNOWN;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.*;

/** Drive the capacity view and real sending through the same changing cluster. */
@Timeout(35)
class PoolRoutingCapacityTest {

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void afterSetupFailsCurrentRoomChoosesTheNextOriginalMember(final boolean zeroWait) throws Exception {
        final var cluster = cluster(1).toBuilder().withClaimTimeout(zeroWait ? Duration.ZERO : Duration.ofSeconds(2)).build();
        final var opening = new CountDownLatch(1);
        final var failFirst = new CountDownLatch(1);
        final var occupied = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var rateWait = new CountDownLatch(1);
        final var handlers = MailSendHandlers.builder().withProgressObserver(progress -> {
            if ("<waiting@example.test>".equals(progress.getInitialMessageId())
                    && progress.getStage() == MailSendProgressStage.WAITING_FOR_RATE_LIMIT) {
                rateWait.countDown();
            }
        }).build();
        try (var first = new RecordingSmtpServer((peer, connection) -> {
                 opening.countDown();
                 await(failFirst);
                 peer.reply("421 temporarily unavailable");
             });
             var second = busyDuringSubmission(occupied, release);
             var third = new RecordingSmtpServer();
             var alternative = new RecordingSmtpServer();
             var next = builder(alternative.port()).buildMailer();
             var sender = builder(first.port()).withConnectionPoolConfig(cluster).withSendHandlers(handlers)
                     .withFailoverMailer(next, policy()).buildMailer();
             var peer = builder(second.port()).withConnectionPoolConfig(cluster).buildMailer();
             var free = builder(third.port()).withConnectionPoolConfig(cluster)
                     .withEmailOverrides(MAIL.emailBuilder().startingBlank().withHeader("X-Route", "third").buildEmail())
                     .withSendingLimitsConfig(SendingLimitsConfig.builder().withMessageRateLimit(1, Duration.ofMinutes(1)).build())
                     .buildMailer()) {
            final var pending = sender.async().sendMail(email());
            try {
                await(opening);
                final var busy = peer.async().sendMail(email());
                await(occupied);
                assertThat(sender.capacity().hasPoolCapacity()).isTrue();
                failFirst.countDown();
                assertThat(pending.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                assertThat(busy.getCompletion()).isNotDone();
                assertThat(first.connectionCount()).isOne();
                assertThat(third.messages()).singleElement().satisfies(bytes ->
                        assertThat(new String(bytes, UTF_8)).contains("X-Route: third"));
                // Only the third member has a limit. Its first send must have spent this period's allowance.
                final var waiting = sender.async().sendMail(waitingEmail());
                try {
                    await(rateWait);
                    assertThat(waiting.getCompletion()).isNotDone();
                } finally {
                    waiting.requestCancellation();
                }
                assertThat(waiting.getOutcome().get(5, SECONDS).getFailure().orElseThrow()).isInstanceOf(MailSendCancelledException.class);
                assertThat(third.messages()).hasSize(1);
                assertThat(alternative.connectionCount()).isZero();
                release.countDown();
                assertThat(busy.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
            } finally {
                failFirst.countDown();
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aLaterSelectionWaitsOnlyForOriginalMembersAndHonorsCancellation(final boolean cancel) throws Exception {
        final var cluster = cluster(1);
        final var opening = new CountDownLatch(1);
        final var failFirst = new CountDownLatch(1);
        final var secondBusy = new CountDownLatch(1);
        final var thirdBusy = new CountDownLatch(1);
        final var releaseSecond = new CountDownLatch(1);
        final var releaseThird = new CountDownLatch(1);
        final var selecting = new CountDownLatch(1);
        final var handlers = MailSendHandlers.builder().withProgressObserver(progress -> {
            if (progress.getStage() == MailSendProgressStage.ACQUIRING_CONNECTION && progress.getEffectiveMessageId() == null) {
                selecting.countDown();
            }
        }).build();
        try (var first = new RecordingSmtpServer((peer, connection) -> {
                 opening.countDown();
                 await(failFirst);
                 peer.reply("421 temporarily unavailable");
             });
             var second = busyDuringSubmission(secondBusy, releaseSecond);
             var third = busyDuringSubmission(thirdBusy, releaseThird);
             var alternative = new RecordingSmtpServer();
             var late = new RecordingSmtpServer();
             var next = builder(alternative.port()).buildMailer();
             var sender = builder(first.port()).withConnectionPoolConfig(cluster).withSendHandlers(handlers)
                     .withEmailOverrides(MAIL.emailBuilder().startingBlank().fixingMessageId("<first@example.test>").buildEmail())
                     .withFailoverMailer(next, policy()).buildMailer();
             var b = builder(second.port()).withConnectionPoolConfig(cluster)
                     .withEmailOverrides(MAIL.emailBuilder().startingBlank().fixingMessageId("<second@example.test>").buildEmail()).buildMailer();
             var c = builder(third.port()).withConnectionPoolConfig(cluster).buildMailer()) {
            final var pending = sender.async().sendMail(email());
            try {
                await(opening);
                final var onB = b.async().sendMail(email());
                await(secondBusy);
                final var onC = c.async().sendMail(email());
                await(thirdBusy);
                try (var newcomer = builder(late.port()).withConnectionPoolConfig(cluster).buildMailer()) {
                    // This registration has room but joined after the first selection.
                    failFirst.countDown();
                    assertThat(selecting.await(3, SECONDS)).as("waiting before a new destination supplies any settings").isTrue();
                    if (cancel) {
                        pending.requestCancellation();
                        assertThat(pending.getOutcome().get(5, SECONDS).getFailure().orElseThrow()).isInstanceOf(MailSendCancelledException.class);
                    }
                    releaseThird.countDown();
                    assertThat(onC.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                    if (!cancel) {
                        assertThat(pending.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                    }
                    assertThat(third.messages()).hasSize(cancel ? 1 : 2);
                    assertThat(late.connectionCount()).isZero();
                    assertThat(alternative.connectionCount()).isZero();
                    assertThat(onB.getCompletion()).isNotDone();
                    releaseSecond.countDown();
                    assertThat(onB.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                }
            } finally {
                failFirst.countDown();
                releaseSecond.countDown();
                releaseThird.countDown();
            }
        }
    }

    @Test
    void loggingOnlyCannotAnswerForASaturatedLiveClusterButCanTestItsOwnEndpoint() throws Exception {
        final ConnectionPoolConfig cluster = cluster(1);
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (RecordingSmtpServer live = busyServer(occupied, release);
             RecordingSmtpServer preview = new RecordingSmtpServer();
             Mailer sending = builder(live.port()).withConnectionPoolConfig(cluster).buildMailer();
             Mailer logging = builder(preview.port()).withConnectionPoolConfig(cluster).withTransportModeLoggingOnly(true).buildMailer()) {
            final var pending = sending.async().sendMail(email());
            try {
                await(occupied);
                assertThat(sending.capacity().hasPoolCapacity()).isFalse();
                assertThat(logging.sync().sendMail(email()).getStatus()).isEqualTo(UNKNOWN);
                assertThat(preview.connectionCount()).isZero();
                logging.sync().testConnection();
                assertThat(preview.connectionCount()).isOne();
            } finally {
                release.countDown();
            }
            assertThat(pending.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
            assertThat(sending.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
            assertThat(live.messages()).hasSize(2);
            assertThat(preview.messages()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void newWorkSkipsADrainingMemberWhileItsOwnSendFinishes(final boolean withFailover) throws Exception {
        final ConnectionPoolConfig cluster = cluster(2);
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        try (RecordingSmtpServer first = busyServer(occupied, release);
             RecordingSmtpServer second = new RecordingSmtpServer();
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer retiring = builder(first.port()).withConnectionPoolConfig(cluster).buildMailer();
             Mailer next = builder(alternative.port()).buildMailer()) {
            final var configured = builder(second.port()).withConnectionPoolConfig(cluster);
            if (withFailover) {
                configured.withFailoverMailer(next, policy());
            }
            try (Mailer active = configured.buildMailer()) {
                final var pending = retiring.async().sendMail(email());
                try {
                    await(occupied);
                    assertThat(retiring.closeAsync()).isNotDone();
                    assertThat(active.capacity().hasPoolCapacity()).isTrue();
                    for (int i = 0; i < 3; i++) {
                        assertThat(active.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
                    }
                    assertThat(second.messages()).hasSize(3);
                    assertThat(alternative.connectionCount()).isZero();
                } finally {
                    release.countDown();
                }
                assertThat(pending.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                retiring.closeAsync().get(5, SECONDS);
                assertThat(first.messages()).hasSize(1);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aNewRegistrationCanSatisfyAWaitingSelectionWithItsOwnSettings(final boolean withFailover) throws Exception {
        final ConnectionPoolConfig cluster = cluster(1);
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch selecting = new CountDownLatch(1);
        try (RecordingSmtpServer first = busyServer(occupied, release);
             RecordingSmtpServer second = new RecordingSmtpServer();
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer next = builder(alternative.port()).buildMailer()) {
            final var configured = builder(first.port()).withConnectionPoolConfig(cluster)
                    .withSendHandlers(waitingForPool(selecting));
            if (withFailover) {
                configured.withFailoverMailer(next, policy());
            }
            try (Mailer sender = configured.buildMailer()) {
                final var pending = sender.async().sendMail(email());
                try {
                    await(occupied);
                    // This listener belongs to the second send, so the first connection cannot release the barrier.
                    final var waiting = sender.async().sendMail(waitingEmail());
                    await(selecting);
                    try (Mailer added = builder(second.port()).withConnectionPoolConfig(cluster)
                            .withEmailOverrides(MAIL.emailBuilder().startingBlank().withHeader("X-Route", "new").buildEmail())
                            .buildMailer()) {
                        assertThat(waiting.getCompletion().get(5, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                        assertThat(new String(second.messages().get(0), UTF_8)).contains("X-Route: new");
                        assertThat(alternative.connectionCount()).isZero();
                    }
                } finally {
                    release.countDown();
                }
                pending.getCompletion().get(5, SECONDS);
            }
        }
    }

    @Test
    void aReusedSessionCannotReplaceAnAlternativeAlreadyCapturedForThisSend() throws Exception {
        final ConnectionPoolConfig cluster = cluster(1);
        final CountDownLatch captured = new CountDownLatch(1);
        final CountDownLatch letFirstFail = new CountDownLatch(1);
        try (RecordingSmtpServer first = new RecordingSmtpServer((peer, connection) -> {
                 captured.countDown();
                 await(letFirstFail);
                 peer.reply("421 unavailable");
             });
             RecordingSmtpServer second = new RecordingSmtpServer();
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer next = builder(alternative.port()).buildMailer();
             Mailer sender = builder(first.port()).withConnectionPoolConfig(cluster).withFailoverMailer(next, policy()).buildMailer();
             Mailer retiring = builder(second.port()).withConnectionPoolConfig(cluster).buildMailer()) {
            final Session session = retiring.getSession();
            final var pending = sender.async().sendMail(email());
            try {
                await(captured);
                retiring.close();
                try (Mailer replacement = MAIL.mailerBuilder(session).withConnectionPoolConfig(cluster).buildMailer()) {
                    letFirstFail.countDown();
                    assertThat(pending.getCompletion().get(6, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                    assertThat(second.connectionCount()).isZero();
                    assertThat(alternative.messages()).hasSize(1);
                    // A fresh operation may now use the replacement while the failed first member is in backoff.
                    assertThat(sender.sync().sendMail(email()).getStatus()).isEqualTo(ACCEPTED);
                    assertThat(second.messages()).hasSize(1);
                }
            } finally {
                letFirstFail.countDown();
            }
        }
    }

    @Test
    void anAdmittedFailoverStageCanFinishSelectingItsOwnPoolDuringDrain() throws Exception {
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch selecting = new CountDownLatch(1);
        try (RecordingSmtpServer first = FailoverSmtpContractTest.unavailableServer();
             RecordingSmtpServer second = busyServer(occupied, release);
             Mailer selected = builder(second.port()).withConnectionPoolConfig(cluster(1)).buildMailer();
             Mailer sender = builder(first.port()).withFailoverMailer(selected, policy())
                     .withSendHandlers(waitingForPool(selecting)).buildMailer()) {
            final var firstSend = sender.async().sendMail(email());
            try {
                await(occupied);
                // The primary is in backoff. Only a wait inside the second Mailer's pool can signal acquisition now.
                final var waiting = sender.async().sendMail(waitingEmail());
                await(selecting);
                final var closing = selected.closeAsync();
                assertThat(closing).isNotDone();
                release.countDown();
                assertThat(waiting.getCompletion().get(6, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                firstSend.getCompletion().get(6, SECONDS);
                closing.get(6, SECONDS);
                assertThat(first.connectionCount()).isOne();
                assertThat(second.messages()).hasSize(2);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void failingToSelectTheNextPoolCannotPublishThePreviousDestinationsId() throws Exception {
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final var finished = new AtomicReference<MailSendProgress>();
        final var handlers = MailSendHandlers.builder().withProgressObserver(progress -> {
            if (progress.getStage() == MailSendProgressStage.FINISHED) {
                finished.set(progress);
            }
        }).build();
        final Email template = MAIL.emailBuilder().startingBlank().fixingMessageId("<only-first@example.test>").buildEmail();
        final var pool = cluster(1).toBuilder().withClaimTimeout(Duration.ZERO).build();
        try (RecordingSmtpServer first = FailoverSmtpContractTest.unavailableServer();
             RecordingSmtpServer second = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 assertThat(connection.readCommand(peer)).startsWith("MAIL FROM:");
                 occupied.countDown();
                 await(release);
                 peer.reply("250 ok");
                 connection.acceptMessages(peer);
             });
             Mailer next = builder(second.port()).withConnectionPoolConfig(pool).buildMailer();
             Mailer sender = builder(first.port()).withEmailOverrides(template).withSendHandlers(handlers)
                     .withFailoverMailer(next, policy()).buildMailer()) {
            final var busy = next.async().sendMail(email());
            try {
                await(occupied);
                final var outcome = sender.async().sendMail(email()).getOutcome().get(6, SECONDS);
                assertThat(outcome.getFailure().orElseThrow()).isInstanceOfSatisfying(MailException.class,
                        failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
                eventually(() -> finished.get() != null);
                assertThat(first.connectionCount()).isOne();
                assertThat(second.connectionCount()).isOne();
                assertThat(outcome.getAdmissionRejectionReason()).isNull();
                assertThat(outcome.getInitialMessageId()).isNull();
                assertThat(outcome.getEffectiveMessageId()).isNull();
                assertThat(finished.get().getEffectiveMessageId()).isNull();
            } finally {
                release.countDown();
            }
            busy.getCompletion().get(6, SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachStageAppliesItsOwnPolicyToTheSameClusterWithoutConnectingTwice(final boolean allowNextStage) throws Exception {
        final ConnectionPoolConfig shared = cluster(1);
        final FailoverPolicy permissive = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build();
        try (RecordingSmtpServer unavailable = FailoverSmtpContractTest.unavailableServer();
             RecordingSmtpServer denied = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250-localhost\r\n250 AUTH LOGIN");
                 connection.expect(peer, "AUTH LOGIN");
                 peer.reply("535 invalid credentials");
                 connection.acceptMessages(peer);
             });
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer last = builder(alternative.port()).buildMailer();
             Mailer second = builder(denied.port()).withSMTPServerUsername("account").withSMTPServerPassword("password")
                     .withConnectionPoolConfig(shared).withFailoverMailer(last, allowNextStage ? permissive : policy()).buildMailer();
             Mailer first = builder(unavailable.port()).withConnectionPoolConfig(shared).withFailoverMailer(second, permissive).buildMailer()) {
            // The first pass collects both failures. The next one must reach the same decision using cached observations.
            for (boolean async : new boolean[]{false, true}) {
                if (allowNextStage) {
                    assertThat(send(first, email(), async).getStatus()).isEqualTo(ACCEPTED);
                } else {
                    assertThatThrownBy(() -> send(first, email(), async)).isInstanceOfSatisfying(MailException.class,
                            failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CONNECTION));
                }
                assertThat(first.capacity().hasPoolCapacity()).isEqualTo(allowNextStage);
                assertThat(second.capacity().hasPoolCapacity()).isEqualTo(allowNextStage);
            }
            assertThat(denied.connectionCount()).isOne();
            assertThat(unavailable.connectionCount()).isOne();
            assertThat(alternative.messages()).hasSize(allowNextStage ? 2 : 0);
        }
    }

    @Test
    void strictAuthenticationPolicyBlocksTheWholeCurrentClusterDuringBackoff() throws Exception {
        final ConnectionPoolConfig cluster = cluster(1);
        try (RecordingSmtpServer denied = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250-localhost\r\n250 AUTH LOGIN");
                 connection.expect(peer, "AUTH LOGIN");
                 peer.reply("535 invalid credentials");
                 connection.acceptMessages(peer);
             });
             RecordingSmtpServer peer = new RecordingSmtpServer();
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer next = builder(alternative.port()).buildMailer();
             Mailer strict = builder(denied.port()).withSMTPServerUsername("account").withSMTPServerPassword("password")
                     .withConnectionPoolConfig(cluster).withFailoverMailer(next, policy()).buildMailer();
             Mailer member = builder(peer.port()).withConnectionPoolConfig(cluster).buildMailer()) {
            assertThatThrownBy(() -> strict.sync().sendMail(email())).isInstanceOf(MailException.class);
            assertThat(strict.capacity().hasPoolCapacity()).isFalse();
            assertThatThrownBy(() -> strict.sync().sendMail(email())).isInstanceOfSatisfying(MailException.class, failure -> {
                assertThat(failure.getKind()).isEqualTo(MailFailureKind.CONNECTION);
                assertThat(failure).hasMessageContaining("earlier connection attempt");
            });
            assertThat(denied.connectionCount()).isOne();
            assertThat(peer.connectionCount()).isZero();
            assertThat(alternative.connectionCount()).isZero();
        }
    }

    @Test
    void aDueRecheckWakesABlockedSelectionWithoutAnotherConnectionReturn() throws Exception {
        final ConnectionPoolConfig cluster = cluster(1);
        final CountDownLatch occupied = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch selecting = new CountDownLatch(1);
        final CountDownLatch room = new CountDownLatch(1);
        try (RecordingSmtpServer first = new RecordingSmtpServer((peer, connection) -> {
                 if (connection.number() == 1) {
                     peer.reply("421 temporarily unavailable");
                 } else {
                     connection.greet(peer, "250 localhost");
                     connection.acceptMessages(peer);
                 }
             });
             RecordingSmtpServer second = busyServer(occupied, release);
             RecordingSmtpServer alternative = new RecordingSmtpServer();
             Mailer next = builder(alternative.port()).buildMailer();
             Mailer sender = builder(first.port()).withConnectionPoolConfig(cluster)
                     .withFailoverMailer(next, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofSeconds(1)).build())
                     .withSendHandlers(waitingForPool(selecting)).buildMailer();
             Mailer member = builder(second.port()).withConnectionPoolConfig(cluster).buildMailer()) {
            final var pending = sender.async().sendMail(email());
            try {
                await(occupied);
                assertThat(sender.capacity().hasPoolCapacity()).isFalse();
                final var waiting = sender.async().sendMail(waitingEmail());
                await(selecting);
                try (var listener = sender.capacity().listener().onPoolCapacity(room::countDown).register()) {
                    assertThat(waiting.getCompletion().get(6, SECONDS).getStatus()).isEqualTo(ACCEPTED);
                    await(room);
                }
                assertThat(first.messages()).hasSize(1);
                assertThat(alternative.connectionCount()).isZero();
            } finally {
                release.countDown();
            }
            pending.getCompletion().get(5, SECONDS);
            assertThat(second.messages()).hasSize(1);
        }
    }

    private static MailSendHandlers waitingForPool(final CountDownLatch selecting) {
        return MailSendHandlers.builder().withProgressObserver(progress -> {
            if ("<waiting@example.test>".equals(progress.getInitialMessageId())
                    && progress.getStage() == MailSendProgressStage.ACQUIRING_CONNECTION) {
                selecting.countDown();
            }
        }).build();
    }

    private static Email waitingEmail() {
        return MAIL.emailBuilder().copying(email()).fixingMessageId("<waiting@example.test>").buildEmail();
    }

    private static RecordingSmtpServer busyServer(final CountDownLatch occupied, final CountDownLatch release) throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            occupied.countDown();
            await(release);
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer);
        });
    }

    private static RecordingSmtpServer busyDuringSubmission(final CountDownLatch occupied, final CountDownLatch release) throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            assertThat(connection.readCommand(peer)).startsWith("MAIL FROM:");
            occupied.countDown();
            await(release);
            peer.reply("250 ok");
            connection.acceptMessages(peer);
        });
    }

    private static ConnectionPoolConfig cluster(final int maxSize) {
        return ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(maxSize)
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).withClaimTimeout(Duration.ofSeconds(4)).build();
    }
}
