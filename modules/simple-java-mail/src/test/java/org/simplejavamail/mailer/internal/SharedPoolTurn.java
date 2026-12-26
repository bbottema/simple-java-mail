package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.batch.BatchTransportException;
import org.simplejavamail.internal.batchsupport.BatchSupport;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Two one-place pools share an account. Hold the invoice thread after a real opening, before it resumes. */
final class SharedPoolTurn {
    enum Change {
        NONE, TAKEN, TAKEN_BEFORE_SUBSCRIPTION, CANCELLED, EXPIRED, RETIRED,
        EXPIRED_BEFORE_GRANT, EXPIRED_BEFORE_RESUME, EXPIRED_AFTER_GRANT
    }

    private final BatchSupport pools = new BatchSupport();
    private final FactorySendingLimits limits = new FactorySendingLimits();
    private final AtomicLong elapsed = new AtomicLong();
    private final CountDownLatch yielded = new CountDownLatch(1);
    private final CountDownLatch inspected = new CountDownLatch(1);
    private final CountDownLatch awake = new CountDownLatch(1);
    private final CountDownLatch proceed = new CountDownLatch(1);
    private final AtomicReference<Thread> follower = new AtomicReference<>();
    private final List<String> order = new CopyOnWriteArrayList<>();
    private final MailSendDiagnosticsRecorder diagnostics = spy(new MailSendDiagnosticsRecorder(elapsed::get));

    void run(final Change change, final ExecutionScenario.Replay replay) throws Exception {
        final var threads = Executors.newFixedThreadPool(2);
        final var invoices = registration();
        final var newsletters = registration();
        final var timers = mock(ScheduledExecutorService.class);
        try (var a = new MailSendControl(null, timers); var b = new MailSendControl(null, timers)) {
            final var peer = newsletters.getSendingAllowance();
            assertThat(invoices.getSendingAllowance()).isSameAs(peer);
            final var original = invoices.acquireTransport(null);
            final var invoice = threads.submit(() -> {
                sendInvoice(invoices, a, change);
                return null;
            });
            await(yielded, "invoice yielded for its full pool");
            try (var first = peer.reserve(1, b)) {
                if (replay != null) {
                    replay.observe("preparing", "peer");
                }
                original.signalTransportUsed();
                await(awake, "invoice suspended at capacity handoff");
                if (replay != null) {
                    replay.observe("after-return", invoice.isDone() ? "sender" : "peer");
                }
                if (change == Change.EXPIRED_BEFORE_GRANT) {
                    // Hold newsletter 1's grant. An expired invoice must fail before this grant is returned.
                    elapsed.set(SECONDS.toNanos(10));
                    proceed.countDown();
                    assertThatThrownBy(() -> await(invoice, "borrowing timeout before rate wait"))
                            .hasCauseInstanceOf(BatchTransportException.class);
                    assertThat(diagnostics.finish(false).getConnectionAcquisition().isFailureObservedHere()).isTrue();
                    return;
                }
                if (change == Change.EXPIRED_BEFORE_RESUME) {
                    // The clock stays fixed until the follower parks, even if its thread runs late.
                    elapsed.set(SECONDS.toNanos(10) - java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(50));
                }
                // Queue the follower before the first grant ends. A release must wake it to
                // inspect the invoice's published room even though the invoice is suspended.
                final var next = queueNewsletter(threads, newsletters, b);
                awaitState(() -> next.isDone() || waitingForTurn(follower.get()), "second newsletter queued");
                assertThat(next).isNotDone();
                order.add("first");
                first.commit(b);
                awaitState(() -> next.isDone() || inspected.getCount() == 0, "invoice precedence checked");
                awaitState(() -> next.isDone() || waitingForTurn(follower.get()), "next rate decision");
                if (replay != null) {
                    replay.observe("second", next.isDone() ? "done" : "waiting");
                }
                assertThat(next).isNotDone();
                changeWhileSuspended(change, invoices, a, invoice, next);
                verifyOrder(change, invoice, next, replay);
            }
        } finally {
            proceed.countDown();
            threads.shutdownNow();
            ReplayBarrier.awaitTermination(threads);
            if (change != Change.RETIRED) {
                pools.shutdownConnectionPools(invoices.getSession()).get(5, SECONDS);
            }
            pools.shutdownConnectionPools(newsletters.getSession()).get(5, SECONDS);
        }
    }

    private static boolean lostOpening(final Change change) {
        return change == Change.TAKEN || change == Change.TAKEN_BEFORE_SUBSCRIPTION;
    }

    private void changeWhileSuspended(final Change change, final SelectedPoolTransport invoices,
                                      final MailSendControl control, final Future<?> invoice, final Future<?> next) throws Exception {
        if (lostOpening(change)) {
            final var winner = invoices.acquireTransport(null);
            try {
                proceed.countDown();
                await(next, "second newsletter after the invoice parks again");
                assertThat(invoice).isNotDone();
            } finally {
                winner.signalTransportUsed();
            }
        } else if (change == Change.CANCELLED) {
            control.requestCancellation();
            await(next, "second newsletter after cancellation");
        } else if (change == Change.EXPIRED || change == Change.EXPIRED_BEFORE_RESUME) {
            elapsed.set(SECONDS.toNanos(10));
            if (change == Change.EXPIRED_BEFORE_RESUME) {
                // Only the wait budget changes. There is no new caller and the invoice stays paused.
                await(next, "first pool budget exhausted before the invoice resumes");
            }
        } else if (change == Change.RETIRED) {
            pools.shutdownConnectionPools(invoices.getSession()).get(5, SECONDS);
            await(next, "second newsletter after retirement");
        }
        proceed.countDown();
    }

