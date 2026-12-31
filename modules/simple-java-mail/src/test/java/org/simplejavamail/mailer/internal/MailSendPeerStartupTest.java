package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitMonitor;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

/** Another submission can retire or pick up a buffered turn while the original factory call is still open. */
@Timeout(25)
class MailSendPeerStartupTest {
    private final MailSendExecutor executor = new MailSendExecutor(2, 0,
            new AsyncQueueConfig(1, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    private final ExecutorService callers = Executors.newFixedThreadPool(2);
    private final CountDownLatch buffered = new CountDownLatch(1);
    private final CountDownLatch returnFactory = new CountDownLatch(1);
    private final CountDownLatch retire = new CountDownLatch(1);
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger reports = new AtomicInteger();
    private final AtomicInteger bodies = new AtomicInteger();
    private final AtomicReference<Throwable> reported = new AtomicReference<>();
    private final AtomicReference<Thread> reporter = new AtomicReference<>();
    private final RejectedExecutionException factoryFailure = new RejectedExecutionException("application factory failed");
    private final MailSendOperations owner;
    private final MailSendOperation<Integer> operation;

    MailSendPeerStartupTest() {
        final var config = mock(OperationalConfig.class);
        when(config.getExecutorService()).thenReturn(executor);
        when(config.getMailSendTimeout()).thenReturn(null);
        when(config.isExecutorServiceIsUserProvided()).thenReturn(true);
        owner = new MailSendOperations(config);
        operation = owner.beginAsync(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
            reporter.set(Thread.currentThread());
        });
    }

    @Test
    void peerStrandsBeforeCallerReturnsNull() throws Exception {
        strandBufferedTurn(false);
    }

    @Test
    void peerStrandsBeforeCallerThrows() throws Exception {
        strandBufferedTurn(true);
    }

    private void strandBufferedTurn(final boolean lateThrow) throws Exception {
        final var rescue = new CountDownLatch(1);
        final var peerThread = new AtomicReference<Thread>();
        executor.setThreadFactory(task -> {
            switch (requests.incrementAndGet()) {
                case 1: return null; // The JDK now queues the original turn and tries again.
                case 2:
                    buffered.countDown();
                    await(returnFactory, "return after the peer stranded the original turn");
                    if (lateThrow) {
                        throw new RejectedExecutionException("late original factory failure");
                    }
                    return null;
                case 3: throw factoryFailure; // The peer fails and tries to rescue the queued turn.
                case 4:
                    peerThread.set(Thread.currentThread());
                    rescue.countDown();
                    await(retire, "let the peer retire the stranded turn");
                    return null;
                default: throw new AssertionError("unexpected worker request");
            }
        });
        final var original = callers.submit(() -> operation.schedule(bodies::incrementAndGet));
        await(buffered, "original worker creation while queued");
        assertThat(executor.getQueue()).hasSize(1);
        final var peer = callers.submit(() -> assertThatThrownBy(() -> executor.execute(bodies::incrementAndGet))
                .isSameAs(factoryFailure));
        await(rescue, "peer attempted rescue");
        final Throwable failure;
        synchronized (executor.admission) {
            retire.countDown();
            awaitMonitor(peerThread.get(), executor.admission, MailSendAdmission.class, "leftExecutor");
            failure = awaitFailure();
            assertThat(failure).isInstanceOfSatisfying(MailerException.class,
                    error -> assertThat(error.getKind()).isEqualTo(MailFailureKind.CAPACITY));
            assertThat(failure.getSuppressed()).containsExactly(factoryFailure);
            assertThat(reporter.get()).isNotSameAs(peerThread.get());
            await(owner.shutdown(), "borrower drained while the peer still owes the place");
            awaitState(() -> !operation.retains(owner), "reporter exited the send");
            assertThat(original).isNotDone();
            assertSettled(failure, 2);

            returnFactory.countDown();
            await(original, "original factory reply lost to the peer");
            assertThat(peer).isNotDone();
            assertSettled(failure, 2);
        }
        await(peer, "peer returned the last place");
        assertThat(requests).hasValue(4);
        assertSettled(failure, 3);
    }

    @Test
    void wrapperStartedBeforeThrowButCallerClaimsFailure() throws Exception {
        final var worker = new AtomicReference<Thread>();
        final var factory = executor.getThreadFactory();
        executor.setThreadFactory(task -> {
            switch (requests.incrementAndGet()) {
                case 1: return null;
                case 2:
                    buffered.countDown();
                    await(returnFactory, "peer task ran on a real worker");
                    assertDoesNotThrow(() -> awaitMonitor(worker.get(), operation.control(), MailSendOperation.class, "runTurn"));
                    throw factoryFailure;
                case 3: return factory.newThread(task);
                default: throw new AssertionError("unexpected worker request");
            }
        });
        final var peer = callers.submit(() -> {
            await(buffered, "original turn queued");
            executor.execute(() -> {
                worker.set(Thread.currentThread());
                returnFactory.countDown();
            });
        });
        // The worker has started the physical wrapper and owns the place. Only the caller
        // can still claim the logical send while it holds this monitor during factory failure.
        synchronized (operation.control()) {
            operation.schedule(bodies::incrementAndGet);
            await(peer, "peer started a worker");
            awaitMonitor(worker.get(), operation.control(), MailSendOperation.class, "runTurn");
            await(owner.shutdown(), "caller finished the send");
            assertThat(reporter.get()).isSameAs(Thread.currentThread());
            assertThat(requests).hasValue(3);
            assertSettled(factoryFailure, 2);
        }
        awaitState(() -> executor.admission.availablePlaces() >= 3, "worker returned the last place");
        assertSettled(factoryFailure, 3);
    }

    private void assertSettled(final Throwable failure, final int places) throws Exception {
        assertThat(reports).hasValue(1);
        assertThat(bodies).hasValue(0);
        assertThat(reported.get()).isSameAs(failure);
        assertThat(awaitFailure()).isSameAs(failure);
        assertThat(operation.retains(owner)).isFalse();
        assertThat(executor.getQueue()).isEmpty();
        assertThat(executor.admission.availablePlaces()).isEqualTo(places);
        assertThat(executor.admission.pendingCompletionCount()).isZero();
    }

    private Throwable awaitFailure() throws Exception {
        return await(operation.handle().getCompletion().handle((value, error) -> error), "send failure");
    }

    @AfterEach
    void close() {
        buffered.countDown();
        returnFactory.countDown();
        retire.countDown();
        callers.shutdown();
        awaitTermination(callers);
        owner.shutdown();
        executor.shutdown();
        awaitTermination(executor);
    }
}
