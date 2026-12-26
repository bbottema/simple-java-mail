package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.batchsupport.BatchSupport;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;

import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Force one miss, then separate the limiter's decisions from the worker reporting them. */
@Timeout(25)
class PoolRateTimingTest {
    private final BatchSupport pools = new BatchSupport();
    private final Session session = mock(Session.class);
    private final MailSendControl control = new MailSendControl(null, mock(ScheduledExecutorService.class));
    private final MailSendRateLimiter limiter = new MailSendRateLimiter(new SendingRateLimit(5, Duration.ofMinutes(1)), null, true);
    private final AtomicLong elapsed = new AtomicLong();
    private SelectedPoolTransport selected;
    private LifecycleDelegatingTransport holder;
    private SendingAllowance.Reservation reservation;
    private SendingAllowance.Reservation delayed;
    private Runnable beforeReturn = () -> { };
    private Runnable beforeReentry = () -> { };
    private Runnable beforeReportingWait = () -> { };
    private Runnable afterGrant = () -> { };
    private Runnable duringCleanup = () -> { };

    @BeforeEach
    void occupyOnlyPlace() throws Exception {
        final var transport = mock(Transport.class);
        when(session.getProperties()).thenReturn(new Properties());
        when(session.getTransport()).thenReturn(transport);
        when(transport.isConnected()).thenReturn(true);
        final var settings = mock(OperationalConfig.class);
        when(settings.getConnectionPoolMaxSize()).thenReturn(1);
        when(settings.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofSeconds(5));
        when(settings.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMinutes(1));
        when(settings.getConnectionPoolExpireAfterCreation()).thenReturn(null);
        when(settings.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
        final var group = UUID.randomUUID();
        pools.registerToCluster(settings, group, session, limiter);
        selected = pools.selectTransport(group, session, true, null);
        holder = selected.acquireTransport(null);
        reservation = limiter.reserve(1, control);
        // Keep the reservation's identity in the real FIFO. Only delay the two outside-lock calls.
        delayed = mock(SendingAllowance.Reservation.class, delegatesTo(reservation));
        doAnswer(call -> {
            beforeReentry.run();
            final Runnable publish = call.getArgument(1);
            final boolean granted = reservation.resumeAfterPool(control, () -> {
                beforeReportingWait.run();
                publish.run();
            });
            if (granted) {
                afterGrant.run();
            }
            return granted;
        }).when(delayed).resumeAfterPool(any(), any());
    }

    @AfterEach
    void release() throws Exception {
        if (reservation != null) {
            reservation.close();
        }
        if (holder != null) {
            holder.signalTransportUsed();
        }
        control.close();
        pools.shutdownConnectionPools(session).get(5, SECONDS);
    }

    @ParameterizedTest
    @CsvSource({"0,0", "0,2", "2,0", "1,2"})
    void onlyTimeBetweenReentryAndGrantCountsAsRateWaiting(final int wait, final int resumed) throws Exception {
        // The attempt clock wraps independently of the borrowing clock.
        final var recorder = new MailSendDiagnosticsRecorder(() -> Long.MAX_VALUE + elapsed.get());
        beforeReportingWait = () -> elapsed.addAndGet(SECONDS.toNanos(wait));
        afterGrant = () -> elapsed.addAndGet(SECONDS.toNanos(resumed));
        borrow(recorder);
        final var result = recorder.finish(true);
        final var telemetry = recorder.telemetryReport(true, false, null, null);
        assertThat(result.getElapsed()).isEqualTo(Duration.ofSeconds(wait + resumed));
        assertThat(result.getRateLimitWait().getElapsed()).isEqualTo(Duration.ofSeconds(wait));
        assertThat(result.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofSeconds(resumed));
        assertThat(result.getConnectionHistory()).singleElement()
                .satisfies(step -> assertThat(step.getElapsed()).isEqualTo(Duration.ofSeconds(resumed)));
        assertThat(telemetry.getRateLimitWait()).isEqualTo(result.getRateLimitWait().getElapsed());
        assertThat(telemetry.getConnectionAcquisition()).isEqualTo(result.getConnectionAcquisition().getElapsed());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stopIsAttributedToTheOwnerAtThatInstant(final boolean granted) {
        final var recorder = new MailSendDiagnosticsRecorder(elapsed::get);
        beforeReportingWait = () -> {
            elapsed.incrementAndGet();
            if (!granted) {
                control.requestCancellation();
            }
        };
        afterGrant = () -> {
            elapsed.addAndGet(2);
            control.requestCancellation();
            control.checkStopped();
        };
        duringCleanup = () -> elapsed.addAndGet(7);
        final var failure = catchThrowable(() -> borrow(recorder));
        assertThat(failure).isInstanceOf(MailSendCancelledException.class);
        final var report = recorder.finish(false);
        assertThat(report.getRateLimitWait().isFailureObservedHere()).isEqualTo(!granted);
        assertThat(report.getConnectionAcquisition().isFailureObservedHere()).isEqualTo(granted);
        assertThat(report.getRateLimitWait().getElapsed()).isEqualTo(Duration.ofNanos(1));
        assertThat(report.getCleanup().getElapsed()).isEqualTo(Duration.ofNanos(7));
        assertThat(report.getConnectionHistory()).singleElement()
                .satisfies(step -> assertThat(step.getElapsed()).isEqualTo(Duration.ofNanos(granted ? 2 : 0)));
        assertThat(recorder.telemetryReport(false, false, null, failure).getFailurePhase())
                .isEqualTo(granted ? "connection_acquisition" : "rate_limit_wait");
        assertThat(selected.hasCapacity()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void expiryAfterGrantIsAcquisitionEvenForTelemetryAlone(final boolean retainHistory) {
        final var recorder = MailSendDiagnosticsRecorder.builder().clock(elapsed::get).retainHistory(retainHistory).build();
        afterGrant = () -> elapsed.addAndGet(SECONDS.toNanos(5));
        duringCleanup = () -> elapsed.addAndGet(SECONDS.toNanos(7));
        final var failure = catchThrowable(() -> borrow(recorder));
        assertThat(failure).isInstanceOf(BatchTransportException.class);
        final var report = recorder.telemetryReport(false, false, null, failure);
        assertThat(report.getRateLimitWait()).isEqualTo(Duration.ZERO);
        assertThat(report.getConnectionAcquisition()).isEqualTo(Duration.ofSeconds(5));
        assertThat(report.getFailurePhase()).isEqualTo("connection_acquisition");
        assertThat(report.getCleanup()).isEqualTo(Duration.ofSeconds(7));
        assertThat(recorder.retainsConnectionHistory()).isEqualTo(retainHistory);
        if (retainHistory) {
            assertThat(recorder.finish(false).getConnectionHistory()).singleElement().satisfies(step -> {
                assertThat(step.isConnectionAcquired()).isFalse();
                assertThat(step.getElapsed()).isEqualTo(Duration.ofSeconds(5));
            });
        }
        selected.acquireTransport(null).signalTransportUsed();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void losingATimingSampleDoesNotInvalidateTheTurn(final boolean onReentry) throws Exception {
        final var ticks = new AtomicLong();
        final var recorder = new MailSendDiagnosticsRecorder(() -> {
            // The re-entry and grant decisions occur on opposite sides of beforeReportingWait.
            if (ticks.get() == (onReentry ? 1 : 2)) {
                throw new IllegalStateException("timing unavailable");
            }
            return ticks.get();
        });
        beforeReportingWait = () -> ticks.set(2);
        afterGrant = () -> ticks.set(3);
        beforeReentry = () -> ticks.set(1);
        borrow(recorder);
        assertThat(recorder.finish(true)).isNull();
        assertThat(recorder.telemetryReport(true, false, null, null).getElapsed()).isNull();
        assertThat(selected.hasCapacity()).isTrue();
    }

    @Test
    void waitingForAnotherGrantConsumesNoBorrowingTime() throws Exception {
        final var newsletter = new AtomicReference<SendingAllowance.Reservation>();
        final var rejoined = new CountDownLatch(1);
        final var worker = Executors.newSingleThreadExecutor();
        final var recorder = new MailSendDiagnosticsRecorder(elapsed::get);
        // The invoice has yielded and the pool is still full. Let the newsletter prepare first.
        beforeReturn = () -> {
            newsletter.set(limiter.reserve(1, control));
            elapsed.addAndGet(SECONDS.toNanos(1));
        };
        beforeReportingWait = rejoined::countDown;
        afterGrant = () -> elapsed.addAndGet(SECONDS.toNanos(1));
        try {
            final var borrowed = worker.submit(() -> {
                borrow(recorder);
                return recorder.finish(true);
            });
            await(rejoined, "invoice back in the rate queue");
            // This wait exceeds the entire pool limit. The worker must still have four seconds for its claim.
            elapsed.addAndGet(SECONDS.toNanos(8));
            assertThat(borrowed).isNotDone();
            newsletter.get().commit(control);
            final var report = await(borrowed, "borrow after newsletter submits");
            assertThat(report.getRateLimitWait().getElapsed()).isEqualTo(Duration.ofSeconds(8));
            assertThat(report.getConnectionAcquisition().getElapsed()).isEqualTo(Duration.ofSeconds(2));
            assertThat(report.getConnectionHistory()).singleElement()
                    .satisfies(step -> assertThat(step.getElapsed()).isEqualTo(Duration.ofSeconds(2)));
            assertThat(report.getElapsed()).isEqualTo(Duration.ofSeconds(10));
        } finally {
            if (newsletter.get() != null) {
                newsletter.get().close();
            }
            worker.shutdownNow();
            ReplayBarrier.awaitTermination(worker);
        }
    }

    @Test
    void unobservedHandoffCanRejoinWithoutCreatingTimingState() throws Exception {
        final var disabled = MailSendDiagnosticsRecorder.unobserved();
        afterGrant = elapsed::incrementAndGet;
        borrow(disabled);
        assertThat(disabled.finish(true)).isNull();
        assertThat(selected.hasCapacity()).isTrue();
    }

    @Test
    void progressOnlyStillPublishesOutsideTheLimiter() throws Exception {
        final var progress = mock(MailSendProgressRecorder.class);
        final var recorder = new MailSendDiagnosticsRecorder(null, progress);
        // A second thread must be able to take the limiter lock while progress is published.
        final var other = Executors.newSingleThreadExecutor();
        try {
            doAnswer(call -> {
                await(other.submit(limiter::wakeWaiters), "rate monitor available during progress publication");
                return null;
            }).when(progress).stage(any());
            borrow(recorder);
        } finally {
            other.shutdownNow();
            ReplayBarrier.awaitTermination(other);
        }
        final var order = inOrder(progress);
        order.verify(progress).stage(MailSendProgressStage.ACQUIRING_CONNECTION);
        order.verify(progress).stage(MailSendProgressStage.WAITING_FOR_RATE_LIMIT);
        order.verify(progress).stage(MailSendProgressStage.ACQUIRING_CONNECTION);
        assertThat(recorder.finish(true)).isNull();
    }

    private void borrow(final MailSendDiagnosticsRecorder recorder) throws Exception {
        final var pool = mock(SelectedPoolTransport.class, delegatesTo(selected));
        doAnswer(call -> {
            beforeReturn.run();
            holder.signalTransportUsed();
            holder = null;
            selected.awaitCapacity(control, call.getArgument(1), call.getArgument(2));
            return null;
        }).when(pool).awaitCapacity(any(), any(), any());
        recorder.startConnectionAcquisition();
        recorder.beginConnectionStep("relay", "localhost", 25);
        final var handoff = new PoolAllowanceHandoff(pool, control, recorder, elapsed::get);
        try (var lease = handoff.borrow(PoolConnectionObserver.NONE, delayed)) {
            recorder.connectionAcquired(lease.getTransport());
        } catch (Exception failure) {
            recorder.failed();
            recorder.startCleanup();
            duringCleanup.run();
            recorder.cleanupCompleted();
            throw failure;
        }
    }
}
