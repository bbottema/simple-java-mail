package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Session;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;

import java.net.ConnectException;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Force changes during inspection without opening a connection or consuming a recovery visit. */
@Timeout(10)
class PoolCapacityWatchTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

    @Test
    void aRecheckDuringSelectionRemovesAnObsoleteSkipFromTheNextStagesEvidence() throws Exception {
        final var clock = new AtomicLong();
        final var policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true)
                .withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
        final var runtime = new FactoryMailerRuntime(MAIL.getConfig(), new FactorySendingLimits(), clock::get);
        try (var primary = (MailerImpl) new MailerRegularBuilderImpl(MAIL.getConfig(), runtime)
                .withSMTPServer("localhost", 1).withConnectionPoolConfig(coldPool()).buildMailer()) {
            final var member = primary.connectionObserver();
            final var selection = new PoolCapacity.Selection(primary, policy, null);
            member.connectionStarting().failed(new AuthenticationFailedException("rejected"));
            assertThat(selection.test(member)).isFalse();

            // The same predicate runs again when a selector wakes. The earlier exclusion is now out of date.
            clock.set(10);
            assertThat(selection.test(member)).isTrue();
            final var exclusions = new ConnectionSetupFailure.FailureHistory();
            selection.recordExclusions(exclusions);
            assertThat(exclusions.isEmpty()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aDuePeerMayBeTriedButRetirementCannotEraseItsRestriction(final boolean cleanup) throws Exception {
        final var now = new AtomicLong();
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10)).build();
        final var runtime = new FactoryMailerRuntime(MAIL.getConfig(), new FactorySendingLimits(), now::get);
        try (var primary = (MailerImpl) new MailerRegularBuilderImpl(MAIL.getConfig(), runtime)
                .withSMTPServer("localhost", 1).withConnectionPoolConfig(coldPool()).buildMailer();
             var peer = (MailerImpl) new MailerRegularBuilderImpl(MAIL.getConfig(), runtime)
                     .withSMTPServer("localhost", 2).withConnectionPoolConfig(coldPool()).buildMailer()) {
            final var member = peer.connectionObserver();
            final var history = new ConnectionSetupFailure.FailureHistory();
            final var restriction = new ConnectionSetupFailure(cleanup ? new ConnectException() : new AuthenticationFailedException());
            if (cleanup) {
                restriction.addSuppressed(new IllegalStateException("cleanup"));
            }
            member.connectionStarting().failed(restriction);
            member.connectionStarting().failed(new ConnectException());
            now.set(10);
            final var selection = new PoolCapacity.Selection(primary, policy, java.util.Set.of(member));
            assertThat(selection.forRetainedRoute(history).test(member)).isTrue();
            peer.closeAsync().get(3, SECONDS);
            assertThat(history.blockingFailure(policy)).isSameAs(restriction);
        }
    }

    @Test
    void losingTheNewRouteDoesNotDiscardTheAlreadyDuePrimaryAlarm() throws Exception {
        final var properties = new SessionProperties();
        final var clock = new AtomicLong();
        final var alarm = new CountDownLatch(1);
        try (var fallback = mailer(properties);
             var primary = failedPrimary(fallback, clock);
             var watch = new PoolCapacityWatch(primary, alarm::countDown)) {
            properties.onInspection = () -> {
                clock.addAndGet(Duration.ofMinutes(1).toNanos());
                throw new IllegalStateException("Could not read the fallback");
            };
            assertThatThrownBy(watch::refreshAndCheckCapacity).hasMessage("Could not read the fallback");
            assertThat(alarm.await(3, SECONDS)).as("recovery without a membership change").isTrue();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        }
    }

    @Test
    void aFailedSwitchStillHearsTheNextOpeningOnTheFallback() throws Exception {
        final var properties = new SessionProperties();
        final var signals = new AtomicInteger();
        try (var fallback = mailer(properties);
             var primary = failedPrimary(fallback, new AtomicLong());
             var watch = new PoolCapacityWatch(primary, signals::incrementAndGet)) {
            primary.connectionObserver().connectionStarting().connected();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            primary.connectionObserver().connectionStarting().failed(new ConnectException());
            properties.onInspection = () -> {
                properties.onInspection = null;
                throw new IllegalStateException("Fail the first check on the new route");
            };
            assertThatThrownBy(watch::refreshAndCheckCapacity).isInstanceOf(IllegalStateException.class);
            final int beforeJoin = signals.get();
            final UUID cluster = fallback.getOperationalConfig().getClusterKey();
            try (var peer = MAIL.mailerBuilder().withSMTPServer("localhost", 1)
                    .withConnectionPoolConfig(coldPool().toBuilder().withClusterKey(cluster).build()).buildMailer()) {
                assertThat(signals.get()).isGreaterThan(beforeJoin);
                assertThat(watch.refreshAndCheckCapacity()).isTrue();
            }
        }
    }

    @Test
    void passiveChecksDoNotReadApplicationSessionProperties() throws Exception {
        final var properties = new SessionProperties();
        final var reads = new AtomicInteger();
        try (var mailer = mailer(properties);
             var watch = new PoolCapacityWatch(mailer, () -> { })) {
            properties.onOwnerRead = reads::incrementAndGet;
            assertThat(mailer.capacity().hasPoolCapacity()).isTrue();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            assertThat(reads).hasValue(0);
        }
    }

    @Test
    void aFailedFirstSnapshotStillObservesLaterClusterMembership() throws Exception {
        final var properties = new SessionProperties();
        final var changed = new CountDownLatch(1);
        try (var primary = mailer(properties);
             var watch = new PoolCapacityWatch(primary, changed::countDown)) {
            properties.onInspection = () -> {
                properties.onInspection = null;
                throw new IllegalStateException("Temporary pool lookup failure");
            };
            assertThatThrownBy(watch::refreshAndCheckCapacity)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("Temporary pool lookup failure");

            final UUID cluster = primary.getOperationalConfig().getClusterKey();
            try (var member = MAIL.mailerBuilder().withSMTPServer("localhost", 1)
                    .withConnectionPoolConfig(coldPool().toBuilder().withClusterKey(cluster).build())
                    .buildMailer()) {
                assertThat(changed.await(3, SECONDS)).isTrue();
                assertThat(watch.refreshAndCheckCapacity()).isTrue();
            }
        }
    }

    @Test
    void aFailedFirstSnapshotStillObservesPrimaryRecovery() throws Exception {
        final var properties = new SessionProperties();
        final var changed = new CountDownLatch(1);
        try (var fallback = mailer(properties);
             var primary = failedPrimary(fallback, new AtomicLong());
             var watch = new PoolCapacityWatch(primary, changed::countDown)) {
            properties.onInspection = () -> {
                properties.onInspection = null;
                throw new IllegalStateException("Temporary fallback lookup failure");
            };
            assertThatThrownBy(watch::refreshAndCheckCapacity)
                    .isInstanceOf(IllegalStateException.class);
            primary.connectionObserver().connectionStarting().connected();
            assertThat(changed.await(3, SECONDS)).isTrue();
        }
    }

    @Test
    void aSuccessfulFirstSnapshotNeedsOnlyOneInspectionOnLaterChecks() throws Exception {
        final var properties = new SessionProperties();
        final var lookups = new AtomicInteger();
        try (var primary = mailer(properties);
             var watch = new PoolCapacityWatch(primary, () -> { })) {
            properties.onInspection = lookups::incrementAndGet;
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            assertThat(lookups).hasValue(2);
            lookups.set(0);
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            assertThat(lookups).hasValue(1);
        }
    }

    @Test
    void aDeadlineCheckBorrowsOnlyTheLiveOwnersSession() throws Exception {
        final var checked = new AtomicInteger();
        final var session = Session.getInstance(new SessionProperties());
        try (var peer = (MailerImpl) MAIL.mailerBuilder(session).withConnectionPoolConfig(coldPool()).buildMailer()) {
            final var observer = peer.connectionObserver();
            final var checking = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            final var provider = CompletableFuture.runAsync(() -> observer.checkDeadlineSupport(() -> {
                checked.incrementAndGet();
                assertThatThrownBy(peer::close).isInstanceOf(IllegalStateException.class);
                checking.countDown();
                try {
                    assertThat(release.await(5, SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }));
            try {
                assertThat(checking.await(5, SECONDS)).isTrue();
                assertThat(peer.closeAsync()).isNotDone();
                assertThat(MailerImpl.selectedOwnerOrNull(session)).isSameAs(peer);
            } finally {
                release.countDown();
            }
            provider.get(5, SECONDS);
            peer.closeAsync().get(5, SECONDS);
            try (var replacement = MAIL.mailerBuilder(session).withConnectionPoolConfig(coldPool()).buildMailer()) {
                // A stale membership snapshot cannot inspect the next owner's Session.
                observer.checkDeadlineSupport(checked::incrementAndGet);
                assertThat(checked).hasValue(1);
                assertThat(MailerImpl.selectedOwnerOrNull(session)).isSameAs(replacement);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void selectionDoesNotCallApplicationPropertiesUnderTheSharedLoadBalancerLock(final boolean failover) throws Exception {
        final var properties = new SessionProperties();
        final var lookups = new AtomicInteger();
        try (var stage = mailer(properties)) {
            properties.onOwnerRead = lookups::incrementAndGet;
            final var control = new MailSendControl(null, stage.operations().timers());
            final var selected = failover
                    ? stage.connectionCandidates(control, new PoolCapacity.Selection(stage, FailoverPolicy.builder().build(), null), null, 0).chosen
                    : stage.connectionCandidate(control, null);
            assertThat(selected.getSession()).isSameAs(stage.getSession());
            assertThat(lookups).hasValue(0);
        }
    }

    @Test
    void selectionCanSkipAnIncidentWhileAnotherThreadInspectsTheProviderException() throws Exception {
        final var provider = new MessagingException("refused", new ConnectException());
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build();
        try (var fallback = mailer(new SessionProperties());
             var primary = failedPrimary(fallback, new AtomicLong());
             var control = new MailSendControl(null, primary.operations().timers())) {
            primary.connectionObserver().connectionStarting().failed(provider);
            // MessagingException.getCause() takes this monitor. Selection must consult settled facts only.
            synchronized (provider) {
                final var selection = CompletableFuture.supplyAsync(() -> primary.connectionCandidates(control,
                        new PoolCapacity.Selection(primary, policy, null), null, 0));
                final var excluded = selection.get(3, SECONDS);
                assertThat(excluded.members).hasSize(1);
                assertThat(excluded.chosen).isNull();
                assertThat(CompletableFuture.supplyAsync(primary.capacity()::hasPoolCapacity).get(3, SECONDS)).isTrue();
            }
        }
    }

    @Test
    void losingTheFallbackDuringSubscriptionKeepsThePrimaryRecoverySignal() throws Exception {
        final var properties = new SessionProperties();
        final var signals = new AtomicInteger();
        try (var fallback = mailer(properties);
             var primary = failedPrimary(fallback, new AtomicLong());
             var watch = new PoolCapacityWatch(primary, signals::incrementAndGet)) {
            properties.onInspection = () -> {
                properties.onInspection = null;
                fallback.closeAsync().join();
            };
            assertThat(watch.refreshAndCheckCapacity()).isFalse();
            assertThat(fallback.operations().isClosing()).isTrue();
            final int beforeRecovery = signals.get();
            primary.connectionObserver().connectionStarting().connected();
            assertThat(signals.get()).isGreaterThan(beforeRecovery);
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
        }
    }

    @Test
    void maximumRecheckIntervalIsStillATimerUntilAnotherCallerClaimsIt() throws Exception {
        final var clock = new AtomicLong();
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(Long.MAX_VALUE)).build();
        try (var fallback = mailer(new SessionProperties());
             var primary = failedPrimary(fallback, clock, policy);
             var watch = new PoolCapacityWatch(primary, () -> { })) {
            final var timers = primary.operations().timers();
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            assertThat(timers.getQueue()).hasSize(1);
            clock.set(Long.MAX_VALUE);
            try (var visit = primary.definition().recovery.openVisit(policy)) {
                assertThat(visit.shouldAttemptConnection()).isTrue();
                assertThat(watch.refreshAndCheckCapacity()).isTrue();
                assertThat(timers.getQueue()).isEmpty();
            }
        }
    }

    @Test
    void timeSpentInspectingTheFallbackDoesNotRestartThePrimaryRecheckInterval() throws Exception {
        final var properties = new SessionProperties();
        final var signal = new CountDownLatch(1);
        final var lookups = new AtomicInteger();
        final var clock = new AtomicLong(Long.MAX_VALUE - 100);
        try (var fallback = mailer(properties);
             var primary = failedPrimary(fallback, clock);
             var watch = new PoolCapacityWatch(primary, signal::countDown)) {
            properties.onInspection = () -> {
                if (lookups.incrementAndGet() == 2) {
                    // The second snapshot has already read the primary's delay. Its recheck is now due.
                    clock.addAndGet(Duration.ofMinutes(1).toNanos());
                }
            };
            assertThat(watch.refreshAndCheckCapacity()).isTrue();
            assertThat(lookups).hasValue(2);
            assertThat(signal.await(2, SECONDS)).as("primary already due at the end of inspection").isTrue();
        }
    }

    private static MailerImpl mailer(final SessionProperties properties) {
        return ObservedPool.build(() -> {
            final Runnable action = properties.onInspection;
            if (action != null) {
                action.run();
            }
        }, () -> MAIL.mailerBuilder(Session.getInstance(properties)).withConnectionPoolConfig(coldPool()).buildMailer());
    }

    private static MailerImpl failedPrimary(final MailerImpl fallback, final AtomicLong clock) {
        return failedPrimary(fallback, clock, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofMinutes(1)).build());
    }

    private static MailerImpl failedPrimary(final MailerImpl fallback, final AtomicLong clock, final FailoverPolicy policy) {
        final var runtime = new FactoryMailerRuntime(MAIL.getConfig(), new FactorySendingLimits(), clock::get);
        final var primary = new MailerFromSessionBuilderImpl(MAIL.getConfig(), runtime).usingSession(Session.getInstance(new SessionProperties()))
                .withConnectionPoolConfig(coldPool()).withFailoverMailer(fallback, policy).buildMailer();
        primary.connectionObserver().connectionStarting().failed(new ConnectException());
        return primary;
    }

    private static ConnectionPoolConfig coldPool() {
        return ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
    }

    private static final class SessionProperties extends Properties {
        private volatile Runnable onOwnerRead;
        private volatile Runnable onInspection;

        SessionProperties() {
            setProperty("mail.transport.protocol", "smtp");
            setProperty("mail.smtp.host", "localhost");
            setProperty("mail.smtp.port", "1");
        }

        @Override
        public Object get(final Object key) {
            final Runnable action = onOwnerRead;
            if (action != null && MailerImpl.SESSION_OWNER.equals(key)) {
                action.run();
            }
            return super.get(key);
        }
    }
}
