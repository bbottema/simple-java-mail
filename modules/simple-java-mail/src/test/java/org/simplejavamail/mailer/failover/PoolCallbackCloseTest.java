package org.simplejavamail.mailer.failover;

import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.batch.BatchTransportExecutor;

import java.net.ConnectException;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.await;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.email;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.factory;
import static org.simplejavamail.mailer.failover.FailoverContractSupport.policy;

/** Exercise the actual callback threads. Any blocking regression is released before resource teardown. */
@Timeout(30)
class PoolCallbackCloseTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void diagnosticsCannotWaitOnPhysicalCallbacksBeforeOrAfterBorrowing(final boolean eager) throws Exception {
        final var state = new FailoverTestProvider.State();
        final var creation = new CompletableFuture<Throwable>();
        final var setup = new CompletableFuture<Throwable>();
        final var reuse = new CompletableFuture<Throwable>();
        final var disposal = new CompletableFuture<Throwable>();
        try (var target = independent()) {
            state.onCreate = () -> creation.complete(catchThrowable(target.sync().probe()::connection));
            state.beforeConnect = () -> setup.complete(catchThrowable(() -> target.sync().probe().allRoutes().connection()));
            state.beforeClose = () -> disposal.complete(catchThrowable(() -> target.sync().probe().recipients(email())));
            try (var sender = FailoverTestProvider.builder(state).withConnectionPoolConfig(pool(eager)).buildMailer()) {
                if (eager) {
                    // Finish the core allocation before sending so this case really exercises a pool worker.
                    assertDiagnosticRefused(setup);
                }
                sender.sync().sendMail(email());
                assertDiagnosticRefused(creation);
                assertDiagnosticRefused(setup);
                state.onValidation = () -> reuse.complete(catchThrowable(target.sync().probe()::connection));
                sender.sync().sendMail(email());
                assertDiagnosticRefused(reuse);
                assertThat(state.connections).hasValue(1);
                assertThat(state.invocations).hasValue(2);
            }
            assertDiagnosticRefused(disposal);
        }
    }

    private static void assertDiagnosticRefused(final CompletableFuture<Throwable> check) throws Exception {
        assertThat(check.get(5, SECONDS)).isInstanceOf(IllegalStateException.class).hasMessageContaining("pooled");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void physicalSetupProtectsOtherTargetsButSubmissionAndCallerCanStillClose(final boolean eager) throws Exception {
        final var state = new FailoverTestProvider.State();
        final var onCreate = new CompletableFuture<Throwable>();
        final var onConnect = new CompletableFuture<Throwable>();
        final var ordinary = new CompletableFuture<Throwable>();
        try (var first = independent(); var second = independent(); var third = independent()) {
            state.onCreate = () -> onCreate.complete(catchThrowable(first::close));
            state.beforeConnect = () -> onConnect.complete(catchThrowable(second::close));
            state.beforeSend = () -> ordinary.complete(catchThrowable(third::close));
            try (var sender = FailoverTestProvider.builder(state).withConnectionPoolConfig(pool(eager)).buildMailer()) {
                if (eager) {
                    assertRefusal(onConnect.get(5, SECONDS));
                }
                sender.sync().sendMail(email());
                assertRefusal(onCreate.get(5, SECONDS));
                assertRefusal(onConnect.get(5, SECONDS));
                assertThat(ordinary.get(5, SECONDS)).isNull();
                assertThat(first.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
                assertThat(second.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
                first.close();
                second.close();
            }
        }
    }

    @Test
    void reusingAnExistingConnectionProtectsTheProviderHealthCheck() throws Exception {
        final var state = new FailoverTestProvider.State();
        final var checked = new CompletableFuture<Throwable>();
        try (var target = independent(); var sender = FailoverTestProvider.builder(state).buildMailer()) {
            sender.sync().sendMail(email());
            state.onValidation = () -> checked.complete(catchThrowable(target::close));
            sender.sync().sendMail(email());
            assertRefusal(checked.get(5, SECONDS));
            assertThat(state.connections).hasValue(1);
            assertThat(state.invocations).hasValue(2);
            assertThat(target.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
        }
    }

    @Test
    void twoRetiringProvidersCannotJoinEachOthersShutdown() throws Exception {
        final var first = new FailoverTestProvider.State();
        final var second = new FailoverTestProvider.State();
        final var bothInside = new CountDownLatch(2);
        final var bothChecked = new CountDownLatch(2);
        final var firstResult = new CompletableFuture<Throwable>();
        final var secondResult = new CompletableFuture<Throwable>();
        final var workers = new java.util.concurrent.ConcurrentLinkedQueue<Thread>();
        try (var a = FailoverTestProvider.builder(first).buildMailer();
             var b = FailoverTestProvider.builder(second).buildMailer()) {
            a.sync().sendMail(email());
            b.sync().sendMail(email());
            first.beforeClose = () -> joinPeer(b, bothInside, bothChecked, workers, firstResult);
            second.beforeClose = () -> joinPeer(a, bothInside, bothChecked, workers, secondResult);
            final var closingA = a.closeAsync();
            final var closingB = b.closeAsync();
            try {
                assertRefusal(firstResult.get(5, SECONDS));
                assertRefusal(secondResult.get(5, SECONDS));
            } finally {
                if (!firstResult.isDone() || !secondResult.isDone()) {
                    workers.forEach(Thread::interrupt);
                }
                CompletableFuture.allOf(closingA, closingB).get(5, SECONDS);
            }
        }
    }

    private static void joinPeer(final Mailer other, final CountDownLatch bothInside, final CountDownLatch bothChecked,
                                 final java.util.Queue<Thread> workers, final CompletableFuture<Throwable> result) {
        workers.add(Thread.currentThread());
        bothInside.countDown();
        awaitOnWorker(bothInside);
        result.complete(catchThrowable(other::close));
        // Hold both providers open through both decisions. Once a callback returns, its peer
        // can legitimately observe a completed close and would no longer have to refuse.
        bothChecked.countDown();
        awaitOnWorker(bothChecked);
    }

    @Test
    void disposalStillRefusesDiagnosticsAfterANestedSetupFailed() throws Exception {
        final var outer = new FailoverTestProvider.State();
        final var inner = new FailoverTestProvider.State();
        final var health = new FailoverTestProvider.State();
        inner.connectionFailure = new MessagingException("failed setup", new ConnectException());
        final var refusal = new CompletableFuture<Throwable>();
        try (var target = FailoverTestProvider.builder(health).buildMailer();
             var nested = FailoverTestProvider.builder(inner).buildMailer()) {
            outer.beforeClose = () -> {
                final Thread worker = Thread.currentThread();
                final var setup = new AtomicReference<Thread>();
                inner.beforeConnect = () -> setup.set(Thread.currentThread());
                try {
                    assertThat(catchThrowable(() -> nested.sync().sendMail(email()))).isNotNull();
                    assertThat(setup.get()).isSameAs(worker);
                    refusal.complete(catchThrowable(target.sync()::testConnection));
                } catch (Throwable failure) {
                    refusal.completeExceptionally(failure);
                }
            };
            try (var sender = FailoverTestProvider.builder(outer).buildMailer()) {
                sender.sync().testConnection();
            }
            assertDiagnosticRefused(refusal);
            assertThat(health.connections).hasValue(0);
            target.sync().testConnection();
            assertThat(health.connections).hasValue(1);
        }
    }

    @Test
    void nestedSetupAndFailedPreparationRestoreEachEnclosingScope() throws Exception {
        final var outer = new FailoverTestProvider.State();
        final var inner = new FailoverTestProvider.State();
        inner.connectionFailure = new MessagingException("failed setup", new ConnectException());
        final var duringClose = new AtomicReference<Throwable>();
        final var afterFailure = new AtomicReference<Throwable>();
        try (var other = independent();
             var nested = FailoverTestProvider.builder(inner).buildMailer();
             var sender = FailoverTestProvider.builder(outer).buildMailer()) {
            inner.beforeClose = () -> duringClose.set(catchThrowable(other::close));
            outer.beforeConnect = () -> {
                assertThat(catchThrowable(() -> nested.sync().sendMail(email()))).isNotNull();
                afterFailure.set(catchThrowable(other::close));
            };
            sender.sync().sendMail(email());
            assertRefusal(duringClose.get());
            assertRefusal(afterFailure.get());
            other.close();
        }
    }

    @Test
    void finalDisposalRejectsTheJoinButAllowsAsyncInitiationAndAlreadyCompletedClose() throws Exception {
        final var state = new FailoverTestProvider.State();
        final var joining = new CompletableFuture<Throwable>();
        final var onCompleted = new CompletableFuture<Throwable>();
        final var peer = new CompletableFuture<CompletableFuture<Void>>();
        final var callback = new AtomicReference<Thread>();
        try (var completed = independent(); var other = independent();
             var sender = FailoverTestProvider.builder(state).buildMailer()) {
            completed.close();
            sender.sync().sendMail(email());
            state.beforeClose = () -> {
                callback.set(Thread.currentThread());
                onCompleted.complete(catchThrowable(completed::close));
                joining.complete(catchThrowable(sender::close));
                peer.complete(other.closeAsync());
            };
            final var shutdown = sender.closeAsync();
            try {
                assertRefusal(joining.get(5, SECONDS));
                assertThat(onCompleted.get(5, SECONDS)).isNull();
                peer.get(5, SECONDS).get(5, SECONDS);
            } finally {
                if (!joining.isDone() && callback.get() != null) {
                    callback.get().interrupt();
                }
                shutdown.get(5, SECONDS);
            }
            assertThat(state.closes).hasValue(1);
        }
    }

    @Test
    void currentDisposalCannotWaitOnASenderThatMayFailOverToTheSamePoolLater() throws Exception {
        final var b = new FailoverTestProvider.State();
        b.submissionFailure = new MessagingException("failed submission");
        final var a = new FailoverTestProvider.State();
        a.connectionFailure = new MessagingException("failed setup", new ConnectException());
        final CountDownLatch disposing = new CountDownLatch(1);
        final CountDownLatch connecting = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final var attempted = new CompletableFuture<Throwable>();
        final var callback = new AtomicReference<Thread>();
        try (var destination = FailoverTestProvider.builder(b).buildMailer();
             var source = FailoverTestProvider.builder(a).withFailoverMailer(destination, policy()).buildMailer()) {
            b.beforeClose = () -> {
                if (callback.compareAndSet(null, Thread.currentThread())) {
                    disposing.countDown();
                    awaitOnWorker(connecting);
                    attempted.complete(catchThrowable(source::close));
                }
            };
            a.beforeConnect = () -> {
                connecting.countDown();
                awaitOnWorker(finish);
            };
            final var first = destination.async().sendMail(email());
            await(disposing);
            final var later = source.async().sendMail(email());
            try {
                assertRefusal(attempted.get(5, SECONDS));
                assertThat(source.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
            } finally {
                if (!attempted.isDone()) {
                    callback.get().interrupt();
                }
                finish.countDown();
            }
            for (var send : java.util.List.of(first, later)) {
                final var failure = catchThrowable(() -> send.getCompletion().get(6, SECONDS));
                assertThat(failure).hasCauseInstanceOf(MailSubmissionException.class).hasRootCause(b.submissionFailure);
                assertThat(send.getOutcome().get(5, SECONDS).getFailure()).containsSame(failure.getCause());
            }
            assertThat(b.invocations).hasValue(2);
            assertThat(b.closes).hasValue(2);
        } finally {
            connecting.countDown();
            finish.countDown();
        }
    }

    @Test
    void aProviderCannotStartBlockingShutdownAcrossTheTwoApis() throws Exception {
        final var state = new FailoverTestProvider.State();
        final var caught = new CompletableFuture<Throwable>();
        try (var target = BatchTransportExecutor.<String>builder().build();
             var sender = FailoverTestProvider.builder(state).buildMailer()) {
            state.beforeClose = () -> caught.complete(catchThrowable(target::close));
            sender.sync().sendMail(email());
            sender.closeAsync().get(5, SECONDS);
            assertThat(caught.get(5, SECONDS)).isInstanceOf(IllegalStateException.class).hasMessageContaining("shutdown()");
            assertThat(target.isShutdown()).isFalse();
        }
    }

    @Test
    void workerCreationCannotBlockOnAnotherMailersShutdown() throws Exception {
        final var attempt = new CompletableFuture<Throwable>();
        final var state = new FailoverTestProvider.State();
        try (var target = FailoverTestProvider.builder(new FailoverTestProvider.State()).buildMailer()) {
            final var publication = new FutureTask<Void>(() -> {
                try (var registered = FailoverTestProvider.builder(state).buildMailer()) {
                    registered.sync().sendMail(email());
                }
                return null;
            });
            final Thread registrar = new Thread(publication, "register a cluster member") {
                private boolean first = true;

                @Override public ClassLoader getContextClassLoader() {
                    // The JDK may consult the caller's loader even when thread-local inheritance is off.
                    if (first && creatingPoolWorker()) {
                        first = false;
                        attempt.complete(catchThrowable(target::close));
                    }
                    return super.getContextClassLoader();
                }

                private boolean creatingPoolWorker() {
                    return StackWalker.getInstance().walk(frames -> frames.anyMatch(frame ->
                            frame.getClassName().endsWith(".PoolSettings") && frame.getMethodName().equals("newPoolWorker")));
                }
            };
            registrar.start();
            try {
                assertRefusal(attempt.get(5, SECONDS));
                publication.get(5, SECONDS);
                assertThat(target.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
                assertThat(state.invocations).hasValue(1);
            } finally {
                if (!attempt.isDone()) {
                    registrar.interrupt();
                }
                registrar.join(SECONDS.toMillis(5));
                assertThat(registrar.isAlive()).isFalse();
            }
        }
    }

    @Test
    void eachRegistrationKeepsItsProviderLoaderAndSkipsInheritedApplicationState() throws Exception {
        final var cluster = pool(true);
        final var prior = Thread.currentThread().getContextClassLoader();
        final var state = new FailoverTestProvider.State();
        final var created = new CompletableFuture<ClassLoader>();
        final var closed = new CompletableFuture<ClassLoader>();
        final var inherited = new InheritableThreadLocal<String>();
        final var value = new CompletableFuture<String>();
        final var loader = new ClassLoader(prior) { };
        try (var first = FailoverTestProvider.builder(new FailoverTestProvider.State()).withConnectionPoolConfig(cluster).buildMailer()) {
            state.onCreate = () -> {
                created.complete(Thread.currentThread().getContextClassLoader());
                value.complete(inherited.get());
            };
            state.beforeClose = () -> closed.complete(Thread.currentThread().getContextClassLoader());
            final Mailer other;
            try {
                inherited.set("caller context");
                Thread.currentThread().setContextClassLoader(loader);
                other = FailoverTestProvider.builder(state).withConnectionPoolConfig(cluster).buildMailer();
            } finally {
                Thread.currentThread().setContextClassLoader(prior);
                inherited.remove();
            }
            try (other) {
                assertThat(created.get(5, SECONDS)).isSameAs(loader);
                assertThat(value.get(5, SECONDS)).isNull();
            }
            assertThat(closed.get(5, SECONDS)).isSameAs(loader);
        }
    }

    private static void awaitOnWorker(final CountDownLatch gate) {
        try {
            await(gate);
        } catch (InterruptedException stopped) {
            throw new AssertionError(stopped);
        }
    }

    private static void assertRefusal(final Throwable refusal) {
        assertThat(refusal).isInstanceOf(IllegalStateException.class).hasMessageContaining("closeAsync()");
    }

    private static Mailer independent() {
        return factory().mailerBuilder().withTransportModeLoggingOnly(true).buildMailer();
    }

    private static ConnectionPoolConfig pool(final boolean eager) {
        return ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(eager ? 1 : 0)
                .withMaxSize(1).withExpireAfter(Duration.ZERO).build();
    }
}
