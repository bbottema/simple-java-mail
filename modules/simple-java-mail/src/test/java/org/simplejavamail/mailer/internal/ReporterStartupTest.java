package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** A stopped send has already lost its execution turn when construction of the reporting thread fails. */
@Timeout(25)
class ReporterStartupTest {
    private final CountDownLatch releaseWorker = new CountDownLatch(1);
    private final CountDownLatch firstLaunch = new CountDownLatch(1);
    private final CountDownLatch failLaunch = new CountDownLatch(1);
    private final CountDownLatch inObserver = new CountDownLatch(1);
    private final CountDownLatch releaseObserver = new CountDownLatch(1);
    private final AtomicInteger launches = new AtomicInteger();
    private final List<MailSendOutcome> reports = new CopyOnWriteArrayList<>();
    private final List<Thread> reporters = new CopyOnWriteArrayList<>();
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final MailerImpl owner = (MailerImpl) mail.mailerBuilder().withTransportModeLoggingOnly(true)
            .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(2)
                    .withKeepAliveTime(Duration.ofMillis(100)).build())
            .withSendHandlers(MailSendHandlers.builder().withResultObserver(this::observe).build()).buildMailer();
    private final MailSendExecutor executor = (MailSendExecutor) owner.getOperationalConfig().getExecutorService();
    private final IllegalStateException unavailable = new IllegalStateException("reporter launch unavailable");
    private boolean throwInObserver;

    ReporterStartupTest() {
        final CountDownLatch occupied = new CountDownLatch(1);
        executor.execute(() -> {
            occupied.countDown();
            await(releaseWorker, "return ordinary worker");
        });
        await(occupied, "ordinary worker occupied");
    }

    @AfterEach
    void release() {
        failLaunch.countDown();
        releaseObserver.countDown();
        releaseWorker.countDown();
        owner.closeAsync();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oneFailureKeepsTheCancellationAndTheStartupError(final boolean error) throws Exception {
        final AssertionError original = new AssertionError("thread construction failed");
        final MailSubmission send = submit();
        throwInObserver = true;
        final var caller = cancelFromApplicationThread(send, attempt -> {
            if (attempt == 1) {
                if (error) { throw original; }
                throw unavailable;
            }
        });
        assertThat(await(caller, "cancellation returned before its observer")).isSameAs(error ? original : null);
        assertThat(launches).hasValue(2);
        // No subsequent cancellation or close can be necessary to start this report.
        await(inObserver, "recovered worker reporting");
        assertThat(executor.admission.availablePlaces()).isEqualTo(2);
        assertThat(send.getCompletion()).isNotDone();
        verifyReports(List.of(send));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherCancellationCanArriveDuringOrAfterFailedStartup(final boolean overlap) throws Exception {
        final MailSubmission first = submit();
        final MailSubmission second = submit();
        final var caller = cancelFromApplicationThread(first, attempt -> {
            if (attempt == 1) {
                firstLaunch.countDown();
                await(failLaunch, "allow the first launch to fail");
                throw unavailable;
            }
            if (!overlap) { throw unavailable; }
        });
        await(firstLaunch, "first worker under construction");
        if (overlap) { second.requestCancellation(); }
        assertThat(executor.admission.pendingCompletionCount()).isEqualTo(overlap ? 2 : 1);
        failLaunch.countDown();
        assertThat(await(caller, "cancellation returned")).isNull();
        assertThat(launches).hasValue(2);
        if (!overlap) { second.requestCancellation(); }
        await(inObserver, "first pending report");
        assertThat(executor.admission.pendingCompletionCount()).isOne();
        assertThat(executor.admission.availablePlaces()).isOne();
        verifyReports(List.of(first, second));
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void shutdownCanStartTheReporterAfterRepeatedDenial(final boolean closingFirst, final boolean overlap) throws Exception {
        final MailSubmission first = submit();
        final List<MailSubmission> sends = overlap ? List.of(first, submit()) : List.of(first);
        if (closingFirst) {
            final var existing = Thread.getAllStackTraces().keySet();
            owner.closeAsync();
            awaitState(() -> Thread.getAllStackTraces().entrySet().stream().anyMatch(worker ->
                    !existing.contains(worker.getKey()) && worker.getKey().getState() == Thread.State.WAITING
                            && Arrays.stream(worker.getValue()).anyMatch(frame -> frame.getClassName().equals(MailerImpl.class.getName())
                            && frame.getMethodName().equals("drainExecutorAndCloseConnectionPools"))), "cleanup waiting for admitted sends");
        }
        final var caller = cancelFromApplicationThread(first, attempt -> {
            firstLaunch.countDown();
            await(failLaunch, "allow the first launch to fail");
            throw unavailable;
        });
        await(firstLaunch, "first launch before worker creation");
        if (overlap) { sends.get(1).requestCancellation(); }
        assertThat(executor.admission.pendingCompletionCount()).isEqualTo(sends.size());
        assertThat(reports).isEmpty();
        failLaunch.countDown();
        assertThat(await(caller, "failed launch returned")).isNull();
        assertThat(launches).hasValue(2);
        if (!closingFirst) {
            assertThat(executor.admission.pendingCompletionCount()).isEqualTo(sends.size());
            owner.closeAsync();
        }
        await(inObserver, "cleanup started the reporter");
        releaseWorker.countDown();
        awaitState(() -> executor.getActiveCount() == 0, "ordinary worker returned");
        assertThat(owner.operations().shutdown()).isNotDone();
        assertThat(executor.admission.pendingCompletionCount()).isEqualTo(sends.size() - 1);
        assertThat(owner.closeAsync()).isNotDone();
        verifyReports(sends);
    }

    @Test
    void recoveringAWorkerPicksUpEachTerminalActionOnce() throws Exception {
        // Count actual terminal calls. The public result observer already ignores duplicate notifications.
        final List<Throwable> failures = new CopyOnWriteArrayList<>();
        final var operation = owner.operations().<Void>beginAsync(value -> {
            throw new AssertionError("retired turn completed successfully");
        }, failures::add);
        operation.schedule(() -> { throw new AssertionError("retired turn executed"); });
        final var send = operation.handle();
        final var caller = cancelFromApplicationThread(send, attempt -> {
            if (attempt == 1) { throw unavailable; }
        });
        assertThat(await(caller, "cancellation returned")).isNull();
        assertThat(launches).hasValue(2);
        final Throwable stopped = await(send.getCompletion().handle((v, failure) -> failure), "first result");
        assertThat(stopped).isInstanceOf(MailSendCancelledException.class);
        final CountDownLatch caughtUp = new CountDownLatch(1);
        owner.operations().completeUnstarted(null, caughtUp::countDown);
        await(caughtUp, "all earlier reports processed");
        assertThat(failures).containsExactly(stopped);
        releaseWorker.countDown();
        await(owner.closeAsync(), "one terminal release");
    }

    private MailSubmission submit() {
        return owner.async().sendMail(mail.emailBuilder().startingBlank().fixingMessageId("<report@example.org>")
                .from("sender@example.org").to("reader@example.org").withPlainText("queued").buildEmail());
    }

    private FutureTask<Throwable> cancelFromApplicationThread(final MailSend<?> send, final IntConsumer onLaunch) {
        final var result = new FutureTask<>(() -> catchThrowable(send::requestCancellation));
        final Thread caller = new Thread(result, "application cancellation") {
            @Override public ClassLoader getContextClassLoader() {
                if (Thread.currentThread() == this && Arrays.stream(getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(Thread.class.getName()) && frame.getMethodName().equals("<init>"))) {
                    assertThat(Thread.holdsLock(owner.operations()) || Thread.holdsLock(owner.operations().admissionMonitor())).isFalse();
                    onLaunch.accept(launches.incrementAndGet());
                }
                return super.getContextClassLoader();
            }
        };
        caller.setDaemon(true);
        caller.start();
        return result;
    }

    private void observe(final MailSendOutcome outcome) {
        reports.add(outcome);
        reporters.add(Thread.currentThread());
        inObserver.countDown();
        await(releaseObserver, "return the observer");
        if (throwInObserver) { throw new IllegalStateException("observer failed"); }
    }

    private void verifyReports(final List<MailSubmission> sends) throws Exception {
        assertThat(reports).hasSize(1);
        releaseObserver.countDown();
        for (int i = 0; i < sends.size(); i++) {
            final MailSubmission send = sends.get(i);
            final Throwable failure = await(send.getCompletion().handle((v, cause) -> cause), "cancellation delivered");
            assertThat(failure).isInstanceOf(MailSendCancelledException.class);
            final MailSendOutcome outcome = await(send.getOutcome(), "outcome delivered");
            assertThat(reports.get(i)).isSameAs(outcome);
            assertThat(outcome.getFailure()).containsSame(failure);
            assertThat(outcome.getSubmissionReceipt()).isEmpty();
            assertThat(outcome.getStartedAt()).isNull();
            send.requestCancellation();
        }
        releaseWorker.countDown();
        await(owner.closeAsync(), "all accepted work drained");
        assertThat(executor.admission.pendingCompletionCount()).isZero();
        assertThat(reporters).hasSize(sends.size()).allMatch(thread -> thread == reporters.get(0)
                && thread.getName().startsWith("sjm-control-completion-"));
    }
}
