package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AsyncQueueRejectionReason;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import testutil.ConfigLoaderTestHelper;
import testutil.execution.ShutdownViews;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

class MailerShutdownContractTest {
    enum Schedule {
        REHEARSAL, PREVIEW, PROBE, COMPETING_CLOSE,
        ORDINARY, CLONE_JOIN, LAUNCH_JOIN, CLONE_WAIT, LAUNCH_WAIT,
        CAPTURE_FAILURE, FAILED_LAUNCH, RETRY, DRAIN,
        LIVE_COPY, PROPERTIES_WAIT, INHERITED_TARGET, INHERITED_OTHER,
        UNPRINTABLE_LAUNCH_FAILURE, UNPRINTABLE_WORKER_FAILURE
    }

    @ParameterizedTest
    @EnumSource(Schedule.class)
    void shutdown(final Schedule schedule) throws Exception {
        switch (schedule) {
            case REHEARSAL:
            case PREVIEW:
            case PROBE:
            case COMPETING_CLOSE:
            case CLONE_WAIT:
            case LAUNCH_WAIT:
            case LIVE_COPY:
            case PROPERTIES_WAIT:
                exerciseInIsolatedJvm(schedule);
                break;
            default:
                exercise(schedule);
        }
    }

    @Timeout(15)
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void openConnectionLookupRetainsTheCallerAndItsEnclosingMailer(final boolean failLookup) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final ObservedProperties properties = new ObservedProperties();
        final Session session = Session.getInstance(properties);
        final RuntimeException failure = new RuntimeException("settings unavailable");
        final AtomicInteger callbacks = new AtomicInteger();
        final AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
        try (Mailer outer = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
             Mailer owner = mail.mailerBuilder(session).withTransportModeLoggingOnly(true).buildMailer();
             Mailer independent = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            outer.withOpenConnection(ignored -> {
                properties.onLookup.set(() -> {
                    assertThat(Thread.holdsLock(properties)).isFalse();
                    assertThat(catchThrowable(independent::close)).isNull();
                    assertOwnCloseRefused(outer);
                    assertOwnCloseRefused(owner);
                    if (failLookup) { throw failure; }
                    closing.set(owner.closeAsync());
                    assertThat(closing.get()).isNotDone();
                });
                final Throwable result = catchThrowable(() -> owner.withOpenConnection(open -> {
                    callbacks.incrementAndGet();
                    assertThat(closing.get()).isNotDone();
                    assertOwnCloseRefused(owner);
                }));
                if (failLookup) {
                    assertThat(result).isSameAs(failure);
                    assertThat(callbacks).hasValue(0);
                    owner.withOpenConnection(open -> callbacks.incrementAndGet());
                } else {
                    assertThat(result).isNull();
                    await(closing.get(), "open connection returned");
                }
                assertThat(callbacks).hasValue(1);
                owner.close();
                assertOwnCloseRefused(outer);
            });
            assertThat(properties.retirements).hasValue(1);
            try (Mailer replacement = mail.mailerBuilder(session).withTransportModeLoggingOnly(true).buildMailer()) {
                replacement.withOpenConnection(open -> callbacks.incrementAndGet());
                assertThat(callbacks).hasValue(2);
            }
        }
    }

    private static void assertOwnCloseRefused(final Mailer mailer) {
        // Bound a missing guard. A wait would consume the interrupt and start shutdown.
        Thread.currentThread().interrupt();
        try {
            assertThat(catchThrowable(mailer::close)).isInstanceOf(IllegalStateException.class);
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void connectionCheckDuringInheritedPropertyRead(final boolean checkClosingMailer) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final AtomicReference<Runnable> lookup = new AtomicReference<>();
        final Properties defaults = new Properties() {
            @Override public String getProperty(final String key) {
                final String value = super.getProperty(key);
                if ("mail.fixture.inherited".equals(key) && "active".equals(value)) {
                    final Runnable callback = lookup.getAndSet(null);
                    if (callback != null) { callback.run(); }
                }
                return value;
            }
        };
        defaults.setProperty("mail.fixture.inherited", "active");
        final InlineChecks own = new InlineChecks();
        final InlineChecks other = new InlineChecks();
        try (Mailer owner = own.build(mail, new Properties(defaults));
             Mailer independent = other.build(mail, new Properties())) {
            final Mailer selected = checkClosingMailer ? owner : independent;
            final AtomicReference<CompletableFuture<Void>> check = new AtomicReference<>();
            final Thread initiator = Thread.currentThread();
            lookup.set(() -> {
                assertThat(Thread.currentThread()).isSameAs(initiator);
                check.set(selected.async().testConnection());
            });
            final CompletableFuture<Void> closing = owner.closeAsync();
            assertThat(check.get()).as("inherited lookup before closeAsync returned").isNotNull();
            await(closing, "shutdown after inherited lookup");
            // The closing Mailer refuses before scheduling. An independent Mailer refuses on inline execution.
            own.verifyCalls(0, 0);
            other.verifyCalls(checkClosingMailer ? 0 : 1, 0);
            assertThat(catchThrowable(() -> await(check.get(), "refused connection check")))
                    .hasCauseInstanceOf(IllegalStateException.class);
            await(independent.async().testConnection(), "first check after copying settings");
            other.verifyCalls(checkClosingMailer ? 1 : 2, 1);
        } finally {
            own.shutdownNow();
            other.shutdownNow();
        }
    }

    private enum TimedEntry { SEND, ASYNC, BATCH, ASYNC_BATCH, OPEN, FAILOVER }

    @Timeout(20)
    @ParameterizedTest
    @EnumSource(TimedEntry.class)
    void theFirstAlarmStartsInsideTheAdmittedOperation(final TimedEntry entry) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final Email message = mail.emailBuilder().startingBlank().fixingMessageId("<launch@example.org>")
                .from("sender@example.org").to("reader@example.org").withPlainText("first alarm").buildEmail();
        final boolean opening = entry == TimedEntry.OPEN || entry == TimedEntry.FAILOVER;
        final RuntimeException stop = new RuntimeException("stop before connecting");
        final AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
        try (Mailer other = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
             Mailer next = mail.mailerBuilder().withSMTPServer("127.0.0.1", 1).buildMailer()) {
            final var builder = mail.mailerBuilder().withSMTPServer("127.0.0.1", 1)
                    .withTransportModeLoggingOnly(!opening).withMailSendTimeout(Duration.ofSeconds(30));
            if (entry == TimedEntry.FAILOVER) { builder.withFailoverMailer(next, FailoverPolicy.builder().build()); }
            try (Mailer owner = builder.buildMailer()) {
                final Runnable hook = () -> {
                    verifyLaunchOwner(owner, other);
                    if (entry == TimedEntry.SEND || entry == TimedEntry.BATCH || opening) {
                        closing.set(owner.closeAsync());
                        assertThat(closing.get()).isNotDone();
                    }
                    if (opening) { throw stop; }
                };
                duringFirstThreadConstruction(hook, new FutureTask<>(() -> {
                    switch (entry) {
                        case SEND: owner.sync().sendMail(message); break;
                        case ASYNC: await(owner.async().sendMail(message).getCompletion(), "timed send"); break;
                        case BATCH: owner.sync().sendMailsInSimpleBatch(List.of(message)); break;
                        case ASYNC_BATCH: await(owner.async().sendMailsInSimpleBatch(List.of(message)).getCompletion(), "timed batch"); break;
                        default:
                            assertThat(catchThrowable(() -> owner.withOpenConnection(open -> {
                                throw new AssertionError("unexpected callback");
                            }))).isSameAs(stop);
                    }
                    if (closing.get() != null) { await(closing.get(), "last admitted operation"); }
                    owner.close();
                    return null;
                }));
            }
        }
    }

    @Timeout(20)
    @Test
    void cancellingAQueuedSendRetainsTheCallerOnlyUntilReporterHandoff() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var executor = Executors.newSingleThreadExecutor();
        final CountDownLatch release = new CountDownLatch(1);
        executor.execute(() -> await(release, "return application worker"));
        try (Mailer other = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
             Mailer owner = mail.mailerBuilder().withTransportModeLoggingOnly(true)
                     .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final var message = mail.emailBuilder().startingBlank().fixingMessageId("<report@example.org>")
                    .from("sender@example.org").to("reader@example.org").withPlainText("queued").buildEmail();
            final var send = owner.async().sendMail(message);
            final AtomicReference<Throwable> decision = new AtomicReference<>();
            final AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
            final Runnable hook = () -> {
                // Let the reporter take the task even if the close decision was wrong.
                decision.set(catchThrowable(() -> verifyLaunchOwner(owner, other)));
                closing.set(owner.closeAsync());
                assertThat(closing.get()).isNotDone();
            };
            duringFirstThreadConstruction(hook, new FutureTask<>(() -> {
                send.requestCancellation();
                final Throwable stopped = await(send.getCompletion().handle((v, failure) -> failure), "queued cancellation");
                assertThat(stopped).isInstanceOf(MailSendCancelledException.class);
                await(closing.get(), "reporter took over");
                owner.close();
                assertThat(decision.get()).isNull();
                return null;
            }));
        } finally {
            release.countDown();
            executor.shutdown();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    private static void verifyLaunchOwner(final Mailer owner, final Mailer other) {
        final MailSendOperations operations = ((MailerImpl) owner).operations();
        assertThat(Thread.holdsLock(operations) || Thread.holdsLock(operations.admissionMonitor())).isFalse();
        assertThat(catchThrowable(other::close)).isNull();
        assertOwnCloseRefused(owner);
        assertThat(operations.isClosing()).isFalse();
    }

    private static void duringFirstThreadConstruction(final Runnable hook, final FutureTask<Void> task) throws Exception {
        final AtomicReference<Runnable> launching = new AtomicReference<>(hook);
        final Thread caller = new Thread(task, "application caller") {
            @Override public ClassLoader getContextClassLoader() {
                if (Thread.currentThread() == this && launching.get() != null && Arrays.stream(getStackTrace()).anyMatch(frame ->
                        frame.getClassName().equals(Thread.class.getName()) && frame.getMethodName().equals("<init>"))) {
                    launching.getAndSet(null).run();
                }
                return super.getContextClassLoader();
            }
        };
        caller.setDaemon(true);
        caller.start();
        await(task, "worker launch and return");
        assertThat(launching.get()).as("first thread construction").isNull();
    }

    @Timeout(20)
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void interruptionReadProtectsOnlyAnAdmittedConnectionCheck(final boolean admitted) throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final InlineChecks checks = new InlineChecks();
        try (Mailer owner = checks.build(mail, new Properties());
             Mailer other = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final Object lock = ((MailerImpl) owner).operations().connectionCheckLock;
            final AtomicInteger calls = new AtomicInteger();
            final FutureTask<Throwable> task = new FutureTask<>(() -> {
                final Throwable result = catchThrowable(owner.sync()::testConnection);
                owner.close();
                return result;
            });
            final Thread caller = new Thread(task, "connection check") {
                @Override public boolean isInterrupted() {
                    if (Thread.currentThread() == this && Thread.holdsLock(lock) && calls.compareAndSet(0, 1)) {
                        if (admitted) { verifyLaunchOwner(owner, other); }
                        else { assertThat(catchThrowable(owner::close)).isNull(); }
                    }
                    return super.isInterrupted();
                }
            };
            caller.setDaemon(true);
            synchronized (lock) {
                caller.start();
                if (!admitted) {
                    ReplayBarrier.awaitMonitor(caller, lock, MailerImpl.class, "withConnectionCheck");
                    await(owner.closeAsync(), "close before check admission");
                }
            }
            final var result = await(task, "check returned");
            assertThat(calls).hasValue(1);
            if (admitted) { assertThat(result).isNull(); }
            else { assertThat(result).isInstanceOf(IllegalStateException.class); }
            checks.verifyCalls(0, admitted ? 1 : 0);
        } finally {
            checks.shutdownNow();
        }
    }

    /** A check rejected on the worker has already reached the application executor. Count both boundaries. */
    private static final class InlineChecks extends ThreadPoolExecutor implements CustomMailer {
        private final AtomicInteger tasks = new AtomicInteger();
        private final AtomicInteger checks = new AtomicInteger();

        InlineChecks() { super(0, 1, 1, SECONDS, new LinkedBlockingQueue<>()); }

        Mailer build(final SimpleJavaMail mail, final Properties settings) {
            settings.setProperty("mail.transport.protocol", "smtp");
            return mail.mailerBuilder(Session.getInstance(settings)).withCustomMailer(this)
                    .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(this).build()).buildMailer();
        }

        @Override public void execute(final Runnable task) {
            tasks.incrementAndGet();
            task.run();
        }

        @Override public void testConnection(final OperationalConfig config, final Session supplied) { checks.incrementAndGet(); }
        @Override public void sendMessage(final OperationalConfig config, final Session supplied,
                final Email email, final MimeMessage mime) { throw new AssertionError("unexpected send"); }

        void verifyCalls(final int submissions, final int actualChecks) {
            assertThat(tasks).as("executor submissions").hasValue(submissions);
            assertThat(checks).as("connection checks").hasValue(actualChecks);
        }
    }

    private void exerciseInIsolatedJvm(final Schedule schedule) throws Exception {
        final Path reports = Files.createDirectories(Path.of("target", "shutdown-contract"));
        final Path output = reports.resolve(schedule + ".log");
        final Path arguments = reports.resolve(schedule + ".args");
        final String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(arguments, "-ea\n-cp\n\"" + classpath.replace('\\', '/') + "\"\n"
                + MailerShutdownContractTest.class.getName() + "\n" + schedule + "\n");
        final Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + arguments).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertThat(child.waitFor(25, SECONDS)).as("child finished, see %s", output).isTrue();
            assertThat(child.exitValue()).as("%s", Files.readString(output)).isZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(5, SECONDS)).isTrue();
            }
        }
    }

    public static void main(final String[] args) {
        try {
            exercise(Schedule.valueOf(args[0]));
        } catch (Throwable failure) {
            // A confirmed cycle strands the pool. Leave its JVM without waiting for non-daemon workers.
            failure.printStackTrace(System.err);
            System.err.flush();
            System.exit(1);
        }
    }

    private static void exercise(final Schedule schedule) throws Exception {
        final Fixture fixture = new Fixture();
        switch (schedule) {
            case REHEARSAL:
            case PREVIEW:
            case PROBE:
            case COMPETING_CLOSE:
                fixture.closeDuringPropertyAccess(schedule);
                break;
            case DRAIN:
                fixture.drainAdmittedCheck();
                break;
            case LIVE_COPY:
                fixture.requestCloseFromLiveCopy();
                break;
            case PROPERTIES_WAIT:
                fixture.refuseBlockingCloseWhileHoldingSessionProperties();
                break;
            case INHERITED_TARGET:
            case INHERITED_OTHER:
                fixture.sendDuringInheritedLookup(schedule);
                break;
            case UNPRINTABLE_LAUNCH_FAILURE:
            case UNPRINTABLE_WORKER_FAILURE:
                fixture.publishFailureWithoutFormattingIt(schedule);
                break;
            default:
                fixture.reenterShutdown(schedule);
        }
    }

    private static final class Fixture {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final Email message = mail.emailBuilder().startingBlank().from("sender@example.org")
                .to("recipient@example.org").withPlainText("Shutdown").buildEmail();
        final ObservedProperties properties = new ObservedProperties();
        final Session session = Session.getInstance(properties);
        final Mailer mailer = mail.mailerBuilder(session).buildMailer();
        final AtomicInteger launches = new AtomicInteger();
        final AtomicReference<ShutdownViews> followers = new AtomicReference<>();
        final AtomicReference<Throwable> selfWait = new AtomicReference<>();
        final AtomicReference<Throwable> admission = new AtomicReference<>();

        void requestCloseFromLiveCopy() throws Exception {
            final AtomicReference<CompletableFuture<Void>> close = new AtomicReference<>();
            properties.beforeClone.set(() -> {
                selfWait.set(catchThrowable(mailer::close));
                close.set(mailer.closeAsync());
                assertThat(close.get()).isNotDone();
                assertThat(properties.retirements).hasValue(0);
                assertThat(catchThrowable(() -> mail.mailerBuilder(session).buildMailer()))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already belongs");
                properties.setProperty("mail.from", "updated@changed.example");
            });
            assertThat(mailer.rehearse(message).getEmailId()).endsWith("@original.example>");
            assertThat(selfWait.get()).isInstanceOf(IllegalStateException.class);
            await(close.get(), "last live Session copy returned");
            verifyRetirement();
        }

        void refuseBlockingCloseWhileHoldingSessionProperties() throws Exception {
            final Mailer other = mail.mailerBuilder().withSMTPServer("localhost", 25).buildMailer();
            final FutureTask<CompletableFuture<Void>> caller = new FutureTask<>(() -> {
                final AtomicReference<CompletableFuture<Void>> closing = new AtomicReference<>();
                properties.forEach((key, value) -> {
                    if (closing.get() != null) { return; }
                    assertThat(catchThrowable(other::close)).isNull();
                    assertThat(catchThrowable(mailer::close)).isInstanceOf(IllegalStateException.class);
                    closing.set(mailer.closeAsync());
                    assertThat(catchThrowable(mailer::close)).isInstanceOf(IllegalStateException.class);
                });
                return closing.get();
            });
            final Thread thread = new Thread(caller, "blocking close from Properties.forEach");
            thread.setDaemon(true);
            thread.start();
            ReplayBarrier.awaitState(() -> caller.isDone() || retirementBlockedByClose(thread), "Session callback or self-wait");
            await(await(caller, "callback returned"), "Session released");
            synchronized (properties) {
                mailer.close();
            }
            verifyRetirement();
        }

        private boolean retirementBlockedByClose(final Thread thread) {
            if (!ReplayBarrier.waitingInClose(thread)) { return false; }
            for (ThreadInfo worker : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) {
                if (worker.getLockOwnerId() == thread.getId() && worker.getThreadState() == Thread.State.BLOCKED
                        && worker.getLockInfo().getIdentityHashCode() == System.identityHashCode(properties)
                        && worker.getStackTrace()[0].getMethodName().equals("releaseSessionOwnership")) {
                    throw new AssertionError("Session retirement waits for the caller of close()\n" + worker);
                }
            }
            return false;
        }

        void sendDuringInheritedLookup(final Schedule schedule) throws Exception {
            mailer.close();
            final AtomicInteger sends = new AtomicInteger();
            final CustomMailer delivery = new CustomMailer() {
                @Override public void testConnection(final OperationalConfig config, final Session supplied) {
                    throw new AssertionError("unexpected check");
                }
                @Override public void sendMessage(final OperationalConfig config, final Session supplied,
                        final Email email, final MimeMessage mime) { sends.incrementAndGet(); }
            };
            try (Mailer owner = mail.mailerBuilder(session).withCustomMailer(delivery).buildMailer();
                 Mailer independent = mail.mailerBuilder().withSMTPServer("localhost", 25).withCustomMailer(delivery).buildMailer()) {
                final Mailer selected = schedule == Schedule.INHERITED_TARGET ? owner : independent;
                properties.inheritedLookup.set(() -> admission.set(catchThrowable(() -> selected.sync().sendMail(message))));
                await(owner.closeAsync(), "shutdown with a send during inherited lookup");
                assertThat(properties.inheritedLookup.get()).as("clone enumerated inherited properties").isNull();
                if (selected == owner) {
                    assertThat(admission.get()).isInstanceOf(MailSendRejectedException.class);
                    assertThat(((MailSendRejectedException) admission.get()).getReason())
                            .isEqualTo(AsyncQueueRejectionReason.EXECUTOR_SHUT_DOWN);
                    assertThat(sends).hasValue(0);
                } else {
                    assertThat(admission.get()).isNull();
                    assertThat(sends).hasValue(1);
                }
            }
        }

        void closeDuringPropertyAccess(final Schedule schedule) throws Exception {
            final CountDownLatch copying = new CountDownLatch(1);
            final CountDownLatch lockProperties = new CountDownLatch(1);
            properties.beforeClone.set(() -> {
                copying.countDown();
                await(lockProperties, "property owner ready");
            });
            final FutureTask<Object> operation = new FutureTask<>(() -> {
                switch (schedule) {
                    case COMPETING_CLOSE: return mailer.closeAsync();
                    case REHEARSAL: return mailer.rehearse(message).getEmailId();
                    case PREVIEW: return mailer.previewDeliveryRoutes(message).getCommonDeliveryEnvelope();
                    case PROBE: return mailer.sync().probe().recipients(message);
                    default: throw new AssertionError(schedule);
                }
            });
            final Thread reader = new Thread(operation, "session reader");
            reader.setDaemon(true);
            reader.start();
            await(copying, "reader reached Session clone");
            final FutureTask<CompletableFuture<Void>> closing = new FutureTask<>(() -> {
                final AtomicReference<CompletableFuture<Void>> view = new AtomicReference<>();
                properties.forEach((key, value) -> {
                    if (view.get() != null) { return; }
                    lockProperties.countDown();
                    try {
                        ReplayBarrier.awaitMonitor(reader, properties, ObservedProperties.class, "clone");
                    } catch (InterruptedException interrupted) {
                        throw new AssertionError(interrupted);
                    }
                    view.set(mailer.closeAsync());
                });
                return view.get();
            });
            final Thread callback = new Thread(closing, "properties callback");
            callback.setDaemon(true);
            callback.start();
            ReplayBarrier.awaitState(() -> closing.isDone() || cycle(reader, callback), "callback or confirmed cycle");
            final var view = await(closing, "close from Properties.forEach");
            final Object result = await(operation, "original operation");
            if (schedule == Schedule.COMPETING_CLOSE) {
                assertThat(result).isNotSameAs(view);
                await((CompletableFuture<?>) result, "initiating close");
            } else if (schedule == Schedule.REHEARSAL) {
                assertThat((String) result).endsWith("@original.example>");
            } else {
                assertThat(result).isNotNull();
            }
            await(view, "callback close");
            verifyRetirement();
        }

        private boolean cycle(final Thread reader, final Thread callback) {
            final ThreadInfo[] pair = ManagementFactory.getThreadMXBean()
                    .getThreadInfo(new long[] {reader.getId(), callback.getId()}, 24);
            if (pair[0] == null || pair[1] == null || pair[0].getLockOwnerId() != callback.getId()
                    || pair[1].getLockOwnerId() != reader.getId()) {
                return false;
            }
            assertThat(pair[0].getLockInfo().getIdentityHashCode()).isEqualTo(System.identityHashCode(properties));
            assertThat(pair[0].getStackTrace()[0].getMethodName()).isEqualTo("clone");
            throw new AssertionError("Session monitor cycle\n" + pair[0] + pair[1]);
        }

        void reenterShutdown(final Schedule schedule) throws Exception {
            final AssertionError capture = new AssertionError("capture unavailable");
            final AssertionError startup = new AssertionError("launch unavailable");
            final Runnable join = () -> followers.set(new ShutdownViews(mailer::closeAsync));
            final Runnable wait = () -> selfWait.set(catchThrowable(mailer::close));
            final AtomicReference<Runnable> launching = new AtomicReference<>();
            switch (schedule) {
                case CLONE_JOIN:
                    properties.beforeClone.set(() -> {
                        admission.set(catchThrowable(mailer.sync()::testConnection));
                        join.run();
                    });
                    break;
                case LAUNCH_JOIN: launching.set(join); break;
                case CLONE_WAIT: properties.beforeClone.set(wait); break;
                case LAUNCH_WAIT: launching.set(wait); break;
                case CAPTURE_FAILURE: properties.beforeClone.set(() -> { join.run(); throw capture; }); break;
                case FAILED_LAUNCH: launching.set(() -> { join.run(); throw startup; }); break;
                case RETRY: launching.set(() -> { throw startup; }); break;
                case ORDINARY: break;
                default: throw new AssertionError(schedule);
            }
            final FutureTask<Void> attempt = new FutureTask<>(() -> {
                if (schedule == Schedule.FAILED_LAUNCH || schedule == Schedule.RETRY) {
                    assertThat(catchThrowable(mailer::closeAsync)).isSameAs(startup);
                    if (schedule == Schedule.FAILED_LAUNCH) { followers.get().verifyFailure(startup); }
                    assertThat(properties.retirements).hasValue(0);
                    assertThat(catchThrowable(mailer.sync()::testConnection)).isInstanceOf(IllegalStateException.class);
                    properties.setProperty("mail.from", "updated@changed.example");
                    await(mailer.closeAsync(), "retry");
                    if (schedule == Schedule.FAILED_LAUNCH) { followers.get().verifyFailure(startup); }
                } else {
                    if (schedule == Schedule.CAPTURE_FAILURE) {
                        assertThat(catchThrowable(mailer::closeAsync)).isSameAs(capture);
                    }
                    final CompletableFuture<Void> owner = mailer.closeAsync();
                    await(owner, "shutdown");
                    if (schedule == Schedule.CLONE_WAIT || schedule == Schedule.LAUNCH_WAIT) {
                        assertThat(selfWait.get()).as("blocking self-wait").isInstanceOf(IllegalStateException.class);
                    }
                    if (schedule == Schedule.CLONE_JOIN) {
                        assertThat(admission.get()).as("sealed before clone").isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("shutting down");
                    }
                    if (schedule == Schedule.CLONE_JOIN || schedule == Schedule.LAUNCH_JOIN || schedule == Schedule.CAPTURE_FAILURE) {
                        followers.get().verifySuccess(owner);
                    }
                }
                return null;
            });
            runInitiator(attempt, launching);
            assertThat(launches).as("cleanup thread construction attempts")
                    .hasValue(schedule == Schedule.FAILED_LAUNCH || schedule == Schedule.RETRY ? 2 : 1);
            if (schedule == Schedule.CAPTURE_FAILURE) {
                assertThat(properties.retirements).hasValue(1);
                assertThat(catchThrowable(() -> mailer.rehearse(message))).isSameAs(capture);
            } else {
                verifyRetirement();
            }
        }

        void publishFailureWithoutFormattingIt(final Schedule schedule) throws Exception {
            final AtomicInteger formatted = new AtomicInteger();
            final Error original = new Error("shutdown failed") {
                @Override public String toString() {
                    formatted.incrementAndGet();
                    throw new IllegalStateException("formatting failed");
                }
            };
            final AtomicReference<CompletableFuture<Void>> follower = new AtomicReference<>();
            final AtomicReference<Thread> failingThread = new AtomicReference<>();
            final CountDownLatch joined = new CountDownLatch(1);
            final Runnable fail = () -> {
                follower.set(mailer.closeAsync());
                failingThread.set(Thread.currentThread());
                joined.countDown();
                throw original;
            };
            if (schedule == Schedule.UNPRINTABLE_LAUNCH_FAILURE) {
                final AtomicReference<Throwable> thrown = new AtomicReference<>();
                runInitiator(new FutureTask<>(() -> {
                    thrown.set(catchThrowable(mailer::closeAsync));
                    return null;
                }), new AtomicReference<>(fail));
                await(mailer.closeAsync(), "retry after failed launch");
                assertThat(thrown.get() == original).as("initiator received the original error").isTrue();
            } else {
                properties.onRetirement.set(fail);
                final CompletableFuture<Void> owner = mailer.closeAsync();
                await(joined, "worker joined its own shutdown before failing");
                failingThread.get().join(SECONDS.toMillis(8));
                assertThat(failingThread.get().isAlive()).isFalse();
                verifyFailure(owner, original);
                verifyFailure(mailer.closeAsync(), original);
            }
            verifyFailure(follower.get(), original);
            assertThat(formatted).hasValue(0);
            assertThat(properties.retirements).hasValue(1);
        }

        private void verifyFailure(final CompletableFuture<Void> view, final Error original) {
            assertThat(view.isDone()).as("shutdown view settled").isTrue();
            // Future.get() itself formats the cause when constructing an ExecutionException.
            final Throwable reported = view.handle((ignored, failure) -> failure).join();
            assertThat(reported instanceof CompletionException && reported.getCause() == original)
                    .as("shutdown view retained the original error").isTrue();
        }

        private void runInitiator(final FutureTask<Void> attempt, final AtomicReference<Runnable> launching) throws Exception {
            final Thread caller = new Thread(attempt, "cleanup initiator") {
                @Override public ClassLoader getContextClassLoader() {
                    if (Thread.currentThread() == this && Arrays.stream(getStackTrace()).anyMatch(frame ->
                            frame.getClassName().equals(Thread.class.getName()) && frame.getMethodName().equals("<init>"))) {
                        launches.incrementAndGet();
                        final Runnable callback = launching.getAndSet(null);
                        if (callback != null) { callback.run(); }
                    }
                    return super.getContextClassLoader();
                }
            };
            caller.setDaemon(true);
            caller.start();
            await(attempt, "shutdown initiator");
        }

        void drainAdmittedCheck() throws Exception {
            mailer.close();
            properties.retirements.set(0);
            final CountDownLatch entered = new CountDownLatch(1);
            final CountDownLatch release = new CountDownLatch(1);
            final Mailer held = mail.mailerBuilder(session).withCustomMailer(new CustomMailer() {
                @Override public void testConnection(final OperationalConfig config, final Session supplied) {
                    entered.countDown();
                    await(release, "return admitted check");
                }
                @Override public void sendMessage(final OperationalConfig config, final Session supplied,
                        final Email email, final MimeMessage mime) { throw new AssertionError("unexpected send"); }
            }).buildMailer();
            final CompletableFuture<Void> check = held.async().testConnection();
            await(entered, "admitted connection check");
            final Mailer independent = mail.mailerBuilder().withSMTPServer("localhost", 25).buildMailer();
            properties.beforeClone.set(() -> selfWait.set(catchThrowable(independent::close)));
            final CompletableFuture<Void> owner;
            try {
                owner = held.closeAsync();
                followers.set(new ShutdownViews(held::closeAsync));
                assertThat(owner).isNotDone();
                assertThat(selfWait.get()).isNull();
                assertThat(independent.closeAsync()).isCompleted();
                assertThat(properties.retirements).hasValue(0);
                properties.setProperty("mail.from", "updated@changed.example");
                assertThat(held.rehearse(message).getEmailId()).endsWith("@original.example>");
            } finally {
                release.countDown();
            }
            await(check, "admitted check");
            followers.get().verifySuccess(owner);
            assertThat(properties.retirements).hasValue(1);
        }

        private void verifyRetirement() throws Exception {
            assertThat(properties.retirements).hasValue(1);
            properties.setProperty("mail.from", "new@replacement.example");
            try (Mailer next = mail.mailerBuilder(session).buildMailer()) {
                assertThat(next.rehearse(message).getEmailId()).endsWith("@replacement.example>");
                assertThat(mailer.rehearse(message).getEmailId()).endsWith("@original.example>");
            }
        }
    }

    private static final class ObservedProperties extends Properties {
        final AtomicReference<Runnable> onLookup = new AtomicReference<>();
        final AtomicReference<Runnable> beforeClone = new AtomicReference<>();
        final AtomicReference<Runnable> inheritedLookup = new AtomicReference<>();
        final AtomicReference<Runnable> onRetirement = new AtomicReference<>();
        final AtomicInteger retirements = new AtomicInteger();

        ObservedProperties() {
            setProperty("mail.transport.protocol", "smtp");
            setProperty("mail.smtp.host", "127.0.0.1");
            setProperty("mail.smtp.port", "1");
            setProperty("mail.from", "sender@original.example");
        }

        @Override public Object get(final Object key) {
            if (SessionBasedEmailToMimeMessageConverter.MIMEMESSAGE_CONVERTER_KEY.equals(key)) {
                final Runnable callback = onLookup.getAndSet(null);
                if (callback != null) { callback.run(); }
            }
            return super.get(key);
        }

        @Override public Object clone() {
            final Runnable callback = beforeClone.getAndSet(null);
            if (callback != null) { callback.run(); }
            synchronized (this) { return super.clone(); }
        }

        @Override public Set<String> stringPropertyNames() {
            final Runnable callback = inheritedLookup.getAndSet(null);
            if (callback != null) { callback.run(); }
            return super.stringPropertyNames();
        }

        @Override public synchronized Object remove(final Object key) {
            final Object previous = super.remove(key);
            if (MailerImpl.SESSION_OWNER.equals(key) && previous != null) {
                retirements.incrementAndGet();
                final Runnable callback = onRetirement.getAndSet(null);
                if (callback != null) { callback.run(); }
            }
            return previous;
        }
    }
}
