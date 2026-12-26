package org.simplejavamail.mailer.failover;

import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;

import org.simplejavamail.api.SimpleJavaMail;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.mailer.internal.BackgroundConnectionTestAccess;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static testutil.MailerTestConfig.updateMailer;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.*;



/** Pool-specific contracts run only with the real optional batch module and its upstream dependencies. */
@Timeout(45)
class FailoverPoolContractTest {

    @Test
    void ordinaryClusterUsesSelectedTemplatesForConcurrentOriginalReuse() throws Exception {
        final UUID cluster = UUID.randomUUID();
        final Email original = MAIL.emailBuilder().startingBlank().withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress("receiver@example.test").withType(RecipientType.TO).build())
                .withPlainText("unchanged original").buildEmail();
        try (RecordingSmtpServer first = new RecordingSmtpServer(); RecordingSmtpServer second = new RecordingSmtpServer();
             Mailer primary = updateMailer(builder(first.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClusterKey(cluster).withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build()))
                     .withEmailOverrides(template("first")).buildMailer();
             Mailer member = updateMailer(builder(second.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClusterKey(cluster).build())).withEmailOverrides(template("second")).buildMailer()) {
            final var one = primary.async().sendMail(original);
            final var two = primary.async().sendMail(original);
            one.getCompletion().get(10, SECONDS);
            two.getCompletion().get(10, SECONDS);
            assertSelectedTemplate(first, "first");
            assertSelectedTemplate(second, "second");
            assertThat(original.getFromRecipient()).isNull();
            assertThat(original.getHeaders()).containsEntry("To", List.of("receiver@example.test"))
                    .doesNotContainKeys("From", "Bcc", "X-Relay");
            assertThat(original.getRecipients()).hasSize(1);
        }
    }

    @Test
    void aBorrowedExecutorStillAllowsPoolObservationAndNeverGivesAdmissionGrants() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final AsyncExecutionConfig borrowedExecutor = AsyncExecutionConfig.builder().withExecutorService(executor).build();
        final CountDownLatch notified = new CountDownLatch(1);
        try (RecordingSmtpServer server = new RecordingSmtpServer();
             Mailer mailer = builder(server.port()).withAsyncExecutionConfig(borrowedExecutor).buildMailer();
             var registration = mailer.capacity().listener().onPoolCapacity(notified::countDown).register()) {
            assertThat(notified.await(3, SECONDS)).isTrue();
            assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
            assertThat(catchThrowable(mailer.capacity()::hasAsyncCapacity)).isInstanceOf(IllegalStateException.class);
            assertThat(catchThrowable(() -> mailer.async().sendReservation())).isInstanceOf(IllegalStateException.class);
            final var early = mailer.capacity().listener().onAdmissionGranted(place -> PullResult.WAIT_FOR_WORK);
            assertThat(catchThrowable(early::registerPaused)).isInstanceOf(IllegalArgumentException.class);
            final var grant = mailer.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(place -> PullResult.WAIT_FOR_WORK);
            assertThat(catchThrowable(grant::register)).isInstanceOf(IllegalArgumentException.class);
            assertThat(server.connectionCount()).isZero();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aColdPoolCanSignalRoomWhileItsGrantWaitsForAdmission() throws Exception {
        final CountDownLatch announced = new CountDownLatch(1);
        final CountDownLatch granted = new CountDownLatch(1);
        final AsyncExecutionConfig directHandoff = AsyncExecutionConfig.builder()
                .withThreadPoolSize(1)
                .withQueueCapacity(0)
                .build();
        try (RecordingSmtpServer server = new RecordingSmtpServer();
             Mailer mailer = builder(server.port()).withAsyncExecutionConfig(directHandoff).buildMailer();
             var reserved = mailer.async().sendReservation().reserveIfAvailable().orElseThrow();
             var notification = mailer.capacity().listener().onPoolCapacity(announced::countDown).register();
             var registration = mailer.capacity().listener()
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         granted.countDown();
                         return PullResult.WAIT_FOR_WORK;
                     })
                     .register()) {
            assertThat(announced.await(3, SECONDS)).isTrue();
            assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
            assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
            assertThat(granted.getCount()).isOne();
            notification.closeAsync().get(3, SECONDS);
            reserved.close();
            assertThat(granted.await(3, SECONDS)).isTrue();
            registration.closeAsync().get(3, SECONDS);
            assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            assertThat(server.connectionCount()).isZero();
        }
    }

    @Test
    void poolGrantProtectsTheLastWorkerWithoutClaimingAConnection() throws Exception {
        final CountDownLatch preparing = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final AtomicReference<AdmissionGrant> captured = new AtomicReference<>();
        final AtomicReference<MailSend<MailSubmissionReceipt>> submitted = new AtomicReference<>();
        final CountDownLatch sent = new CountDownLatch(1);
        final var executor = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).rejectWhenFull().build();
        try (RecordingSmtpServer server = new RecordingSmtpServer();
             Mailer mailer = builder(server.port()).withAsyncExecutionConfig(executor).buildMailer();
             var registration = mailer.capacity().listener().withGrantExpiry(Duration.ofSeconds(30))
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         captured.set(grant);
                         preparing.countDown();
                         try {
                             await(proceed);
                         } catch (InterruptedException interrupted) {
                             Thread.currentThread().interrupt();
                             throw new AssertionError(interrupted);
                         }
                         submitted.set(grant.sendMail(email()));
                         sent.countDown();
                         return PullResult.WAIT_FOR_WORK;
                     }).register()) {
            try {
                await(preparing);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isOne();
                assertThat(mailer.capacity().hasAsyncCapacity()).isFalse();
                assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
                assertThat(server.connectionCount()).isZero();
                assertThat(catchThrowable(() -> captured.get().sendMail(email()))).isInstanceOf(IllegalStateException.class);
                final Throwable failure = catchThrowable(() -> mailer.async().sendMail(email()).getCompletion().get(3, SECONDS));
                assertThat(failure).hasCauseInstanceOf(MailSendRejectedException.class);
                assertThat(((MailSendRejectedException) failure.getCause()).getReason()).isEqualTo(AsyncQueueRejectionReason.QUEUE_FULL);
            } finally {
                proceed.countDown();
            }
            await(sent);
            submitted.get().getCompletion().get(5, SECONDS);
            assertThat(server.messages()).hasSize(1);
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
        }
    }

    @Test
    void aStalePoolOpeningReturnsTheGrantWithoutTouchingTheOutboxAndPoolReturnTriesAgain() throws Exception {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final LinkedBlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
        final AtomicInteger claims = new AtomicInteger();
        final var executor = AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(1).build();
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) -> {
                 held.countDown();
                 await(finish);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             Mailer mailer = updateMailer(builder(server.port()), fixture -> fixture.withConnectionPoolConfig(
                     fixture.getConnectionPoolConfig().toBuilder().withMaxSize(1).build())).withAsyncExecutionConfig(executor).buildMailer();
             var registration = mailer.capacity().listener().withExecutor(callbacks::add)
                     .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                         claims.incrementAndGet();
                         return PullResult.WAIT_FOR_WORK;
                     }).register()) {
            final Runnable delayed = callbacks.poll(5, SECONDS);
            assertThat(delayed).isNotNull();
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
            final var competingSend = mailer.async().sendMail(email());
            try {
                await(held);
                assertThat(mailer.capacity().hasPoolCapacity()).isFalse();
                delayed.run();
                assertThat(claims).hasValue(0);
                assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
                assertThat(mailer.capacity().hasAsyncCapacity()).isTrue();
            } finally {
                finish.countDown();
            }
            competingSend.getCompletion().get(5, SECONDS);
            final Runnable retry = callbacks.poll(5, SECONDS);
            assertThat(retry).isNotNull();
            retry.run();
            assertThat(claims).hasValue(1);
            assertThat(mailer.getAsyncQueueSnapshot().orElseThrow().getReservedCount()).isZero();
            assertThat(server.connectionCount()).isOne();
        }
    }

    @Test
    void returningAPoolPlaceWakesTheDispatcherWithoutAProbe() throws Exception {
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final CountDownLatch opened = new CountDownLatch(1);
        try (RecordingSmtpServer server = new RecordingSmtpServer((peer, connection) -> {
                 held.countDown();
                 await(finish);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             Mailer mailer = updateMailer(builder(server.port()), fixture -> fixture.withConnectionPoolConfig(
                     fixture.getConnectionPoolConfig().toBuilder().withMaxSize(1).build())).buildMailer()) {
            final Mailer.Capacity capacity = mailer.capacity();
            assertThat(capacity.hasPoolCapacity()).isTrue();
            final var send = mailer.async().sendMail(email());
            try {
                await(held);
                assertThat(capacity.hasPoolCapacity()).isFalse();
                final CountDownLatch checked = new CountDownLatch(1);
                try (var admission = capacity.listener().onAsyncCapacity(checked::countDown).register();
                     var pool = capacity.listener().onPoolCapacity(opened::countDown).register()) {
                    await(checked);
                    assertThat(opened.getCount()).isOne();
                    admission.closeAsync().get(3, SECONDS);
                    finish.countDown();
                    send.getCompletion().get(5, SECONDS);
                    await(opened);
                    assertThat(capacity.hasPoolCapacity()).isTrue();
                    assertThat(server.connectionCount()).isOne();
                }
            } finally {
                finish.countDown();
            }
        }
    }

    @Test
    void saturatedMemberDoesNotBlockAnotherMemberOrChangeItsTemplates() throws Exception {
        final UUID cluster = UUID.randomUUID();
        final CountDownLatch held = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        try (RecordingSmtpServer first = new RecordingSmtpServer((peer, connection) -> {
                 held.countDown();
                 await(finish);
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer);
             });
             RecordingSmtpServer second = new RecordingSmtpServer();
             Mailer primary = updateMailer(builder(first.port()), fixture -> fixture.withConnectionPoolConfig(
                     fixture.getConnectionPoolConfig().toBuilder()
                             .withClusterKey(cluster)
                             .withMaxSize(1)
                             .withClaimTimeout(Duration.ofSeconds(4))
                             .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN)
                             .build()))
                     .withEmailOverrides(template("first"))
                     .buildMailer();
             Mailer member = updateMailer(builder(second.port()), fixture -> fixture.withConnectionPoolConfig(
                     fixture.getConnectionPoolConfig().toBuilder().withClusterKey(cluster).build()))
                     .withEmailOverrides(template("second"))
                     .buildMailer()) {
            final var blockedSend = primary.async().sendMail(email());
            try {
                await(held);
                assertThat(primary.capacity().hasPoolCapacity()).isTrue();
                primary.sync().sendMail(email());
                primary.async().sendMail(email()).getCompletion().get(2, SECONDS);
                assertThat(second.messages()).hasSize(2);
                assertThat(new String(second.messages().get(1), UTF_8)).contains("X-Relay: second");
            } finally {
                finish.countDown();
            }
            blockedSend.getCompletion().get(5, SECONDS);
            assertSelectedTemplate(first, "first");
        }
    }

    @Test
    void exhaustedPoolCapacityIsNotAnOutageAndRecoversAfterRelease() throws Exception {
        final CountDownLatch borrowed = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final ExecutorService callback = Executors.newSingleThreadExecutor();
        // Keep the released connection eligible for reuse even when the first send is slow on the test host.
        try (RecordingSmtpServer primary = new RecordingSmtpServer(); RecordingSmtpServer secondary = new RecordingSmtpServer();
             Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = updateMailer(builder(primary.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withMaxSize(1).withClaimTimeout(Duration.ofMillis(150)).withExpireAfter(Duration.ofMillis(60000)).build()))
                     .withFailoverMailer(selected, policy()).buildMailer()) {
            try {
                final var occupied = callback.submit(() -> {
                    initiating.withOpenConnection(sender -> {
                        borrowed.countDown();
                        await(release);
                        sender.sendMail(email());
                    });
                    return null;
                });
                await(borrowed);
                assertThat(catchThrowable(() -> initiating.sync().sendMail(email()))).isInstanceOf(MailException.class);
                assertThat(secondary.connectionCount()).isZero();
                release.countDown();
                occupied.get(10, SECONDS);
                initiating.sync().sendMail(email());
                assertThat(primary.messages()).hasSize(2);
                assertThat(primary.connectionCount()).isEqualTo(1);
                assertThat(secondary.connectionCount()).isZero();
            } finally {
                release.countDown();
            }
        } finally {
            callback.shutdownNow();
            assertThat(callback.awaitTermination(10, SECONDS)).isTrue();
        }
    }

    @Test
    void ordinaryObserverCanReenterAPoolOfOneAfterLeaseRelease() throws Exception {
        final AtomicReference<Mailer> active = new AtomicReference<>();
        final AtomicReference<Throwable> observerFailure = new AtomicReference<>();
        final AtomicInteger completions = new AtomicInteger();
        // Test lease release and reentry, not expiration while a slow host completes the first send.
        try (RecordingSmtpServer primary = new RecordingSmtpServer(); RecordingSmtpServer secondary = new RecordingSmtpServer();
             Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = updateMailer(builder(primary.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withMaxSize(1).withExpireAfter(Duration.ofMillis(60000)).build()))
                     .withFailoverMailer(selected, policy())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
                         if (completions.incrementAndGet() == 1) {
                             observerFailure.set(catchThrowable(() -> active.get().sync().sendMail(email())));
                         }
                     }).build()).buildMailer()) {
            active.set(initiating);
            initiating.sync().sendMail(email());
            assertThat(observerFailure.get()).isNull();
            assertThat(completions).hasValue(2);
            assertThat(primary.messages()).hasSize(2);
            assertThat(primary.connectionCount()).isEqualTo(1);
            assertThat(secondary.connectionCount()).isZero();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentOrClearedFailoverDoesNotDisableBackgroundReplenishment(final boolean cleared) throws Exception {
        final CountDownLatch initialStarted = new CountDownLatch(1);
        final CountDownLatch failInitial = new CountDownLatch(1);
        final CountDownLatch replenished = new CountDownLatch(1);
        try (RecordingSmtpServer primary = new RecordingSmtpServer((peer, connection) -> {
            if (connection.number() == 1) {
                initialStarted.countDown();
                await(failInitial);
                peer.reply("421 unavailable");
            } else {
                replenished.countDown();
                connection.greet(peer, "250 localhost");
                connection.acceptMessages(peer);
            }
        }); RecordingSmtpServer secondary = cleared ? new RecordingSmtpServer() : null;
             Mailer selected = cleared ? builder(secondary.port()).buildMailer() : null) {
            final var configured = updateMailer(builder(primary.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withCoreSize(1).withMaxSize(1).build()));
            if (cleared) {
                configured.withFailoverMailer(selected, policy()).clearFailoverMailer();
            }
            try (Mailer ordinary = configured.buildMailer()) {
                try {
                    await(initialStarted);
                    failInitial.countDown();
                    await(replenished);
                    assertThat(primary.messages()).isEmpty();
                    ordinary.sync().sendMail(email());
                    assertThat(primary.messages()).hasSize(1);
                    if (cleared) {
                        assertThat(secondary.connectionCount()).isZero();
                    }
                } finally {
                    failInitial.countDown();
                }
            }
        }
    }

    @Test
    void backgroundOutageIsRespectedByForegroundSendsDuringBackoff() throws Exception {
        final CountDownLatch initialStarted = new CountDownLatch(1);
        final CountDownLatch releaseInitial = new CountDownLatch(1);
        final CountDownLatch failedConnectionClosed = new CountDownLatch(1);
        try (RecordingSmtpServer primary = new RecordingSmtpServer((peer, connection) -> {
            initialStarted.countDown();
            await(releaseInitial);
            peer.reply("421 unavailable");
            peer.expectClosed();
            failedConnectionClosed.countDown();
        }); RecordingSmtpServer secondary = new RecordingSmtpServer(); Mailer selected = builder(secondary.port()).buildMailer();
             Mailer initiating = updateMailer(builder(primary.port()), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withCoreSize(1).withMaxSize(1).build()))
                     .withFailoverMailer(selected, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build()).buildMailer()) {
            try {
                await(initialStarted);
                releaseInitial.countDown();
                await(failedConnectionClosed);
                // The server sees the close before the client necessarily publishes the failure.
                final long deadline = System.nanoTime() + SECONDS.toNanos(10);
                while (BackgroundConnectionTestAccess.isAllowed(initiating) && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertThat(BackgroundConnectionTestAccess.isAllowed(initiating))
                        .as("background connection failure was published").isFalse();
                for (int attempt = 0; attempt < 3; attempt++) {
                    initiating.sync().sendMail(email());
                }
                assertThat(primary.connectionCount()).isEqualTo(1);
                assertThat(secondary.messages()).hasSize(3);
            } finally {
                releaseInitial.countDown();
            }
        }
    }

    private static Email template(final String name) {
        return MAIL.emailBuilder().startingBlank().from(name + "@example.test").withHeader("X-Relay", name)
                .withRecipients(SimpleJavaMail.fromDefaults().recipientBuilder().withName(null).withAddress(name + "-maintainer@example.test").withType(RecipientType.BCC).build()).buildEmail();
    }

    private static void assertSelectedTemplate(final RecordingSmtpServer server, final String owner) {
        assertThat(server.messages()).hasSize(1);
        assertThat(new String(server.messages().get(0), UTF_8)).contains("X-Relay: " + owner).contains("From: " + owner + "@example.test");
        assertThat(server.commands()).contains("RCPT TO:<" + owner + "-maintainer@example.test>", "RCPT TO:<receiver@example.test>");
    }
}
