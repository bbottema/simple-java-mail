package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendException;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionReceipt;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.AsyncQueueConfig;
import org.simplejavamail.api.mailer.config.AsyncQueueOverflowPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.mailer.internal.MailSendOperation.Turn;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

/** A retry can lose its logical claim while the worker still owes the supplying executor a place. */
@Timeout(25)
class MailSendRetryHandoffTest {
    private enum Winner { STARTUP_FAILURE, CANCELLATION, DEADLINE }
    private enum Pickup { BEFORE_START, BEFORE_READ, AFTER_READ }

    private final MailSendExecutor executor = new MailSendExecutor(2, 0,
            new AsyncQueueConfig(1, AsyncQueueOverflowPolicy.REJECT, Duration.ofSeconds(1)));
    private final CountDownLatch buffered = new CountDownLatch(1);
    private final CountDownLatch returnFactory = new CountDownLatch(1);
    private final CountDownLatch handoffEnded = new CountDownLatch(1);
    private final CountDownLatch atRead = new CountDownLatch(1);
    private final CountDownLatch releaseWorker = new CountDownLatch(1);
    private final RejectedExecutionException rejected = new RejectedExecutionException("retry factory failed");
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger reports = new AtomicInteger();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicReference<Throwable> reported = new AtomicReference<>();
    private final AtomicReference<Throwable> workerFailure = new AtomicReference<>();
    private final AtomicReference<MailSendOperation<?>> captured = new AtomicReference<>();
    private final AtomicReference<MailSubmissionException> latest = new AtomicReference<>();

    private final CountDownLatch firstFactory = new CountDownLatch(1);
    private final CountDownLatch declineFirst = new CountDownLatch(1);

    @Test
    void cancellationRemovesQueuedTaskWhileOriginalFactoryStillBlocked() throws Exception {
        cancelledDuringFactory(false, false);
    }

    @Test
    void cancellationBeforeADeclinedWorkerIsRecheckedAfterEnqueue() throws Exception {
        // Keep one worker occupied. The JDK can then buffer the retry after its factory
        // declines, without starting another worker to remove the obsolete turn.
        final var busy = new CountDownLatch(1);
        executor.execute(() -> {
            busy.countDown();
            await(releaseWorker, "finish unrelated work");
        });
        final var owner = borrower(2, Winner.CANCELLATION, Pickup.BEFORE_READ, true);
        final var work = temporaryRefusals(2);
        final var operation = owner.<MailSubmissionReceipt>beginAsync(value -> reports.incrementAndGet(), failure -> reports.incrementAndGet());
        final var send = operation.handle();
        try {
            await(busy, "one worker occupied");
            operation.schedule(() -> operation.executeRetrying(work));
            await(firstFactory, "retry admitted before enqueue");
            assertThat(executor.getQueue()).isEmpty();
            send.requestCancellation();
            final var failure = await(send.getCompletion().handle((value, error) -> error), "report before enqueue");
            assertOutcome(Winner.CANCELLATION, failure, latest.get());
            declineFirst.countDown();
            await(handoffEnded, "factory declined the retry worker");
            assertPlaces(owner, 2);
            assertThat(reports).hasValue(1);
            verify(work).execute();
            verify(work).close();
        } finally {
            declineFirst.countDown();
            releaseWorker.countDown();
            returnFactory.countDown();
            send.requestCancellation();
            executor.shutdown();
            awaitTermination(executor);
            await(owner.shutdown(), "borrower shutdown");
        }
    }

    @Test
    void cancellationBeforeEnqueueWorkerOnTime() throws Exception {
        cancelledDuringFactory(true, false);
    }

    @Test
    void cancellationBeforeEnqueueWorkerLate() throws Exception {
        cancelledDuringFactory(true, true);
    }

