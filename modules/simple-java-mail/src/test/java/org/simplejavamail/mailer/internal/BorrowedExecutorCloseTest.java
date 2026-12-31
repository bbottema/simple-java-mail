package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void eachWaitFromTheSameBorrowerCanBlockAReverseClose(final boolean interruptFirst) throws Exception {
        final var toB = new CloseCall();
        final var toC = new CloseCall();
        final var fromB = new CloseCall();
        final var fromC = new CloseCall();
        final var calls = List.of(toB, toC, fromB, fromC);
        final var reports = new AtomicInteger();
        final var leaveB = new CountDownLatch(1);
        try (Mailer owner = owner(5);
             Mailer a = borrower(owner, () -> (reports.incrementAndGet() == 1 ? toB : toC).run());
             Mailer b = borrower(owner, () -> {
                 fromB.run();
                 // Both A waits must still be live when C asks, regardless of iteration order.
                 await(leaveB, "allow B to finish reporting");
             });
             Mailer c = borrower(owner, fromC::run)) {
            toB.target = b;
            toC.target = c;
            fromB.target = fromC.target = a;
            try {
                final var sent = CompletableFuture.allOf(a.async().sendMail(email).getCompletion(),
                        a.async().sendMail(email).getCompletion(), b.async().sendMail(email).getCompletion(),
                        c.async().sendMail(email).getCompletion());
                for (CloseCall call : calls) {
                    await(call.entered, "four live reports with a spare worker");
                }
                assertThat(calls).extracting(call -> call.thread).doesNotHaveDuplicates();
                toB.expectWait();
                toC.expectWait();
                if (interruptFirst) {
                    toB.thread.interrupt();
                    assertThat(await(toB.result, "A stopped waiting for B")).isInstanceOf(InterruptedException.class);
                    fromB.expectWait();
                } else {
                    fromB.expectRefusal();
                    assertThat(toB.result).isNotDone();
                }
                assertThat(toC.result).isNotDone();
                fromC.expectRefusal(interruptFirst);
                assertThat(await(toC.result, "C returned")).isNull();
                leaveB.countDown();
                assertThat(await(interruptFirst ? fromB.result : toB.result, "remaining wait ended")).isNull();
                await(sent, "all four reports returned");
                assertThat(closing(a)).isEqualTo(interruptFirst);
            } finally {
                leaveB.countDown();
                calls.forEach(CloseCall::release);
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

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void synchronousObserversCanFormACycleEvenWithASpareWorker(final boolean reverse, final boolean bothSync) throws Exception {
        final var left = new CloseCall();
        final var right = new CloseCall();
        try (Mailer a = owner(3);
             Mailer b = borrower(a, left::run);
             Mailer c = borrower(a, right::run);
             Mailer outer = borrower(a, () -> b.sync().sendMail(email))) {
            left.target = c;
            right.target = b;
            final var one = outer.async().sendMail(email);
            final Future<?> two = bothSync ? executor(a).submit(() -> c.sync().sendMail(email)) : c.async().sendMail(email).getCompletion();
            try {
                await(left.entered, "synchronous B nested on A's worker");
                await(right.entered, "C on a separate worker");
                (reverse ? right : left).expectWait();
                (reverse ? left : right).expectRefusal();
                assertThat(await((reverse ? right : left).result, "first close completed")).isNull();
                await(one.getCompletion(), "nested observer returned");
                await(two, "other observer returned");
            } finally {
                left.release();
                right.release();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aChainOfSynchronousCallersCanNeedTheLastWorkerForAQueuedSend(final boolean reverse) throws Exception {
        final var queued = new CloseCall();
        final var middle = new CloseCall();
        final var last = new CloseCall();
        try (Mailer a = owner(3);
             Mailer b = borrower(a, queued::run);
             Mailer c = borrower(a);
             Mailer d = borrower(a, middle::run)) {
            queued.target = c;
            middle.target = b;
            last.target = d;
            final var one = executor(a).submit(() -> b.sync().sendMail(email));
            final var two = executor(a).submit(() -> d.sync().sendMail(email));
            final var three = executor(a).submit(last::run);
            try {
                for (CloseCall call : List.of(queued, middle, last)) {
                    await(call.entered, "all workers occupied");
                }
                final var send = c.async().sendMail(email);
                assertThat(executor(a).getQueue()).hasSize(1);
                (reverse ? last : queued).expectWait();
                middle.expectWait();
                (reverse ? queued : last).expectRefusal();
                await(send.getCompletion(), "queued work picked up after refusal");
                assertThat(await(middle.result, "middle close completed")).isNull();
                assertThat(await((reverse ? last : queued).result, "first close completed")).isNull();
                await(one, "B completed");
                await(two, "D completed");
                await(three, "third caller returned");
            } finally {
                last.release();
                middle.release();
                queued.release();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"true, false", "true, true", "false, false", "false, true"})
    void retainedStagesAndSelectedPeersParticipateInBothCloseOrders(final boolean stage, final boolean reverse) throws Exception {
        final var left = new CloseCall();
        final var right = new CloseCall();
        try (Mailer a = owner(3);
             var b = (MailerImpl) borrower(a);
             Mailer c = borrower(a, right::run);
             var middle = (MailerImpl) borrower(a);
             var peer = (MailerImpl) borrower(a)) {
            left.target = c;
            right.target = stage ? middle : peer;
            final var one = executor(a).submit(() -> {
                try (var active = b.operations().openScope();
                     var route = middle.withDelegatedOperation(() -> peer.withDelegatedOperation(() ->
                        new RoutedConnectionScope(b, peer, List.of(b, middle), MailSendDiagnosticsRecorder.unobserved()) { }))) {
                    return route.executeWithinOwners(() -> {
                        left.run();
                        return null;
                    });
                }
            });
            final var two = c.async().sendMail(email);
            try {
                await(left.entered, "route retains the intermediate stage and selected peer");
                await(right.entered, "second observer on A");
                (reverse ? right : left).expectWait();
                (reverse ? left : right).expectRefusal();
                assertThat(await((reverse ? right : left).result, "first close completed")).isNull();
                await(one, "retained route released");
                await(two.getCompletion(), "second observer returned");
            } finally {
                left.release();
                right.release();
            }
        }
    }

    @Test
    void aWaiterNoLongerConsumesCapacityAfterAnIndependentReporterTakesOver() throws Exception {
        final var first = new CloseCall();
        final var next = new CloseCall();
        final var reporting = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (Mailer a = owner(2); Mailer b = borrower(a, () -> {
            reporting.countDown();
            await(release, "finish independently");
        }); Mailer c = borrower(a)) {
            first.target = b;
            next.target = c;
            final var one = executor(a).submit(first::run);
            final var two = executor(a).submit(next::run);
            try {
                await(first.entered, "first worker");
                await(next.entered, "second worker");
                final var cancelled = b.async().sendMail(email);
                final var queued = c.async().sendMail(email);
                first.expectWait();
                cancelled.requestCancellation();
                await(reporting, "reporter owns the cancelled work");
                assertThat(b.closeAsync()).isNotDone();
                next.expectWait();
                release.countDown();
                assertThat(await(first.result, "B closed")).isNull();
                assertThat(await(next.result, "C closed")).isNull();
                await(queued.getCompletion(), "C picked up");
                await(one, "first observer returned");
                await(two, "second observer returned");
            } finally {
                release.countDown();
                next.release();
                first.release();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "true, true"})
    void aParkedRetryOnlyNeedsTheWorkerItWillUse(final boolean shared, final boolean cancel) throws Exception {
        final var call = new CloseCall();
        final var fire = new CountDownLatch(1);
        final var attempts = new AtomicInteger();
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
        final var settings = ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build();
        final var retry = MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(1)).build();
        try (var offline = new RecordingSmtpServer((peer, connection) -> peer.close());
             var relay = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.acceptMessages(peer, ignored -> attempts.incrementAndGet() == 1 ? "451 try again" : "250 ok");
             });
             Mailer a = owner(1);
             Mailer b = mail.mailerBuilder().withSMTPServer("localhost", relay.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionPoolConfig(pool).withConnectionConfig(settings).withMailSendRetryPolicy(retry)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor(a)).build()).buildMailer();
             Mailer p = mail.mailerBuilder().withSMTPServer("localhost", offline.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionPoolConfig(pool).withConnectionConfig(settings).withFailoverMailer(b, FailoverPolicy.builder().build())
                     .withAsyncExecutionConfig(shared ? AsyncExecutionConfig.builder().withExecutorService(executor(a)).build()
                             : AsyncExecutionConfig.builder().withThreadPoolSize(1).build()).buildMailer()) {
            call.target = b;
            final var timers = ((MailerImpl) p).operations().timers();
            final var held = new CountDownLatch(1);
            timers.execute(() -> {
                held.countDown();
                await(fire, "allow retry");
            });
            try {
                await(held, "timer worker occupied");
                final var send = p.async().sendMail(email);
                awaitState(() -> !timers.getQueue().isEmpty() || send.getCompletion().isDone(), "retry parked");
                assertThat(attempts).hasValue(1);
                assertThat(send.getCompletion()).isNotDone();
                final var worker = executor(a).submit(call::run);
                await(call.entered, "A's worker occupied");
                if (shared) {
                    call.expectRefusal();
                } else {
                    call.expectWait();
                }
                if (cancel) {
                    send.requestCancellation();
                    final Throwable failure = await(send.getCompletion().handle((v, cause) -> cause), "retry cancelled");
                    assertThat(failure).isInstanceOf(MailSendCancelledException.class);
                    assertThat(attempts).hasValue(1);
                } else {
                    fire.countDown();
                    await(send.getCompletion(), "the retry ran");
                    assertThat(attempts).hasValue(2);
                }
                await(worker, "observer returned");
                if (shared) {
                    final var after = executor(a).submit(() -> catchThrowable(b::close));
                    assertThat(await(after, "retry released its delegated worker demand")).isNull();
                } else {
                    assertThat(await(call.result, "independent retry released B")).isNull();
                }
            } finally {
                fire.countDown();
                call.release();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false, false", "true, false", "false, true", "true, true"})
    void joiningShutdownCanBlockItsLauncherOrLiveSettingsReader(final boolean reverse, final boolean reader) throws Exception {
        final var launching = new CloseCall();
        final var joining = new CloseCall();
        final var hook = new AtomicReference<Runnable>();
        try (Mailer a = owner(3); Mailer b = borrowerWithSessionHook(a, hook); Mailer c = borrower(a, joining::run)) {
            launching.target = c;
            joining.target = b;
            hook.set(launching::run);
            final var worker = executor(a).submit(() -> {
                if (reader) {
                    b.rehearse(email);
                    return CompletableFuture.<Void>completedFuture(null);
                }
                return b.closeAsync();
            });
            final var send = c.async().sendMail(email);
            try {
                await(launching.entered, "copying B's live settings");
                await(joining.entered, "C reporting");
                assertThat(closing(b)).isEqualTo(!reader);
                (reverse ? joining : launching).expectWait();
                (reverse ? launching : joining).expectRefusal(!reader && !reverse);
                assertThat(await((reverse ? joining : launching).result, "first close completed")).isNull();
                await(await(worker, "B's settings copied"), "B's launch finished");
                await(send.getCompletion(), "C finished");
            } finally {
                launching.release();
                joining.release();
            }
        }
    }

    @Test
    void nestedCloseCallsOnTheSameWorkerNeedOnlyOneSpareWorker() throws Exception {
        final var outer = new CloseCall();
        final var inner = new CloseCall();
        final var hook = new AtomicReference<Runnable>();
        final var release = new CountDownLatch(1);
        try (Mailer a = owner(2); Mailer b = borrowerWithSessionHook(a, hook); Mailer c = borrower(a)) {
            outer.target = b;
            inner.target = c;
            hook.set(inner::run);
            final var worker = executor(a).submit(outer::run);
            final var other = executor(a).submit(() -> await(release, "return the spare worker"));
            try {
                await(outer.entered, "first closer");
                final var first = b.async().sendMail(email);
                final var second = c.async().sendMail(email);
                outer.allow.countDown();
                await(inner.entered, "nested close during launch");
                inner.expectWait();
                release.countDown();
                await(first.getCompletion(), "B send");
                await(second.getCompletion(), "C send");
                assertThat(await(inner.result, "C closed")).isNull();
                assertThat(await(outer.result, "B closed")).isNull();
                await(worker, "caller returned");
                await(other, "spare worker returned");
            } finally {
                release.countDown();
                inner.release();
                outer.release();
            }
        }
    }

    private Mailer borrowerWithSessionHook(final Mailer a, final AtomicReference<Runnable> hook) {
        final var properties = new Properties() {
            @Override
            public Object clone() {
                final var callback = hook.getAndSet(null);
                if (callback != null) {
                    callback.run();
                }
                return super.clone();
            }
        };
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        return mail.mailerBuilder(Session.getInstance(properties)).withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor(a)).build()).buildMailer();
    }

    private enum Pickup { BEFORE, RUNNING, FINISHED }

    @ParameterizedTest
    @EnumSource(Pickup.class)
    void onlyAnUnclaimedTurnStillDependsOnTheSubmittingWorker(final Pickup pickup) throws Exception {
        final var handoff = new CloseCall();
        final var observer = new CloseCall();
        final var reports = new AtomicInteger();
        final var first = new CountDownLatch(1);
        final var finishFirst = new CountDownLatch(1);
        final var second = new CountDownLatch(1);
        final var finishSecond = new CountDownLatch(1);
        try (Mailer a = owner(3); Mailer b = borrower(a, () -> {
            if (reports.incrementAndGet() == 1) {
                first.countDown();
                await(finishFirst, "finish the send being handed off");
            } else {
                second.countDown();
                await(finishSecond, "finish the independent send");
            }
        }); Mailer c = borrower(a, observer::run)) {
            handoff.target = c;
            observer.target = b;
            final var executor = executor(a);
            final var fromC = c.async().sendMail(email);
            try {
                await(observer.entered, "C reporting");
                final var fromB = executor.submit(() -> {
                    executor.setThreadFactory(task -> new Thread(task) {
                        @Override public void start() {
                            if (pickup == Pickup.BEFORE) { handoff.run(); }
                            super.start();
                            if (pickup != Pickup.BEFORE) { handoff.run(); }
                        }
                    });
                    return b.async().sendMail(email);
                });
                await(handoff.entered, "B's submitter in the thread factory");
                if (pickup != Pickup.BEFORE) { await(first, "first B report"); }
                handoff.expectWait();
                final var other = pickup == Pickup.FINISHED ? b.async().sendMail(email) : null;
                if (other != null) {
                    // Only the third worker can run this send after finishing the first one.
                    finishFirst.countDown();
                    await(second, "second B report");
                }
                if (pickup == Pickup.BEFORE) {
                    observer.expectRefusal();
                } else {
                    observer.expectWait();
                }
                finishFirst.countDown();
                finishSecond.countDown();
                if (pickup != Pickup.BEFORE) {
                    assertThat(await(observer.result, "B closed")).isNull();
                }
                assertThat(await(handoff.result, "C closed")).isNull();
                await(await(fromB, "handoff returned").getCompletion(), "first B send");
                if (other != null) { await(other.getCompletion(), "second B send"); }
                await(fromC.getCompletion(), "C send");
            } finally {
                finishFirst.countDown();
                finishSecond.countDown();
                observer.release();
                handoff.release();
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
        private volatile boolean calling;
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
            calling = true;
            result.complete(catchThrowable(target::close));
        }

        private void expectWait() throws Exception {
            allow.countDown();
            awaitState(this::decidedOrWaiting, "close reached its decision");
            assertThat(result).as("this close can wait").isNotDone();
            assertThat(closing(target)).isTrue();
        }

        private void expectRefusal() throws Exception {
            expectRefusal(false);
        }

        private void expectRefusal(final boolean alreadyClosing) throws Exception {
            allow.countDown();
            awaitState(this::decidedOrWaiting, "close reached its decision");
            assertThat(closing(target)).as("a refused close preserves the gate").isEqualTo(alreadyClosing);
            assertThat(result).isDone();
            assertRefusal(await(result, "the guard refused a blocking wait"));
        }

        private boolean decidedOrWaiting() {
            return result.isDone() || calling && ReplayBarrier.waitingInClose(thread);
        }

        private void release() {
            allow.countDown();
            if (thread != null && !result.isDone()) {
                thread.interrupt();
            }
        }
    }
}
