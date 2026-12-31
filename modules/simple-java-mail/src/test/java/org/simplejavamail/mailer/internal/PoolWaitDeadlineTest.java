package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.api.mailer.spi.ContentRequirement;
import org.simplejavamail.api.mailer.spi.DeliveryEnvelope;
import org.simplejavamail.api.mailer.spi.PreparedMail;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.batchsupport.BatchSupport;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;
import org.simplejavamail.mailer.internal.util.TransportRunner;

import java.time.Duration;
import java.util.Arrays;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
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

    private enum AtGrant { LAST_INSTANT, EXPIRED, EXPIRES_AFTER_GRANT }

    @ParameterizedTest
    @EnumSource(AtGrant.class)
    void onlyALiveRateGrantResumesBorrowing(final AtGrant order) throws Exception {
        final var account = new MailSendRateLimiter(new SendingRateLimit(1, Duration.ofHours(1)), null, true);
        final var timers = mock(ScheduledExecutorService.class);
        final long rejoinedAt = SECONDS.toNanos(1);
        final long deadline = SECONDS.toNanos(5);
        final var granted = new AtomicBoolean();
        final var elapsed = new AtomicLong();
        final var diagnostics = new MailSendDiagnosticsRecorder(elapsed::get);
        final var earlier = mock(SendingAllowance.PoolWait.class);
        final var pool = mock(SelectedPoolTransport.class);
        final var budget = mock(SelectedPoolTransport.BorrowingBudget.class);
        final var lease = mock(LifecycleDelegatingTransport.class);
        when(pool.getSendingAllowance()).thenReturn(account);
        when(pool.startBorrowing(any())).thenReturn(budget);
        when(pool.hasCapacity()).thenReturn(true);
        when(pool.tryAcquireTransport(any(), any(), any())).thenReturn(null, lease);
        when(lease.getTransport()).thenReturn(mock(Transport.class));
        when(budget.pauseForRate()).thenAnswer(call -> {
            elapsed.set(rejoinedAt);
            return true;
        });
        // The invoice checks an older, still blocked request inside the limiter. Its own
        // deadline can elapse during that check, before the scheduler signals a stop.
        when(earlier.precedenceNanos()).thenAnswer(call -> {
            elapsed.compareAndSet(rejoinedAt, order == AtGrant.EXPIRED ? deadline : deadline - 1);
            return 0L;
        });
        try (var control = spy(new MailSendControl(Duration.ofSeconds(5), timers));
             var other = new MailSendControl(null, timers);
             var older = account.reserve(1, other)) {
            doAnswer(call -> {
                granted.set(true);
                return null;
            }).when(budget).rateGranted();
            doAnswer(call -> {
                if (granted.get() && order == AtGrant.EXPIRES_AFTER_GRANT) {
                    elapsed.set(deadline);
                }
                return deadline - elapsed.get();
            }).when(control).remainingNanos();
            older.yieldForPool(earlier);
            final var handoff = new PoolAllowanceHandoff(pool, control, diagnostics, elapsed::get);
            diagnostics.startConnectionAcquisition();
            final var failure = catchThrowable(() -> {
                try (var turn = account.reserve(1, control);
                     var borrowed = handoff.borrow(PoolConnectionObserver.NONE, turn)) {
                    diagnostics.connectionAcquired(borrowed.getTransport());
                }
            });
            final boolean live = order == AtGrant.LAST_INSTANT;
            final boolean expired = order == AtGrant.EXPIRED;
            if (live) {
                assertThat(failure).isNull();
                verify(lease).signalTransportUsed();
            } else {
                assertThat(failure).isInstanceOf(MailSendTimeoutException.class);
            }
            final var report = diagnostics.finish(live);
            assertThat(report.getRateLimitWait().isFailureObservedHere()).isEqualTo(expired);
            assertThat(report.getConnectionAcquisition().isFailureObservedHere()).isEqualTo(order == AtGrant.EXPIRES_AFTER_GRANT);
            final long endOfWait = expired ? deadline : deadline - 1;
            assertThat(report.getRateLimitWait().getElapsed()).isEqualTo(Duration.ofNanos(endOfWait - rejoinedAt));
            assertThat(report.getConnectionAcquisition().getElapsed())
                    .isEqualTo(Duration.ofNanos(rejoinedAt + (order == AtGrant.EXPIRES_AFTER_GRANT ? 1 : 0)));
            verify(budget, times(expired ? 0 : 1)).rateGranted();
            verify(pool, times(live ? 2 : 1)).tryAcquireTransport(any(), any(), any());
            try (var next = account.reserve(1, other)) {
                next.commit(other);
            }
        }
    }

    private enum BeforeCharge { LIVE, ELAPSED, CANCELLED }

    @ParameterizedTest
    @EnumSource(BeforeCharge.class)
    void elapsedDeadlineWhileWaitingToChargeTheProvider(final BeforeCharge mode) throws Exception {
        final var account = new MailSendRateLimiter(new SendingRateLimit(1, Duration.ofHours(1)), null, true);
        final var timers = mock(ScheduledExecutorService.class);
        final var timeLeft = new AtomicLong(SECONDS.toNanos(30));
        final var inspecting = new CountDownLatch(1);
        final var proceed = new CountDownLatch(1);
        final var sender = new AtomicReference<Thread>();
        final var threads = Executors.newFixedThreadPool(2);
        final var provider = mock(Transport.class);
        final var mail = PreparedMail.builder().withMimeMessage(mock(MimeMessage.class))
                .withRecipients(new Address[] {new InternetAddress("invoice@example.org")})
                .withContentRequirement(ContentRequirement.NORMAL).withDeliveryEnvelope(DeliveryEnvelope.builder().build()).build();
        try (var first = spy(new MailSendControl(Duration.ofSeconds(30), timers));
             var second = spy(new MailSendControl(null, timers))) {
            // The clock can expire even if the scheduler has yet to deliver the alarm.
            doAnswer(call -> timeLeft.get()).when(first).remainingNanos();
            try (var reservation = account.reserve(1, first)) {
                doAnswer(call -> {
                    inspecting.countDown();
                    ReplayBarrier.await(proceed, "release limiter inspection");
                    return call.callRealMethod();
                }).when(second).isStopRequested();
                final var next = threads.submit(() -> account.reserve(1, second));
                try {
                    ReplayBarrier.await(inspecting, "competing rate request");
                    final var send = threads.submit(() -> {
                        sender.set(Thread.currentThread());
                        try (var owned = reservation) {
                            return TransportRunner.sendPreparedMessageOnTransport(provider, mail, "invoice", "invoice",
                                    first, MailSendAttempt.unobserved(), owned);
                        }
                    });
                    ReplayBarrier.awaitState(() -> send.isDone() || waitingToCharge(sender.get()), "send awaiting rate accounting");
                    assertThat(send).isNotDone();
                    if (mode == BeforeCharge.ELAPSED) {
                        timeLeft.set(0);
                        assertThat(first.isStopRequested()).isFalse();
                    } else if (mode == BeforeCharge.CANCELLED) {
                        first.requestCancellation();
                    }
                    proceed.countDown();
                    if (mode != BeforeCharge.LIVE) {
                        final var failure = catchThrowable(() -> ReplayBarrier.await(send, "expired send"));
                        verify(provider, never()).sendMessage(any(), any());
                        assertThat(failure).hasCauseInstanceOf(mode == BeforeCharge.ELAPSED
                                ? MailSendTimeoutException.class : MailSendCancelledException.class);
                        try (var remaining = ReplayBarrier.await(next, "unused allowance returned")) {
                            remaining.commit(second);
                        }
                    } else {
                        ReplayBarrier.await(send, "send with time left");
                        verify(provider).sendMessage(any(), any());
                        assertThat(next).isNotDone();
                    }
                } finally {
                    proceed.countDown();
                    second.requestCancellation();
                }
            }
        } finally {
            threads.shutdownNow();
            ReplayBarrier.awaitTermination(threads);
        }
    }

    private static boolean waitingToCharge(final Thread sender) {
        return sender != null && sender.getState() == Thread.State.BLOCKED && Arrays.stream(sender.getStackTrace())
                .anyMatch(frame -> frame.getClassName().equals(MailSendRateLimiter.class.getName()) && frame.getMethodName().equals("commit"));
    }
}
