package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.batchsupport.BatchSupport;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;

import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Keep real deadline checks separate from the tick-by-tick replays. */
@Timeout(15)
class PoolWaitDeadlineTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void providerCheckCanUseTheLastInstantEvenForAnIdleLease(final boolean warm) throws Exception {
        final var time = new AtomicLong();
        final var pools = new BatchSupport();
        final var group = UUID.randomUUID();
        final var session = mock(Session.class);
        final var transport = mock(Transport.class);
        when(session.getProperties()).thenReturn(new Properties());
        when(session.getTransport()).thenReturn(transport);
        when(transport.isConnected()).thenReturn(true);
        final var limits = new MailSendRateLimiter(new SendingRateLimit(1, Duration.ofMinutes(1)), null, true);
        final var settings = mock(OperationalConfig.class);
        when(settings.getConnectionPoolMaxSize()).thenReturn(1);
        when(settings.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofSeconds(2));
        when(settings.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMinutes(1));
        when(settings.getConnectionPoolExpireAfterCreation()).thenReturn(null);
        when(settings.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
        pools.registerToCluster(settings, group, session, limits);
        final var pin = pools.selectTransport(group, session, true, null);
        try (var control = new MailSendControl(Duration.ofSeconds(30), mock(ScheduledExecutorService.class));
             var resolver = mockStatic(MailTransportLifecycleResolver.class)) {
            if (warm) {
                pin.acquireTransport(null).signalTransportUsed();
            }
            resolver.when(() -> MailTransportLifecycleResolver.requireAbortSupport(session)).thenAnswer(check -> {
                time.addAndGet(SECONDS.toNanos(2));
                return null;
            });
            final var handoff = new PoolAllowanceHandoff(pin, control, MailSendDiagnosticsRecorder.unobserved(), time::get);
            try (var reservation = limits.reserve(1, control)) {
                assertThatThrownBy(() -> {
                    try (var unused = handoff.borrow(PoolConnectionObserver.NONE, reservation)) {
                        throw new AssertionError("A late connection was accepted");
                    }
                }).isInstanceOf(BatchTransportException.class).hasRootCauseInstanceOf(TimeoutException.class);
            }
            resolver.verify(() -> MailTransportLifecycleResolver.requireAbortSupport(session));
            if (!warm) {
                verify(session, never()).getTransport();
            }
            try (var next = limits.reserve(1, control)) {
                pin.acquireTransport(null).signalTransportUsed();
                next.commit(control);
            }
        } finally {
            pools.shutdownConnectionPools(session).get(5, SECONDS);
        }
    }

    @Test
    void overallDeadlineDuringTheWakeEndsAcquisitionBeforeAnyRateWait() throws Exception {
        final var pool = mock(SelectedPoolTransport.class);
        when(pool.startBorrowing(any())).thenReturn(mock(SelectedPoolTransport.BorrowingBudget.class));
        final var turn = mock(SendingAllowance.Reservation.class);
        final var timers = Executors.newSingleThreadScheduledExecutor();
        final var diagnostics = new MailSendDiagnosticsRecorder(System::nanoTime);
        when(pool.getSendingAllowance()).thenReturn(mock(SendingAllowance.class));
        try (var control = new MailSendControl(Duration.ofMillis(500), timers)) {
            doAnswer(call -> {
                ReplayBarrier.awaitState(control::isStopRequested, "actual deadline alarm during a pool wait");
                return null;
            }).when(pool).awaitCapacity(any(), any(), any());
            diagnostics.startConnectionAcquisition();
            final var handoff = new PoolAllowanceHandoff(pool, control, diagnostics, System::nanoTime);
            assertThatThrownBy(() -> handoff.borrow(PoolConnectionObserver.NONE, turn)).isInstanceOf(MailSendTimeoutException.class);
            verify(pool).awaitCapacity(any(), any(), any());
            verify(turn, never()).resumeAfterPool(any(), any());
            assertThat(diagnostics.finish(false).getConnectionAcquisition().isFailureObservedHere()).isTrue();
        } finally {
            timers.shutdownNow();
            ReplayBarrier.awaitTermination(timers);
        }
    }
}