    @Test
    void rejectedRetryKeepsItsPlaceWhenWorkerExitsBeforeReporting() throws Exception {
        final var work = temporaryRefusals(2);
        final var owner = borrower(2, Winner.STARTUP_FAILURE, Pickup.AFTER_READ);
        final var operation = owner.<MailSubmissionReceipt>beginAsync(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
        });
        final var send = operation.handle();
        final var outcome = send.getCompletion().handle((value, error) -> error);
        final var unblock = holdReporter(owner);
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            await(buffered, "retry buffered by the original factory call");
            executor.execute(() -> { });
            await(atRead, "worker read the live operation");
            assertThat(captured.get()).isSameAs(operation);
            final var refusal = latest.get();
            returnFactory.countDown();

            // The starter has frozen the failure. A cancellation or a late task read cannot replace it.
            awaitState(() -> refusal.getSuppressed().length > 0, "factory rejection attached to the refusal");
            send.requestCancellation();
            releaseWorker.countDown();
            assertWaitingForReporter();
            assertThat(outcome).isNotDone();
            assertThat(reports).hasValue(0);
            assertThatThrownBy(() -> owner.reserveRetry(operation, Duration.ZERO))
                    .isInstanceOfSatisfying(MailerException.class, failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));

            unblock.countDown();
            assertOutcome(Winner.STARTUP_FAILURE, await(outcome, "terminal report"), refusal);
            assertPlaces(owner, 3);
            try (var permit = owner.reserveRetry(operation, Duration.ZERO)) {
                assertThat(permit).isNotNull();
            }
            await(owner.shutdown(), "borrower shutdown");
            assertThat(reports).hasValue(1);
            assertThat(reported.get()).isSameAs(refusal);
            assertThat(attempts).hasValue(1);
            verify(work).execute();
            verify(work).failed();
            verify(work).close();
        } finally {
            unblock.countDown();
            releaseWorker.countDown();
            returnFactory.countDown();
            send.requestCancellation();
            executor.shutdown();
            awaitTermination(executor);
            await(owner.shutdown(), "owner shutdown");
        }
    }

    private CountDownLatch holdReporter(final MailSendOperations owner) {
        final var busy = new CountDownLatch(1);
        final var unblock = new CountDownLatch(1);
        owner.completeUnstarted(null, () -> {
            busy.countDown();
            await(unblock, "release the unrelated reporting callback");
        });
        await(busy, "reporter occupied");
        return unblock;
    }

    private void assertWaitingForReporter() throws InterruptedException {
        awaitState(() -> executor.admission.pendingCompletionCount() == 1
                || executor.admission.availablePlaces() == 3, "worker returned");
        assertThat(workerFailure.get()).isNull();
        assertThat(executor.admission.pendingCompletionCount()).isOne();
        assertThat(executor.admission.availablePlaces()).isEqualTo(2);
    }

    private void cancelledDuringFactory(final boolean beforeEnqueue, final boolean lateWorker) throws Exception {
        final var work = temporaryRefusals(2);
        final var owner = borrower(2, Winner.CANCELLATION, Pickup.BEFORE_READ, true);
        final var operation = owner.<MailSubmissionReceipt>beginAsync(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
        });
        final var send = operation.handle();
        final var outcome = send.getCompletion().handle((value, error) -> error);
        final var unblock = holdReporter(owner);
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            if (!beforeEnqueue) declineFirst.countDown();
            await(beforeEnqueue ? firstFactory : buffered, "factory active");
            assertThat(executor.getQueue()).hasSize(beforeEnqueue ? 0 : 1);
            send.requestCancellation();
            assertThat(executor.getQueue()).isEmpty();
            assertThat(executor.admission.pendingCompletionCount()).isEqualTo(beforeEnqueue ? 0 : 1);
            assertThat(executor.admission.availablePlaces()).isEqualTo(2);
            assertThat(handoffEnded.getCount()).isOne();
            assertThat(outcome).isNotDone();
            assertThatThrownBy(() -> owner.reserveRetry(operation, Duration.ZERO))
                .isInstanceOfSatisfying(MailerException.class, failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
            if (lateWorker) {
                unblock.countDown();
                assertOutcome(Winner.CANCELLATION, await(outcome, "report before enqueue"), latest.get());
                assertPlaces(owner, 2);
            }
            if (beforeEnqueue) {
                declineFirst.countDown();
                await(buffered, "executor enqueued the retired retry");
                assertThat(executor.getQueue()).hasSize(1);
                executor.execute(() -> { });
                await(atRead, "worker took the already retired wrapper");
                assertThat(workerFailure.get()).isNull();
                assertPlaces(owner, 2);
                releaseWorker.countDown();
                if (lateWorker) {
                    awaitState(() -> executor.admission.availablePlaces() == 3, "late worker returned place");
                } else {
                    assertWaitingForReporter();
                }
                assertThat(captured.get()).isNull();
            }
            unblock.countDown();
            final var cancellation = await(outcome, "report returned");
            assertOutcome(Winner.CANCELLATION, cancellation, latest.get());
            assertPlaces(owner, 3);
            assertThat(handoffEnded.getCount()).isOne();
            try (var permit = owner.reserveRetry(operation, Duration.ZERO)) {
                assertThat(permit).isNotNull();
            }
            returnFactory.countDown();
            await(handoffEnded, "factory finally threw");
            await(owner.shutdown(), "borrower shutdown");
            assertThat(reports).hasValue(1);
            assertThat(reported.get()).isSameAs(cancellation);
            assertThat(attempts).hasValue(1);
            assertPlaces(owner, 3);
            verify(work).execute();
            verify(work).failed();
            verify(work).close();
        } finally {
            unblock.countDown();
            declineFirst.countDown();
            releaseWorker.countDown();
            returnFactory.countDown();
            send.requestCancellation();
            executor.shutdown();
            awaitTermination(executor);
            await(owner.shutdown(), "owner shutdown");
        }
    }

    @Test
    void secondTurnStartupFailureBeforeStart() throws Exception {
        contest(2, Winner.STARTUP_FAILURE, Pickup.BEFORE_START);
    }

    @Test
    void secondTurnCancellationBeforeRead() throws Exception {
        contest(2, Winner.CANCELLATION, Pickup.BEFORE_READ);
    }

    @Test
    void secondTurnStartupFailureAfterRead() throws Exception {
        contest(2, Winner.STARTUP_FAILURE, Pickup.AFTER_READ);
    }

    @Test
    void thirdTurnStartupFailureAfterRead() throws Exception {
        contest(3, Winner.STARTUP_FAILURE, Pickup.AFTER_READ);
    }

    @Test
    void secondTurnCancellationAfterRead() throws Exception {
        contest(2, Winner.CANCELLATION, Pickup.AFTER_READ);
    }

    @Test
    void thirdTurnCancellationAfterRead() throws Exception {
        contest(3, Winner.CANCELLATION, Pickup.AFTER_READ);
    }

    @Test
    void secondTurnDeadlineAfterRead() throws Exception {
        contest(2, Winner.DEADLINE, Pickup.AFTER_READ);
    }

    @Test
    void thirdTurnDeadlineAfterRead() throws Exception {
        contest(3, Winner.DEADLINE, Pickup.AFTER_READ);
    }

    @SuppressWarnings("unchecked")
    private MailSendOperation.RetryingWork<MailSubmissionReceipt> temporaryRefusals(final int turn) throws Exception {
        final MailSendOperation.RetryingWork<MailSubmissionReceipt> work = mock(MailSendOperation.RetryingWork.class);
        when(work.execute()).thenAnswer(call -> {
            // Each provider entry produces distinct evidence. Only the most recent 451 may survive.
            if (attempts.incrementAndGet() >= turn) {
                throw new AssertionError("a retired worker re-entered the provider");
            }
            final var receipt = mock(MailSubmissionReceipt.class);
            when(receipt.getStatus()).thenReturn(MailSubmissionStatus.REJECTED);
            when(receipt.getSmtpResponse()).thenReturn(Optional.of(new SmtpServerResponse(451, "temporary")));
            latest.set(new MailSubmissionException("refused", new MessagingException(), receipt));
            return MailSendOperation.RetryResult.retry(Duration.ZERO);
        });
        when(work.lastFailure()).thenAnswer(call -> latest.get());
        return work;
    }

    private void contest(final int turn, final Winner winner, final Pickup pickup) throws Exception {
        final var work = temporaryRefusals(turn);
        final var owner = borrower(turn, winner, pickup);
        final var operation = owner.<MailSubmissionReceipt>beginAsync(value -> reports.incrementAndGet(), failure -> {
            reports.incrementAndGet();
            reported.set(failure);
        });
        final var budget = operation.control().pauseDeadline();
        final var send = operation.handle();
        final var outcome = send.getCompletion().handle((value, error) -> error);
        try {
            operation.schedule(() -> operation.executeRetrying(work));
            await(buffered, "retry waiting in the original factory call");
            assertThat(executor.getQueue()).hasSize(1);
            final Runnable taken;
            if (pickup == Pickup.BEFORE_START) {
                // Stand in for the JDK between taking the real wrapper and calling run().
                taken = executor.getQueue().remove();
            } else {
                taken = null;
                executor.execute(() -> { }); // The peer supplies the worker that picks up our buffered retry.
                await(atRead, "worker reached the disputed read");
                assertThat(workerFailure.get()).isNull();
                assertThat(captured.get()).isSameAs(pickup == Pickup.AFTER_READ ? operation : null);
            }
            assertThat(outcome).isNotDone();
            assertThat(attempts).hasValue(turn - 1);
            assertThat(reports).hasValue(0);
            assertPlaces(owner, 2);
            assertThatThrownBy(() -> owner.reserveRetry(operation, Duration.ZERO))
                    .isInstanceOfSatisfying(MailerException.class, failure -> assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY));
            final var refusal = latest.get();
            budget.close();
            if (winner == Winner.STARTUP_FAILURE) {
                returnFactory.countDown();
            } else if (winner == Winner.CANCELLATION) {
                send.requestCancellation();
            }
            final Throwable failure = await(outcome, "terminal report while the worker is held");
            assertOutcome(winner, failure, refusal);
            if (winner != Winner.STARTUP_FAILURE) {
                assertThat(handoffEnded.getCount()).isOne();
                returnFactory.countDown();
            }
            await(handoffEnded, "original retry handoff exited");
            try (var permit = owner.reserveRetry(operation, Duration.ZERO)) {
                assertThat(permit).isNotNull();
            }
            await(owner.shutdown(), "borrower drained before the worker returned");
            awaitState(() -> !operation.retains(owner), "reporter exited the operation");
            assertPlaces(owner, taken != null ? 3 : 2);
            assertThat(reports).hasValue(1);
            assertThat(reported.get()).isSameAs(failure);
            if (taken != null) {
                try (var reads = mockStatic(Turn.class)) {
                    taken.run();
                    executor.afterExecute(taken, null);
                    reads.verifyNoInteractions();
                }
            } else {
                releaseWorker.countDown();
                awaitState(() -> executor.admission.availablePlaces() >= 3, "worker returned the last place");
                assertThat(captured.get()).isSameAs(pickup == Pickup.AFTER_READ ? operation : null);
            }
            assertPlaces(owner, 3);
            assertThat(workerFailure.get()).isNull();
            assertThat(reports).hasValue(1);
            assertThat(reported.get()).isSameAs(failure);
            assertOutcome(winner, failure, refusal);
            assertThat(attempts).hasValue(turn - 1);
            verify(work, times(turn - 1)).execute();
            verify(work).failed();
            verify(work).close();
        } finally {
            returnFactory.countDown();
            releaseWorker.countDown();
            send.requestCancellation();
            executor.shutdown();
            awaitTermination(executor);
            await(owner.shutdown(), "retry borrower shutdown");
        }
    }

    private MailSendOperations borrower(final int turn, final Winner winner, final Pickup pickup) {
        return borrower(turn, winner, pickup, false);
    }

    private MailSendOperations borrower(final int turn, final Winner winner, final Pickup pickup, final boolean holdFactory) {
        final var config = mock(OperationalConfig.class);
        final var facade = mock(MailSendExecutor.class, delegatesTo(executor));
        when(config.getExecutorService()).thenReturn(facade);
        when(config.isExecutorServiceIsUserProvided()).thenReturn(true);
        when(config.getMailSendTimeout()).thenReturn(winner == Winner.DEADLINE ? Duration.ofSeconds(1) : null);
        when(config.getMailSendRetryPolicy()).thenReturn(MailSendRetryPolicy.builder().withWaitingCapacity(1).build());
        final var calls = new AtomicInteger();
        doAnswer(call -> {
            final Turn task = call.getArgument(0);
            if (calls.incrementAndGet() < turn) {
                task.run(); // Earlier refusals run inline. Each retry still uses the real ticket and dispatcher.
            } else {
                try {
                    executor.execute(task);
                } finally {
                    handoffEnded.countDown();
                }
            }
            return null;
        }).when(facade).execute(any(Turn.class));
        executor.setThreadFactory(task -> {
            switch (requests.incrementAndGet()) {
                case 1:
                    if (holdFactory) {
                        firstFactory.countDown();
                        await(declineFirst, "allow enqueue");
                    }
                    return null; // The JDK buffers the retry and tries the factory again.
                case 2:
                    buffered.countDown();
                    await(returnFactory, "let the original factory throw");
                    throw rejected;
                case 3: return new Thread(() -> runWorker(task, pickup), "retry peer");
                default: throw new AssertionError("unexpected worker request");
            }
        });
        return new MailSendOperations(config);
    }

    // Holding the control monitor here would also block the reporter in MailSendControl.close().
    // Intercept only this worker's read, retaining the actual turn, operation and claim decision.
    private void runWorker(final Runnable task, final Pickup pickup) {
        try (var reads = mockStatic(Turn.class)) {
            reads.when(() -> Turn.readOperation(any(Turn.class))).thenAnswer(call -> {
                if (pickup == Pickup.BEFORE_READ) {
                    holdWorker();
                }
                captured.set((MailSendOperation<?>) call.callRealMethod());
                if (pickup == Pickup.AFTER_READ) {
                    holdWorker();
                }
                return captured.get();
            });
            task.run();
        } catch (Throwable failure) {
            workerFailure.set(failure);
            atRead.countDown();
        }
    }

    private void holdWorker() {
        atRead.countDown();
        await(releaseWorker, "let the losing worker finish");
    }

    private void assertOutcome(final Winner winner, final Throwable failure, final MailSubmissionException refusal) {
        assertThat(failure).isInstanceOfSatisfying(MailSendException.class, error ->
                assertThat(error.getSubmissionReceipt()).containsSame(refusal.getSubmissionReceipt().orElseThrow()));
        if (winner == Winner.STARTUP_FAILURE) {
            assertThat(failure).isSameAs(refusal);
            assertThat(refusal.getSuppressed()).singleElement().satisfies(cause ->
                    assertThat(cause.getSuppressed()).containsExactly(rejected));
        } else {
            assertThat(failure).isInstanceOf(winner == Winner.CANCELLATION ? MailSendCancelledException.class : MailSendTimeoutException.class);
            assertThat(failure.getCause()).isSameAs(refusal);
            assertThat(refusal.getSuppressed()).isEmpty();
        }
    }

    private void assertPlaces(final MailSendOperations borrower, final int available) throws InterruptedException {
        assertThat(executor.isShutdown()).isFalse();
        assertThat(executor.getQueue()).isEmpty();
        assertThat(executor.admission.pendingCompletionCount()).isZero();
        assertThat(executor.admission.availablePlaces()).isEqualTo(available);
        try (var first = executor.admission.reserve(0, 0, borrower.timers(), () -> true);
             var second = executor.admission.reserve(0, 0, borrower.timers(), () -> true);
             var last = executor.admission.reserve(0, 0, borrower.timers(), () -> true)) {
            assertThat(first).isNotNull();
            assertThat(second).isNotNull();
            assertThat(last != null).isEqualTo(available == 3);
            assertThat(executor.admission.availablePlaces()).isZero();
        }
    }
}
