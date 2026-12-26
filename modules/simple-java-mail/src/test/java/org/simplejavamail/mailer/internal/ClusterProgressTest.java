package org.simplejavamail.mailer.internal;

import jakarta.mail.NoSuchProviderException;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.net.ConnectException;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Exercise the real pooled selector while another provider has yet to answer. */
@Timeout(35)
class ClusterProgressTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong(Long.MAX_VALUE - 500);
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    private enum Boundary { SELECTION, REGISTRATION, REPLACEMENT, PROPERTIES }

    @ParameterizedTest
    @EnumSource(Boundary.class)
    void anotherClusterCanSendDuringValidation(final Boundary boundary) throws Exception {
        final var calls = Executors.newSingleThreadExecutor();
        final var slowCluster = pool();
        final var member = mock(Session.class);
        final var checks = new AtomicInteger();
        final var unavailable = new NoSuchProviderException("No abort support");
        try (var relay = new RecordingSmtpServer();
             var ready = sender(relay.port(), pool());
             var slow = sender(1, slowCluster);
             var timed = new MailSendControl(Duration.ofMinutes(1), slow.operations().timers())) {
            final var batch = slow.poolModule();
            assertThat(ready.poolModule()).isSameAs(batch);
            final UUID key = slowCluster.getClusterKey();
            when(member.getProperties()).thenReturn(properties(boundary));
            when(member.getTransport()).thenAnswer(call -> {
                final int visit = checks.incrementAndGet();
                if (boundary != Boundary.PROPERTIES && visit == 1) {
                    hold();
                }
                if (boundary == Boundary.REPLACEMENT && visit == 1) {
                    return slow.getSession().getTransport();
                }
                throw unavailable;
            });

            try {
                if (boundary == Boundary.SELECTION || boundary == Boundary.REPLACEMENT) {
                    register(slow, key, member);
                } else {
                    // Passing validation for the original member requires the joining member to validate too.
                    batch.selectTransport(key, slow.getSession(), true, timed);
                }
                final var validation = calls.submit(() -> {
                    if (boundary == Boundary.REGISTRATION || boundary == Boundary.PROPERTIES) {
                        register(slow, key, member);
                    } else {
                        batch.selectTransport(key, slow.getSession(), true, timed);
                    }
                });
                await(blocked, "provider validation");
                final var message = mail.emailBuilder().startingBlank().fixingMessageId("<independent@example.test>")
                        .from("sender@example.org")
                        .to("receiver@example.org").withPlainText("unrelated cluster").buildEmail();
                final var receipt = await(ready.async().sendMail(message).getCompletion(), "delivery on a different cluster");
                assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
                assertThat(relay.messages()).hasSize(1);
                assertThat(validation).isNotDone();
                if (boundary == Boundary.REPLACEMENT) {
                    await(batch.shutdownConnectionPools(member), "retire checked registration");
                    register(slow, key, member);
                }
                release.countDown();
                assertThatThrownBy(() -> await(validation, "deadline failure")).hasRootCause(unavailable);
                assertThat(checks).hasValue(boundary == Boundary.REPLACEMENT ? 2 : 1);
            } finally {
                release.countDown();
                calls.shutdown();
                ReplayBarrier.awaitTermination(calls);
                if (batch.poolMembers(key).containsKey(member)) {
                    await(batch.shutdownConnectionPools(member), "retire test member");
                }
            }
        } finally {
            calls.shutdownNow();
        }
    }

    private void register(final MailerImpl owner, final UUID key, final Session session) {
        owner.poolModule().registerToCluster(owner.getOperationalConfig(), key, session, owner.sendingAllowance(),
                new PoolConnectionObserver() { }, null);
    }

    private Properties properties(final Boundary boundary) {
        if (boundary != Boundary.PROPERTIES) {
            return new Properties();
        }
        return new Properties() {
            @Override
            public String getProperty(final String name) {
                if ("mail.transport.protocol".equals(name)) {
                    hold();
                }
                return super.getProperty(name);
            }
        };
    }

    private void hold() {
        blocked.countDown();
        await(release, "allow the slow lookup to return");
    }

    @Test
    void dueRecheckCanSelectWhileTheOnlyOtherLeaseIsStillHeld() throws Exception {
        final var cluster = pool();
        final var calls = Executors.newSingleThreadExecutor();
        final var timers = mock(ScheduledThreadPoolExecutor.class);
        final var alarm = new AtomicReference<Runnable>();
        final var scheduled = new CountDownLatch(1);
        final var delay = new AtomicLong();
        when(timers.schedule(any(Runnable.class), anyLong(), eq(NANOSECONDS))).thenAnswer(call -> {
            alarm.set(call.getArgument(0));
            delay.set(call.getArgument(1));
            scheduled.countDown();
            return null;
        });
        final var interval = Duration.ofHours(1);
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(interval).build();
        try (var server = new RecordingSmtpServer();
             var busy = sender(server.port(), cluster);
             var primary = sender(1, cluster);
             var control = new MailSendControl(null, timers)) {
            final var operations = new MailSendOperations(primary.getOperationalConfig(), timers);
            final var stage = spy(primary);
            doReturn(operations).when(stage).operations();
            final var occupied = busy.poolModule().acquireTransport(cluster.getClusterKey(), busy.getSession(), true, null);
            try {
                primary.connectionObserver().connectionStarting().failed(new ConnectException("outage"));
                clock.addAndGet(100);
                final var selection = calls.submit(() -> stage.connectionCandidates(control,
                        new PoolCapacity.Selection(stage, policy, null), null, 0));
                await(scheduled, "blocked selector requests a recheck");
                assertThat(selection).isNotDone();
                assertThat(delay.get()).isEqualTo(interval.toNanos() - 100);
                clock.addAndGet(delay.get());
                alarm.get().run();
                final var choice = await(selection, "newly eligible destination").chosen;
                assertThat(choice.getConnectionObserver()).isSameAs(primary.connectionObserver());
                assertThat(server.messages()).isEmpty();
                // Inspection and selection did not take the right to try the connection.
                try (var visit = primary.definition().recovery.openVisit(policy);
                     var peer = primary.definition().recovery.openVisit(policy)) {
                    assertThat(visit.shouldAttemptConnection()).isTrue();
                    assertThat(peer.shouldAttemptConnection()).isFalse();
                    assertThat(primary.definition().recovery.allowsBackgroundConnections()).isFalse();
                }
            } finally {
                control.requestCancellation();
                occupied.signalTransportUsed();
                await(operations.shutdown(), "stop selector");
            }
        } finally {
            calls.shutdownNow();
            ReplayBarrier.awaitTermination(calls);
        }
    }

    private ConnectionPoolConfig pool() {
        return ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0)
                .withMaxSize(1).withClaimTimeout(Duration.ofSeconds(15)).build();
    }

    private MailerImpl sender(final int port, final ConnectionPoolConfig cluster) {
        return (MailerImpl) new MailerRegularBuilderImpl(mail.getConfig(), runtime)
                .withSMTPServer("localhost", port)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionPoolConfig(cluster)
                .buildMailer();
    }
}
