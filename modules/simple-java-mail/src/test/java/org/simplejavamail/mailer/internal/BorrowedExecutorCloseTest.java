package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitTermination;

@Timeout(35)
class BorrowedExecutorCloseTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<close@example.org>")
            .from("sender@example.org").to("user@example.org").withPlainText("invoice").buildEmail();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lifecycleEntryAlreadyCountsBeforeTheFirstQueueHandoff(final boolean batch) throws Exception {
        final var submitter = Executors.newSingleThreadExecutor();
        final var sending = new AtomicReference<Thread>();
        try (Mailer owner = owner(1); Mailer borrower = borrower(owner)) {
            final var executor = executor(owner);
            final var call = new CloseCall();
            call.target = borrower;
            final var worker = executor.submit(call::run);
            try {
                await(call.entered, "A's worker occupied");
                final Future<CompletableFuture<?>> send;
                synchronized (executor.admission) {
                    send = submitter.submit(() -> {
                        sending.set(Thread.currentThread());
                        return batch ? borrower.async().sendMailsInSimpleBatch(List.of(email)).getCompletion()
                                : borrower.async().sendMail(email).getCompletion();
                    });
                    awaitState(() -> blockedAtGate(sending.get(), executor.admission), "lifecycle entered before queue handoff");
                    assertThat(executor.getQueue()).isEmpty();
                    // A worker already occupied before this gate was held must make the close decision.
                    call.allow.countDown();
                    assertRefusal(await(call.result, "guard during admission"));
                    assertThat(((MailerImpl) borrower).operations().isClosing()).isFalse();
                }
                await(worker, "observer returned");
                final CompletableFuture<?> submitted = await(send, "submitter returned");
                await(submitted, "send finished on A");
            } finally {
                call.release();
            }
        } finally {
            submitter.shutdownNow();
            awaitTermination(submitter);
        }
    }

    private static boolean blockedAtGate(final Thread sender, final MailSendAdmission admission) {
        if (sender == null) {
            return false;
        }
        final var info = ManagementFactory.getThreadMXBean().getThreadInfo(sender.getId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED
                && info.getLockOwnerId() == Thread.currentThread().getId()
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(admission);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3})
    void twoBorrowersCannotWaitOnOneAnothersInlineReports(final int workers) throws Exception {
        final var left = new CloseCall();
        final var right = new CloseCall();
        try (Mailer owner = owner(workers);
             Mailer b = borrower(owner, left::run);
             Mailer c = borrower(owner, right::run)) {
            left.target = c;
            right.target = b;
            final var one = b.async().sendMail(email);
            final var two = c.async().sendMail(email);
            try {
                await(left.entered, "B reporting on A");
                await(right.entered, "C reporting on A");
                left.allow.countDown();
                awaitState(() -> closing(c) || left.result.isDone(), "first worker may wait");
                assertThat(left.result).isNotDone();
                right.allow.countDown();
                awaitState(right::decidedOrWaiting, "second worker reaches its close decision");
                assertThat(right.result).as("a spare worker cannot run an observer already in progress").isDone();
                assertRefusal(await(right.result, "circular wait refusal"));
                assertThat(await(left.result, "other worker left its callback")).isNull();
                await(one.getCompletion(), "B completed");
                await(two.getCompletion(), "C completed");
            } finally {
                right.release();
                left.release();
            }
        }
    }

    @Test
    void aBlockedChainCanOnlyBeBrokenByAnObserverThatIsAlreadyRunning() throws Exception {
        final var first = new CloseCall();
        final var second = new CloseCall();
        final var third = new CloseCall();
        try (Mailer owner = owner(4);
             Mailer b = borrower(owner, first::run);
             Mailer c = borrower(owner, second::run);
             Mailer d = borrower(owner, third::run)) {
            first.target = c;
            second.target = d;
            third.target = b;
            final var one = b.async().sendMail(email);
            final var two = c.async().sendMail(email);
            final var three = d.async().sendMail(email);
            try {
                for (CloseCall call : List.of(first, second, third)) {
                    await(call.entered, "three live observers");
                }
                first.allow.countDown();
                awaitState(first::decidedOrWaiting, "B waits for C");
                second.allow.countDown();
                awaitState(second::decidedOrWaiting, "C waits for D");
                assertThat(first.result).isNotDone();
                assertThat(second.result).isNotDone();
                third.allow.countDown();
                awaitState(third::decidedOrWaiting, "D cannot also wait for B");
                assertRefusal(await(third.result, "chain guard"));
                assertThat(await(second.result, "D returned")).isNull();
                assertThat(await(first.result, "C returned")).isNull();
                await(CompletableFuture.allOf(one.getCompletion(), two.getCompletion(), three.getCompletion()), "chain drained");
            } finally {
                third.release();
                second.release();
                first.release();
            }
        }
    }

    @Test
    void aSynchronousSendOnAnotherThreadCanFinishWithoutTheBorrowedWorker() throws Exception {
        final var sender = Executors.newSingleThreadExecutor();
        final var inReport = new CountDownLatch(1);
        final var finish = new CountDownLatch(1);
        final var call = new CloseCall();
        try (Mailer a = owner(1); Mailer b = borrower(a, () -> {
            inReport.countDown();
            await(finish, "let the synchronous sender leave");
        })) {
            call.target = b;
            final var worker = executor(a).submit(call::run);
            try {
                await(call.entered, "worker running");
                final var send = sender.submit(() -> b.sync().sendMail(email));
                await(inReport, "independent synchronous report");
                call.allow.countDown();
                awaitState(() -> closing(b) || call.result.isDone(), "close reached the borrower");
                assertThat(call.result).isNotDone();
                finish.countDown();
                await(send, "synchronous result");
                assertThat(await(call.result, "no need for the worker")).isNull();
                await(worker, "worker returned");
            } finally {
                finish.countDown();
                call.release();
            }
        } finally {
            sender.shutdownNow();
            awaitTermination(sender);
        }
    }

    @Test
    void cancelledTurnOnAnIndependentReporterNoLongerNeedsTheWorker() throws Exception {
        final var inReport = new CountDownLatch(1);
        final var finish = new CountDownLatch(1);
        final var call = new CloseCall();
        try (Mailer a = owner(1); Mailer b = borrower(a, () -> {
            inReport.countDown();
            await(finish, "let the independent reporter finish");
        })) {
            call.target = b;
            final var worker = executor(a).submit(call::run);
            try {
                await(call.entered, "only worker occupied");
                final var send = b.async().sendMail(email);
                send.requestCancellation();
                await(inReport, "reporter took over");
                call.allow.countDown();
                awaitState(() -> closing(b) || call.result.isDone(), "cancelled send is no longer queued");
                assertThat(call.result).isNotDone();
                finish.countDown();
                final Throwable cancelled = await(send.getCompletion().handle((v, failure) -> failure), "cancelled send");
                assertThat(cancelled).isInstanceOf(MailSendCancelledException.class);
                assertThat(await(call.result, "cancelled turn drained")).isNull();
                await(worker, "worker returned");
            } finally {
                finish.countDown();
                call.release();
            }
        }
    }

    @Test
    void aPrivateDescendantCannotWaitForItsParentToCloseIt() throws Exception {
        final var configured = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.failover.mailer", "middle",
                "simplejavamail.mailers.middle.smtp.host", "localhost",
                "simplejavamail.mailers.middle.defaults.connectionpool.coresize", 0,
                "simplejavamail.mailers.middle.failover.mailer", "last",
                "simplejavamail.mailers.last.defaults.connectionpool.coresize", 0,
                "simplejavamail.mailers.last.smtp.host", "localhost")).load());
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).build();
        try (var parent = configured.mailerBuilder().withSMTPServer("localhost", 25).withConnectionPoolConfig(pool).buildMailer()) {
            final var child = ((MailerImpl) parent).failoverMailer().failoverMailer();
            final var call = new CloseCall();
            call.target = parent;
            final var worker = executor(child).submit(call::run);
            try {
                await(call.entered, "private executor occupied");
                call.allow.countDown();
                assertRefusal(await(call.result, "reject closing the owner of the current worker"));
                assertThat(closing(parent)).isFalse();
                await(worker, "descendant worker returned");
            } finally {
                call.release();
            }
            try (var scope = child.operations().openScope()) {
                child.operations().withinOperation(() -> assertRefusal(catchThrowable(parent::close)));
                assertThat(closing(parent)).isFalse();
            }
        }
    }

    @Test
    void interruptedWaitReturnsItsPlaceEvenWhenTheTargetIsAlreadyClosing() throws Exception {
        final var first = new CloseCall();
        final var next = new CloseCall();
        try (Mailer owner = owner(2); Mailer b = borrower(owner)) {
            first.target = b;
            next.target = b;
            final var executor = executor(owner);
            final var keepWorker = new CountDownLatch(1);
            final var left = executor.submit(() -> {
                first.run();
                await(keepWorker, "hold interrupted worker until second wait");
            });
            final var right = executor.submit(next::run);
            try {
                await(first.entered, "first worker");
                await(next.entered, "other worker");
                final var send = b.async().sendMail(email);
                first.allow.countDown();
                awaitState(() -> closing(b) || first.result.isDone(), "first caller begins shutdown");
                first.thread.interrupt();
                assertThat(await(first.result, "interrupted close")).isInstanceOf(InterruptedException.class);
                assertThat(b.closeAsync()).isNotDone();
                next.allow.countDown();
                awaitState(next::decidedOrWaiting, "second worker joined the same drain");
                assertThat(next.result).isNotDone();
                keepWorker.countDown();
                await(send.getCompletion(), "borrower drained");
                assertThat(await(next.result, "next close")).isNull();
                await(left, "first caller returned");
                await(right, "second caller returned");
            } finally {
                keepWorker.countDown();
                first.release();
                next.release();
            }
        }
    }

    @Test
    void simultaneousClosersOfDifferentBorrowersLeaveOneWorkerFree() throws Exception {
        final var start = new CountDownLatch(1);
        final var first = new CloseCall();
        final var second = new CloseCall();
        try (Mailer owner = owner(2); Mailer b = borrower(owner); Mailer c = borrower(owner)) {
            first.target = b;
            second.target = c;
            final var executor = executor(owner);
            final var left = executor.submit(() -> first.runAfter(start));
            final var right = executor.submit(() -> second.runAfter(start));
            try {
                await(first.entered, "first worker occupied");
                await(second.entered, "second worker occupied");
                final var one = b.async().sendMail(email);
                final var two = c.async().sendMail(email);
                start.countDown();
                final var failure = await(CompletableFuture.anyOf(first.result, second.result), "one observer refused");
                assertRefusal((Throwable) failure);
                await(left, "first worker returned");
                await(right, "second worker returned");
                await(CompletableFuture.allOf(one.getCompletion(), two.getCompletion()), "both borrowers drained");
                assertThat(Arrays.asList(first.result.join(), second.result.join())).containsExactlyInAnyOrder(null, (Throwable) failure);
                assertThat(closing(b)).isNotEqualTo(closing(c));
            } finally {
                start.countDown();
                second.release();
                first.release();
            }
        }
    }

    @Test
    void closingAdmissionAloneCannotSatisfyBlockingClose() throws Exception {
        final var quit = new CountDownLatch(1);
        final var reply = new CountDownLatch(1);
        final var call = new CloseCall();
        try (var relay = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> "250 ok", () -> {
                     quit.countDown();
                     await(reply, "permit the 221 reply");
                 });
             });
             Mailer a = owner(1);
             Mailer b = mail.mailerBuilder().withSMTPServer("localhost", relay.port())
                     .withTransportStrategy(TransportStrategy.SMTP).withProperty("mail.smtp.quitwait", "true")
                     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                     .buildMailer()) {
            b.sync().sendMail(email);
            call.target = b;
            final var worker = executor(a).submit(call::run);
            try {
                call.allow.countDown();
                await(quit, "B has begun pool cleanup");
                assertThat(b.closeAsync()).isNotDone();
                call.thread.interrupt();
                assertThat(await(call.result, "interrupt the waiting caller")).isInstanceOf(InterruptedException.class);
                assertThat(b.closeAsync()).isNotDone();
                reply.countDown();
                await(b.closeAsync(), "cleanup after interrupted wait");
                await(worker, "observer returned");
            } finally {
                reply.countDown();
                call.release();
            }
        }
    }

    private Mailer owner(final int workers) {
        return mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(
                AsyncExecutionConfig.builder().withThreadPoolSize(workers).withQueueCapacity(2).build()).buildMailer();
    }

    private static MailSendExecutor executor(final Mailer owner) {
        return (MailSendExecutor) owner.getOperationalConfig().getExecutorService();
    }

    private Mailer borrower(final Mailer owner) {
        return borrower(owner, () -> { });
    }

    private Mailer borrower(final Mailer owner, final Runnable callback) {
        return mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor(owner)).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(ignored -> callback.run()).build()).buildMailer();
    }

    private static boolean closing(final Mailer mailer) {
        return ((MailerImpl) mailer).operations().isClosing();
    }

    private static void assertRefusal(final Throwable decision) {
        assertThat(decision).isInstanceOf(IllegalStateException.class).hasMessageContaining("closeAsync()");
    }

    private static final class CloseCall {
        private Mailer target;
        private volatile Thread thread;
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch allow = new CountDownLatch(1);
        private final CompletableFuture<Throwable> result = new CompletableFuture<>();

        private void run() {
            runAfter(allow);
        }

        private void runAfter(final CountDownLatch start) {
            thread = Thread.currentThread();
            entered.countDown();
            await(start, "permission to close");
            result.complete(catchThrowable(target::close));
        }

        private boolean decidedOrWaiting() {
            return result.isDone() || ReplayBarrier.waitingInClose(thread);
        }

        private void release() {
            allow.countDown();
            if (thread != null && !result.isDone()) {
                thread.interrupt();
            }
        }
    }
}
