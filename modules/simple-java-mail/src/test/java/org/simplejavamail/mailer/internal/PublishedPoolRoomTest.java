package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.PullResult.CONTINUE;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;
import static org.simplejavamail.mailer.internal.ReplayBarrier.awaitState;

/** Leave admission and the real cluster independent. Observe offers before the application executor picks them up. */
@Timeout(30)
@SuppressWarnings("try")
class PublishedPoolRoomTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final ArrayDeque<Runnable> inspections = new ArrayDeque<>();
    private final ArrayDeque<Runnable> offers = new ArrayDeque<>();
    private final AtomicInteger jobs = new AtomicInteger();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anotherInspectionCannotHideTheReturnOfABusyMember(final boolean alsoNotify) throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var owner = sender(smtp.port(), UUID.randomUUID(), null);
             var held = new HeldConnection(owner);
             var orders = listen(owner)) {
            drain();
            assertThat(offers).isEmpty();
            final var signals = new AtomicInteger();
            try (var other = alsoNotify ? owner.capacity().listener().onPoolCapacity(signals::incrementAndGet).register() : null) {
                drain();
                assertThat(signals).hasValue(0);
                assertThat(offers).isEmpty();
                held.close();
                inspectOnce();
                assertThat(offers).as("offer before the next shared pool read").hasSize(1);
                drain();
                assertThat(offers).hasSize(1);
                assertThat(signals).hasValue(alsoNotify ? 1 : 0);
                assertThat(owner.capacity().hasAsyncCapacity()).isTrue();
                offers.remove().run();
                assertThat(jobs).hasValue(1);
                drain();
                assertThat(smtp.connectionCount()).isOne();
            }
        }
    }

    @Test
    void aPositivePoolNotificationBeforeAdmissionReopensCannotEraseTheOpening() throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var owner = sender(smtp.port(), UUID.randomUUID(), null);
             var held = new HeldConnection(owner);
             var orders = listen(owner)) {
            drain();
            final var signals = new AtomicInteger();
            try (var other = owner.capacity().listener().onPoolCapacity(signals::incrementAndGet).register()) {
                drain();
                try (var busy = owner.async().sendReservation().reserveIfAvailable().orElseThrow()) {
                    held.close();
                    drain();
                    assertThat(signals).hasValue(1);
                    assertThat(offers).isEmpty();
                }
                // Bulk can take the place on this very pass if Orders needs another shared read.
                inspectOnce();
                assertThat(offers).as("Orders can use the opening seen by its sibling").hasSize(1);
                offers.remove().run();
                assertThat(jobs).hasValue(1);
            }
        }
    }

    @Test
    void aRegistrationThatPausedDuringTheOpeningMustStartWithAFreshRead() throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var owner = sender(smtp.port(), UUID.randomUUID(), null);
             var held = new HeldConnection(owner);
             var orders = listen(owner)) {
            drain();
            orders.pause();
            held.close();
            drain();
            assertThat(offers).isEmpty();
            orders.resume();
            inspectOnce();
            assertThat(offers).as("no task before a new inspection completes").isEmpty();
            drain();
            assertThat(offers).hasSize(1);
            orders.closeAsync().get(8, SECONDS);
            offers.remove().run();
            assertThat(jobs).hasValue(0);
            assertThat(owner.capacity().hasAsyncCapacity()).isTrue();
        }
    }

    @Test
    void aFullEligiblePoolCannotUseSpareRoomOnTheSkippedRoute() throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var other = sender(smtp.port(), UUID.randomUUID(), null);
             var owner = sender(smtp.port(), UUID.randomUUID(), other);
             var held = new HeldConnection(owner);
             var orders = listen(owner)) {
            drain();
            try (var unrelated = new HeldConnection(other)) {
                assertThat(owner.capacity().hasPoolCapacity()).isFalse();
            }
            drain();
            assertThat(offers).as("the other relay is outside the busy cluster").isEmpty();
            held.close();
            inspectOnce();
            assertThat(offers).hasSize(1);
            // Another borrower gets there before our task runs. Return admission and rearm.
            try (var competitor = new HeldConnection(owner)) {
                offers.remove().run();
                assertThat(jobs).hasValue(0);
                assertThat(owner.capacity().hasAsyncCapacity()).isTrue();
                drain();
                assertThat(offers).isEmpty();
            }
            inspectOnce();
            offers.remove().run();
            assertThat(jobs).hasValue(1);
            owner.definition().recovery.signalCapacityChange();
            drain();
            assertThat(offers).as("only wakeUp can restart an empty outbox").isEmpty();
        }
    }

    @Test
    void aPeerMayReopenButLosingBypassPermissionInvalidatesTheRoute() throws Exception {
        final UUID cluster = UUID.randomUUID();
        try (var smtp = new RecordingSmtpServer();
             var fallback = sender(smtp.port(), UUID.randomUUID(), null);
             var primary = sender(smtp.port(), cluster, fallback);
             var peer = sender(smtp.port(), cluster, null);
             var first = new HeldConnection(primary);
             var second = new HeldConnection(peer);
             var orders = listen(primary)) {
            drain();
            second.close();
            inspectOnce();
            assertThat(offers).as("any eligible member can supply room").hasSize(1);
            primary.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("denied"));
            offers.remove().run();
            assertThat(jobs).hasValue(0);
            assertThat(primary.capacity().hasAsyncCapacity()).isTrue();
            drain();
            assertThat(offers).isEmpty();
            primary.connectionObserver().connectionStarting().connected();
            drain();
            offers.remove().run();
            assertThat(jobs).hasValue(1);
        }
    }

    @Test
    void recoveryOfThePrimaryRequiresANewRouteBeforeOfferingFallbackRoom() throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var fallback = sender(smtp.port(), UUID.randomUUID(), null);
             var primary = sender(smtp.port(), UUID.randomUUID(), fallback);
             var held = new HeldConnection(primary);
             var alternate = new HeldConnection(fallback);
             var orders = listen(primary)) {
            primary.connectionObserver().connectionStarting().failed(new ConnectException("outage"));
            drain();
            primary.connectionObserver().connectionStarting().connected();
            alternate.close();
            drain();
            assertThat(offers).as("the live primary is busy").isEmpty();
            held.close();
            inspectOnce();
            offers.remove().run();
            assertThat(jobs).hasValue(1);
        }
    }

    @Test
    void openingDuringTheSharedReadSurvivesItsNegativeReply() throws Exception {
        try (var smtp = new RecordingSmtpServer();
             var owner = sender(smtp.port(), UUID.randomUUID(), null);
             var held = new HeldConnection(owner)) {
            final var module = owner.poolModule();
            final var calls = new AtomicInteger();
            final var observed = mock(BatchModule.class, delegatesTo(module));
            final var publishedReads = new AtomicInteger();
            doAnswer(call -> {
                assertThat(Thread.holdsLock(owner.requireAdmission())).isFalse();
                final var selected = module.selectTransport(call.getArgument(0), call.getArgument(1), true, null);
                final var registration = mock(SelectedPoolTransport.class, delegatesTo(selected));
                doAnswer(read -> {
                    assertThat(Thread.holdsLock(owner.requireAdmission())).isTrue();
                    publishedReads.incrementAndGet();
                    return selected.hasCapacity();
                }).when(registration).hasCapacity();
                return registration;
            }).when(observed).selectTransport(any(), any(), eq(true), isNull());
            doAnswer(call -> {
                assertThat(Thread.holdsLock(owner.requireAdmission())).isFalse();
                final boolean room = module.hasPoolCapacity(call.getArgument(0), call.getArgument(1));
                if (calls.incrementAndGet() == 2) {
                    assertThat(room).isFalse();
                    held.close();
                }
                return room;
            }).when(observed).hasPoolCapacity(any(), any());

            final var stage = spy(owner);
            doReturn(observed).when(stage).poolModule();
            try (var dispatcher = new CapacityDispatcher(stage);
                 var workers = captureInspections();
                 var orders = dispatcher.builder().withExecutor(offers::add).onAdmissionGrantedWhenPoolHasRoom(grant -> {
                     jobs.incrementAndGet();
                     return WAIT_FOR_WORK;
                 }).register()) {
                drain();
                assertThat(calls).as("both initial reads, no extra shared lookup").hasValue(2);
                assertThat(publishedReads).as("read the published capacity at the offer decision").hasValue(1);
                assertThat(offers).hasSize(1);
                offers.remove().run();
                assertThat(jobs).hasValue(1);
            }
        }
    }

    @Test
    void retiringAMemberCannotTransferItsOpeningToAReplacement() throws Exception {
        final UUID cluster = UUID.randomUUID();
        try (var smtp = new RecordingSmtpServer();
             var owner = sender(smtp.port(), cluster, null);
             var peer = sender(smtp.port(), cluster, null);
             var held = new HeldConnection(owner);
             var second = new HeldConnection(peer);
             var watch = new PoolCapacityWatch(owner, () -> { })) {
            watch.followBusyMembers();
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            second.close();
            assertThat(watch.hasPublishedRoom()).isTrue();
            peer.close();
            try (var replacement = sender(smtp.port(), cluster, null)) {
                assertThat(watch.hasPublishedRoom()).isFalse();
                assertThat(watch.refreshAndCheckCapacity()).isTrue();
            }
        }
    }

    @Test
    void aFailedInspectionInvalidatesRoomEvenWhenThePreviousPoolReopens() throws Exception {
        final var unreadable = new AtomicBoolean();
        try (var smtp = new RecordingSmtpServer();
             var owner = ObservedPool.build(() -> {
                 if (unreadable.get()) {
                     throw new IllegalStateException("missing route");
                 }
             }, () -> sender(smtp.port(), UUID.randomUUID(), null));
             var held = new HeldConnection(owner);
             var watch = new PoolCapacityWatch(owner, () -> { })) {
            watch.followBusyMembers();
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            held.close();
            assertThat(watch.hasPublishedRoom()).isTrue();
            unreadable.set(true);
            assertThatThrownBy(watch::refreshAndCheckCapacity).hasMessage("missing route");
            assertThat(watch.hasPublishedRoom()).isFalse();
            unreadable.set(false);
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        }
    }

    @Test
    void aLateReadCannotPublishForANewGenerationOfGrantListeners() throws Exception {
        final var entered = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var inspect = new AtomicBoolean();
        try (var smtp = new RecordingSmtpServer();
             var owner = ObservedPool.build(() -> {
                 if (inspect.compareAndSet(true, false)) {
                     entered.countDown();
                     await(resume, "complete the retired generation's inspection");
                 }
             }, () -> sender(smtp.port(), UUID.randomUUID(), null));
             var held = new HeldConnection(owner);
             var watch = new PoolCapacityWatch(owner, () -> { })) {
            watch.followBusyMembers();
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            inspect.set(true);
            final var inFlight = new FutureTask<>(watch::refreshAndCheckCapacity);
            new Thread(inFlight, "busy-route-inspection").start();
            try {
                await(entered, "shared read started");
                watch.forgetBusyMembers();
                watch.followBusyMembers();
            } finally {
                resume.countDown();
            }
            assertThat(await(inFlight, "shared read returned")).isFalse();
            held.close();
            assertThat(watch.hasPublishedRoom()).isFalse();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        }
    }

    @Test
    void aStalledSharedCheckLeavesTheLastPlaceAvailableToBulk() throws Exception {
        final var checking = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        final var calls = new AtomicInteger();
        final var bulkRan = new CountDownLatch(2);
        try (var smtp = new RecordingSmtpServer();
             var owner = ObservedPool.build(() -> {
                 if (calls.incrementAndGet() == 2) {
                     checking.countDown();
                     await(release, "return the shared lookup");
                 }
             }, () -> sender(smtp.port(), UUID.randomUUID(), null));
             var orders = owner.capacity().listener().onAdmissionGrantedWhenPoolHasRoom(grant -> {
                 jobs.incrementAndGet();
                 return WAIT_FOR_WORK;
             }).register()) {
            try {
                await(checking, "shared lookup blocks");
                try (var bulk = owner.capacity().listener().onAdmissionGranted(grant -> {
                    bulkRan.countDown();
                    return bulkRan.getCount() == 0 ? WAIT_FOR_WORK : CONTINUE;
                }).register()) {
                    await(bulkRan, "Bulk received successive turns");
                    assertThat(jobs).hasValue(0);
                }
            } finally {
                release.countDown();
            }
            awaitState(() -> jobs.get() == 1, "Orders can enter once the inspection finishes");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anOutstandingReadCannotEraseAnotherListenersInspection(final boolean replace) throws Exception {
        final var firstReading = new CountDownLatch(1);
        final var releaseFirst = new CountDownLatch(1);
        final var replacementReading = new CountDownLatch(1);
        final var releaseReplacement = new CountDownLatch(1);
        final var reads = new AtomicInteger();
        final var firstCalls = new AtomicInteger();
        final var nextCalls = new AtomicInteger();
        try (var owner = ObservedPool.build(() -> {
            final int read = reads.incrementAndGet();
            if (read == 1) {
                firstReading.countDown();
                await(releaseFirst, "first inspection returns");
            } else if (read == 2 && replace) {
                replacementReading.countDown();
                await(releaseReplacement, "replacement inspection returns");
            }
        }, () -> sender(1, UUID.randomUUID(), null));
             var workers = captureInspections();
             var dispatcher = new CapacityDispatcher(owner);
             var first = dispatcher.builder().onPoolCapacity(firstCalls::incrementAndGet).register()) {
            final var original = runInspection();
            try {
                await(firstReading, "first inspection started");
                if (replace) {
                    await(first.closeAsync(), "retire the first watch");
                }
                try (var next = dispatcher.builder().onPoolCapacity(nextCalls::incrementAndGet).register()) {
                    final var following = runInspection();
                    if (replace) {
                        await(replacementReading, "replacement owns a new inspection");
                    } else {
                        await(following, "sibling requested its own inspection");
                    }
                    releaseFirst.countDown();
                    await(original, "original inspection settled");
                    if (replace) {
                        // The old reply cannot free the replacement's inspection slot.
                        final var arrivals = new AtomicInteger();
                        try (var other = dispatcher.builder().onPoolCapacity(arrivals::incrementAndGet).register()) {
                            inspectOnce();
                            assertThat(reads).as("the replacement still owns the inspection").hasValue(2);
                            releaseReplacement.countDown();
                            await(following, "replacement finished");
                            drain();
                            assertThat(arrivals).hasValue(1);
                        }
                    } else {
                        drain();
                    }
                    assertThat(firstCalls).hasValue(replace ? 0 : 1);
                    assertThat(nextCalls).hasValue(1);
                }
            } finally {
                releaseFirst.countDown();
                releaseReplacement.countDown();
            }
        }
    }

    private FutureTask<Void> runInspection() {
        assertThat(inspections).hasSize(1);
        final var worker = new FutureTask<Void>(inspections.remove(), null);
        new Thread(worker, "watch-inspection").start();
        return worker;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theSecondSnapshotCanDiscoverAPeerThatAlreadyChanged(final boolean replace) throws Exception {
        final UUID cluster = UUID.randomUUID();
        final var now = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), now::get);
        final var wait = Duration.ofHours(1);
        final var pool = ConnectionPoolConfig.builder().withClusterKey(cluster).withCoreSize(0).withMaxSize(1).build();
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(wait).build();
        try (var smtp = new RecordingSmtpServer();
             var fallback = sender(smtp.port(), UUID.randomUUID(), null);
             var owner = (MailerImpl) new MailerRegularBuilderImpl(mail.getConfig(), runtime).withSMTPServer("localhost", smtp.port())
                     .withProperty("mail.host", "localhost").withTransportStrategy(TransportStrategy.SMTP)
                     .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                     .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                     .withConnectionPoolConfig(pool).withFailoverMailer(fallback, policy).buildMailer();
             var peer = sender(smtp.port(), cluster, null);
             var held = new HeldConnection(owner);
             var other = replace ? new HeldConnection(peer) : null) {
            // The first pass stops at the primary. The peer becomes visible on the second pass,
            // when the primary is due for a recheck but still has no free connection.
            owner.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("blocked"));
            final var module = owner.poolModule();
            final var observed = mock(BatchModule.class, delegatesTo(module));
            final var stage = spy(owner);
            doReturn(observed).when(stage).poolModule();
            final var lookups = new AtomicInteger();
            doAnswer(call -> {
                final var members = module.poolMembers(cluster);
                final var ordered = new LinkedHashMap<Session, PoolConnectionObserver>();
                ordered.put(owner.getSession(), members.get(owner.getSession()));
                ordered.put(peer.getSession(), members.get(peer.getSession()));
                if (lookups.incrementAndGet() == 2) {
                    now.set(wait.toNanos());
                }
                return ordered;
            }).when(observed).poolMembers(cluster);

            if (replace) {
                replaceDuringAddressedLookup(stage, peer, other, pool, cluster, observed, module);
            } else {
                recoverBeforeSubscription(stage, peer, cluster, observed, module);
            }
        }
    }

    private void replaceDuringAddressedLookup(final MailerImpl stage, final MailerImpl peer, final HeldConnection held,
            final ConnectionPoolConfig pool, final UUID cluster, final BatchModule observed, final BatchModule module) throws Exception {
        final var replacement = new AtomicReference<Mailer>();
        final Session session = peer.getSession();
        doAnswer(call -> {
            held.close();
            peer.close();
            replacement.set(mail.mailerBuilder(session).withConnectionPoolConfig(pool).buildMailer());
            return module.selectTransport(cluster, session, true, null);
        }).when(observed).selectTransport(eq(cluster), eq(session), eq(true), isNull());
        try (var watch = new PoolCapacityWatch(stage, () -> { })) {
            watch.followBusyMembers();
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            assertThat(replacement.get()).isNotNull();
            assertThat(watch.hasPublishedRoom()).as("the new registration needs its own inspection").isFalse();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        } finally {
            if (replacement.get() != null) {
                replacement.get().close();
            }
        }
    }

    private static void recoverBeforeSubscription(final MailerImpl stage, final MailerImpl peer, final UUID cluster,
            final BatchModule observed, final BatchModule module) {
        peer.connectionObserver().connectionStarting().failed(new ConnectException("outage"));
        final var signals = new AtomicInteger();
        doAnswer(call -> {
            final boolean room = module.hasPoolCapacity(cluster, call.getArgument(1));
            if (!room) {
                peer.connectionObserver().connectionStarting().connected();
            }
            return room;
        }).when(observed).hasPoolCapacity(eq(cluster), any());
        try (var watch = new PoolCapacityWatch(stage, signals::incrementAndGet)) {
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            assertThat(signals).as("peer recovered after the last read and before subscription").hasValue(1);
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        }
    }

    private CapacityRegistration listen(final MailerImpl owner) throws Exception {
        try (var workers = captureInspections()) {
            return owner.capacity().listener().withExecutor(offers::add).withParallelism(3)
                    .onAdmissionGrantedWhenPoolHasRoom(grant -> {
                        assertThat(owner.capacity().hasAsyncCapacity()).isFalse();
                        jobs.incrementAndGet();
                        return WAIT_FOR_WORK;
                    }).register();
        }
    }

    private MailerImpl sender(final int port, final UUID cluster, final MailerImpl fallback) {
        final var builder = mail.mailerBuilder().withSMTPServer("localhost", port)
                .withProperty("mail.host", "localhost").withTransportStrategy(TransportStrategy.SMTP)
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withClusterKey(cluster).withCoreSize(0)
                        .withMaxSize(1).withExpireAfter(Duration.ofMinutes(1)).build());
        if (fallback != null) {
            builder.withFailoverMailer(fallback, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build());
        }
        return (MailerImpl) builder.buildMailer();
    }

    private AutoCloseable captureInspections() {
        return mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                doAnswer(call -> {
                    inspections.addLast(call.getArgument(0));
                    return null;
                }).when(executor).execute(any(Runnable.class)));
    }

    private void inspectOnce() {
        assertThat(inspections).hasSize(1);
        inspections.remove().run();
    }

    private void drain() {
        for (int pass = 0; pass < 24 && !inspections.isEmpty(); pass++) {
            inspectOnce();
        }
        assertThat(inspections).as("dispatcher went idle").isEmpty();
    }

    private static final class HeldConnection implements AutoCloseable {
        private LifecycleDelegatingTransport lease;

        HeldConnection(final MailerImpl owner) {
            lease = owner.poolModule().acquireTransport(owner.getOperationalConfig().getClusterKey(), owner.getSession(), true, null);
        }

        @Override
        public void close() {
            if (lease != null) {
                lease.signalTransportUsed();
                lease = null;
            }
        }
    }
}