    private void verifyOrder(final Change change, final Future<?> invoice, final Future<?> next,
                             final ExecutionScenario.Replay replay) throws Exception {
        if (change == Change.NONE || lostOpening(change)) {
            await(invoice, "invoice submission");
        } else {
            assertThatThrownBy(() -> await(invoice, "invoice stopped")).hasCauseInstanceOf(
                    change == Change.CANCELLED ? MailSendCancelledException.class : BatchTransportException.class);
            assertThat(diagnostics.finish(false).getConnectionAcquisition().isFailureObservedHere()).isTrue();
        }
        await(next, "second newsletter");
        if (replay != null) {
            replay.observe("resumed", order.get(1));
            replay.observe("released", order.get(2).equals("second") ? "free" : "busy");
        } else if (lostOpening(change)) {
            assertThat(order).containsExactly("first", "second", "sender");
        } else {
            assertThat(order).containsExactly("first", "second");
        }
    }

    private Future<?> queueNewsletter(final ExecutorService workers, final SelectedPoolTransport selected,
                                     final MailSendControl control) {
        return workers.submit(() -> {
            follower.set(Thread.currentThread());
            try (var second = selected.getSendingAllowance().reserve(1, control)) {
                final var connection = selected.acquireTransport(control);
                try {
                    order.add("second");
                    second.commit(control);
                } finally {
                    connection.signalTransportUsed();
                }
            }
        });
    }

    private static boolean waitingForTurn(final Thread thread) {
        return thread != null && thread.getState() == Thread.State.TIMED_WAITING
                && Arrays.stream(thread.getStackTrace()).anyMatch(frame -> frame.getMethodName().equals("waitForChange"));
    }

    private void sendInvoice(final SelectedPoolTransport selected, final MailSendControl control, final Change change) throws Exception {
        final var pin = mock(SelectedPoolTransport.class, delegatesTo(selected));
        doAnswer(call -> {
            final boolean room = selected.hasCapacity();
            if (Thread.currentThread() == follower.get()) {
                inspected.countDown();
            }
            return room;
        }).when(pin).hasCapacity();
        doAnswer(call -> {
            yielded.countDown();
            if (change == Change.TAKEN_BEFORE_SUBSCRIPTION) {
                pauseInvoice();
            }
            selected.awaitCapacity(control, call.getArgument(1), call.getArgument(2));
            if (change != Change.TAKEN_BEFORE_SUBSCRIPTION) {
                pauseInvoice();
            }
            return null;
        }).when(pin).awaitCapacity(any(), any(), any());
        diagnostics.startConnectionAcquisition();
        if (change == Change.EXPIRED_AFTER_GRANT) {
            doAnswer(call -> {
                call.callRealMethod();
                // The limiter has issued the turn. No pool call has started on the resumed thread yet.
                elapsed.addAndGet(SECONDS.toNanos(10));
                return null;
            }).when(diagnostics).resumeConnectionAcquisitionAt(anyLong());
        }
        try (var turn = selected.getSendingAllowance().reserve(2, control);
             var acquired = new PoolAllowanceHandoff(pin, control, diagnostics, elapsed::get)
                     .borrow(PoolConnectionObserver.NONE, turn)) {
            diagnostics.connectionAcquired(acquired.getTransport());
            order.add("sender");
            turn.commit(control);
        }
    }

    private void pauseInvoice() {
        awake.countDown();
        await(proceed, "resume the delayed invoice");
    }

    private SelectedPoolTransport registration() throws Exception {
        final var session = mock(Session.class);
        final var transport = mock(Transport.class);
        when(session.getProperties()).thenReturn(new Properties());
        when(session.getTransport()).thenReturn(transport);
        when(transport.isConnected()).thenReturn(true);
        final var config = mock(OperationalConfig.class);
        when(config.getConnectionPoolExpireAfterCreation()).thenReturn(null);
        when(config.getConnectionPoolMaxSize()).thenReturn(1);
        when(config.getConnectionPoolClaimTimeout()).thenReturn(Duration.ofSeconds(10));
        when(config.getConnectionPoolExpireAfter()).thenReturn(Duration.ofMinutes(1));
        when(config.getConnectionPoolLoadBalancingStrategy()).thenReturn(LoadBalancingStrategy.ROUND_ROBIN);
        final var cluster = UUID.randomUUID();
        final var limit = new SendingRateLimit(3, Duration.ofMinutes(1));
        pools.registerToCluster(config, cluster, session, limits.register("shared", limit, null, true, ignored -> { }));
        return pools.selectTransport(cluster, session, true, null);
    }
}
