package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.MailSendHandlers;
import jakarta.mail.Message.RecipientType;

import jakarta.mail.Address;
import jakarta.activation.DataSource;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.MockedConstruction;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailSender;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.OperationalConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import testutil.retry.RetryProviderTransport;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.config.SimpleJavaMailConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;

import java.net.ConnectException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.IOException;
import java.time.Duration;
import java.security.cert.CertificateException;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static testutil.MailerTestConfig.updateMailer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;



@Timeout(20)
class ConnectionFailoverTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedRecheckCannotUseAnOutageToBypassAnEarlierRejection(final boolean pooled) throws Exception {
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var primary = new State();
        final var alternative = new State();
        final var denied = new AuthenticationFailedException("rejected");
        primary.connectFailure = new MessagingException("unavailable", new ConnectException());
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            try (var next = builder(alternative).buildMailer();
                 var sender = builder(primary, runtime).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
                sender.connectionObserver().connectionStarting().failed(denied);
                clock.set(Duration.ofSeconds(30).toNanos());
                if (pooled) {
                    assertThat(sender.capacity().hasPoolCapacity()).as("the original destination is due").isTrue();
                }
                assertThatThrownBy(() -> sender.sync().sendMail(email())).hasRootCause(denied);
                assertThat(primary.connections).hasValue(1);
                assertThat(alternative.connections).hasValue(0);
                if (pooled) {
                    assertThat(sender.capacity().hasPoolCapacity()).isFalse();
                }
                assertThatThrownBy(() -> sender.sync().sendMail(email())).hasRootCause(denied);
                primary.connectFailure = null;
                clock.set(Duration.ofSeconds(60).toNanos());
                sender.sync().sendMail(email());
                assertThat(primary.messages).hasSize(1);
                assertThat(alternative.connections).hasValue(0);
            }
        }
    }

    @Test
    void aLiveRefusalStillRestrictsTheSameTraversalAfterAnotherConnectionRecovers() throws Exception {
        final var shared = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0)
                .withMaxSize(1).withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build();
        final var first = new State();
        final var second = new State();
        final var outside = new State();
        final var refusal = new AuthenticationFailedException("rejected by A");
        first.connectFailure = refusal;
        second.connectFailure = new MessagingException("offline", new ConnectException());
        try (var next = builder(outside).buildMailer();
             var strict = builder(second).withConnectionPoolConfig(shared).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer();
             var sender = builder(first).withConnectionPoolConfig(shared)
                     .withFailoverMailer(strict, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
            // Complete the other observation after the refusal publishes and before this visit moves on.
            final var recovered = new AtomicBoolean();
            final var recovery = sender.definition().recovery;
            final var detach = recovery.observeChanges(() -> {
                if (recovered.compareAndSet(false, true)) {
                    sender.connectionObserver().connectionStarting().connected();
                }
            });
            try {
                assertThatThrownBy(() -> sender.sync().sendMail(email())).hasRootCause(refusal);
                assertThat(recovered).isTrue();
                assertThat(first.connections).hasValue(1);
                assertThat(second.connections).hasValue(1);
                assertThat(outside.connections).hasValue(0);
            } finally {
                detach.run();
            }
        }
    }

    @Test
    void aNewRefusalAfterVisitingAMemberAppliesToTheNextSearch() throws Exception {
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), () -> 0);
        final var shared = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0)
                .withMaxSize(1).withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build();
        final var first = new State();
        final var second = new State();
        final var outside = new State();
        first.connectFailure = new MessagingException("first offline", new ConnectException());
        second.connectFailure = new MessagingException("second offline", new ConnectException());
        final var refusal = new AuthenticationFailedException("a different send was refused");
        try (var next = builder(outside, runtime).buildMailer();
             var strict = builder(second, runtime).withConnectionPoolConfig(shared)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer();
             var sender = builder(first, runtime).withConnectionPoolConfig(shared)
                     .withFailoverMailer(strict, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
            // Whichever member runs second, publish new evidence for the member this send already visited.
            final var visits = new AtomicInteger();
            first.onConnect = () -> {
                if (visits.incrementAndGet() == 2) {
                    strict.connectionObserver().connectionStarting().failed(refusal);
                }
            };
            second.onConnect = () -> {
                if (visits.incrementAndGet() == 2) {
                    sender.connectionObserver().connectionStarting().failed(refusal);
                }
            };

            sender.sync().sendMail(email());
            assertThat(first.connections).hasValue(1);
            assertThat(second.connections).hasValue(1);
            assertThat(outside.messages).hasSize(1);

            // Without advancing the clock, a fresh visit sees the refusal and the stricter policy blocks C.
            assertThat(sender.capacity().hasPoolCapacity()).isFalse();
            assertThatThrownBy(() -> sender.sync().sendMail(email())).hasRootCause(refusal);
            assertThat(visits).hasValue(2);
            assertThat(outside.messages).hasSize(1);
        }
    }

    @Test
    void aStricterSecondStageReceivesAllTheKindsBehindOneSkip() throws Exception {
        final var shared = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).build();
        final var both = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true)
                .withFailoverOnCertificateVerificationFailure(true).build();
        final var certificateOnly = FailoverPolicy.builder().withFailoverOnCertificateVerificationFailure(true).build();
        final var outside = new State();
        final var denied = new AuthenticationFailedException("rejected");
        try (var next = builder(outside).buildMailer();
             var second = builder(new State()).withConnectionPoolConfig(shared).withFailoverMailer(next, certificateOnly).buildMailer();
             var first = builder(new State()).withConnectionPoolConfig(shared).withFailoverMailer(second, both).buildMailer()) {
            first.connectionObserver().connectionStarting().failed(denied);
            first.connectionObserver().connectionStarting().failed(new CertificateException());
            second.connectionObserver().connectionStarting().failed(new ConnectException());
            assertThat(first.capacity().hasPoolCapacity()).isFalse();
            assertThatThrownBy(() -> first.sync().sendMail(email())).hasRootCause(denied);
            assertThat(outside.connections).hasValue(0);
        }
    }

    @Test
    void anAllowedFailedRecheckAlsoCarriesEarlierEvidenceToTheNextStage() throws Exception {
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var shared = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).build();
        final var primary = new State();
        primary.connectFailure = new MessagingException("unavailable", new ConnectException());
        final var outside = new State();
        final var denied = new AuthenticationFailedException("rejected");
        try (var next = builder(outside).buildMailer();
             var second = builder(new State()).withConnectionPoolConfig(shared).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer();
             var first = builder(primary, runtime).withConnectionPoolConfig(shared)
                     .withFailoverMailer(second, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
            first.connectionObserver().connectionStarting().failed(denied);
            clock.set(Duration.ofSeconds(30).toNanos());
            second.connectionObserver().connectionStarting().failed(new ConnectException());
            assertThatThrownBy(() -> first.sync().sendMail(email())).hasRootCause(denied);
            assertThat(primary.connections).hasValue(1);
            assertThat(outside.connections).hasValue(0);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDepartingPeerCannotEraseTheAuthenticationFailureSeenByAnEarlierStage(final boolean duringSelection) throws Exception {
        final var shared = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1)
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build();
        final var initial = new State();
        final var strict = new State();
        final var denied = new State();
        final var outside = new State();
        final var clock = new SelectionClock();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::now);
        final var rejected = new AuthenticationFailedException("rejected credentials");
        initial.connectFailure = new MessagingException("refused", new ConnectException());
        strict.connectFailure = new MessagingException("refused", new ConnectException());
        try (var next = builder(outside).buildMailer();
             var second = builder(strict).withConnectionPoolConfig(shared).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer();
             var peer = builder(denied).withConnectionPoolConfig(shared).buildMailer();
             var sender = builder(initial, runtime).withConnectionPoolConfig(shared)
                     .withFailoverMailer(second, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
            peer.connectionObserver().connectionStarting().failed(rejected);
            if (duringSelection) {
                assertThat(sendWhilePeerRetires(sender, peer, clock)).isInstanceOf(MailException.class).hasRootCause(rejected);
            } else {
                strict.onConnect = () -> peer.closeAsync().join();
                assertThatThrownBy(() -> sender.sync().sendMail(email())).isInstanceOf(MailException.class).hasRootCause(rejected);
            }
            assertThat(strict.connections).hasValue(1);
            assertThat(initial.connections).hasValue(1);
            assertThat(denied.connections).hasValue(0);
            assertThat(outside.connections).hasValue(0);
        }
    }

    private Throwable sendWhilePeerRetires(final MailerImpl sender, final Mailer peer, final SelectionClock clock) throws Exception {
        sender.connectionObserver().connectionStarting().failed(new ConnectException());
        clock.pauseNextReading.set(true);
        final var pending = new FutureTask<>(() -> catchThrowable(() -> sender.sync().sendMail(email())));
        new Thread(pending, "selecting-cluster-member").start();
        try {
            await(clock.checkingLastMember);
            peer.closeAsync().get(2, TimeUnit.SECONDS);
        } finally {
            clock.continueSelection.countDown();
        }
        return pending.get(5, TimeUnit.SECONDS);
    }

    /** Hold the last member's due recheck after the refusal was seen but before the pool binds the surviving members. */
    private static final class SelectionClock {
        private final CountDownLatch checkingLastMember = new CountDownLatch(1);
        private final CountDownLatch continueSelection = new CountDownLatch(1);
        private final AtomicBoolean pauseNextReading = new AtomicBoolean();

        long now() {
            if (pauseNextReading.getAndSet(false)) {
                checkingLastMember.countDown();
                await(continueSelection);
            }
            return checkingLastMember.getCount() == 0 ? TimeUnit.MINUTES.toNanos(1) : 0L;
        }
    }

    @ParameterizedTest
    // Both public result paths check pooled and direct acquisition and both failover states.
    @CsvSource({"false,false,false", "true,true,false", "false,true,true", "true,false,true"})
    void connectionFailuresKeepThePublicExceptionContract(final boolean usePooling, final boolean asynchronous, final boolean configuredFailover)
            throws Exception {
        final State primary = new State();
        primary.connectFailure = configuredFailover ? new AuthenticationFailedException("rejected credentials")
                : new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final ExecutorService workers = connectionTestExecutor(usePooling);
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            try (Mailer alternative = builder(secondary).buildMailer()) {
                final MailerFromSessionBuilderImpl configured = updateMailer(builder(primary), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withExecutorService(workers).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
                if (configuredFailover) {
                    configured.withFailoverMailer(alternative, FailoverPolicy.builder().build());
                }
                try (Mailer initiating = configured.buildMailer()) {
                    final Throwable failure = asynchronous
                            ? catchThrowable(() -> initiating.async().sendMail(email()).getCompletion().join()).getCause()
                            : catchThrowable(() -> initiating.sync().sendMail(email()));
                    assertThat(failure).isInstanceOf(MailException.class);
                    // Pool acquisition retains its upstream setup wrapper; neither path replaces the provider's original failure.
                    final Throwable providerFailure = usePooling ? failure.getCause().getCause() : failure.getCause();
                    assertThat(providerFailure).isSameAs(primary.connectFailure);
                    assertThat(outcomes).hasSize(1);
                    assertThat(outcomes.get(0).getFailure()).containsSame(failure);
                    assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
                    assertThat(primary.messages).isEmpty();
                    assertThat(secondary.connections).hasValue(0);
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,true", "true,false"})
    void overlappingDirectConnectionsRestorePrimaryPreference(final boolean successFinishesFirst, final boolean observed) throws Exception {
        final State primary = new State();
        final State secondary = new State();
        final CountDownLatch firstStarted = new CountDownLatch(1);
        final CountDownLatch bothStarted = new CountDownLatch(2);
        final CountDownLatch finishFailure = new CountDownLatch(1);
        final CountDownLatch finishSuccess = new CountDownLatch(1);
        primary.onConnect = () -> {
            final int attempt = primary.connections.get();
            if (attempt <= 2) {
                firstStarted.countDown();
                bothStarted.countDown();
                await(attempt == 1 ? finishFailure : finishSuccess);
            }
        };
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final ExecutorService workers = connectionTestExecutor(false);
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (Mailer alternative = builder(secondary).buildMailer()) {
                final MailerFromSessionBuilderImpl configured = updateMailer(builder(primary), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withExecutorService(workers).build()))
                        .withFailoverMailer(alternative, FailoverPolicy.builder().build());
                if (observed) {
                    configured.withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
                }
                try (Mailer initiating = configured.buildMailer()) {
                    try {
                        final var failedConnectionSend = initiating.async().sendMail(email());
                        await(firstStarted);
                        final var successfulConnectionSend = initiating.async().sendMail(email());
                        await(bothStarted);
                        if (successFinishesFirst) {
                            finishSuccess.countDown();
                            successfulConnectionSend.getCompletion().get(5, TimeUnit.SECONDS);
                        }
                        primary.connectFailure = new MessagingException("refused", new ConnectException());
                        finishFailure.countDown();
                        failedConnectionSend.getCompletion().get(5, TimeUnit.SECONDS);
                        primary.connectFailure = null;
                        finishSuccess.countDown();
                        successfulConnectionSend.getCompletion().get(5, TimeUnit.SECONDS);

                        assertThat(primary.messages).hasSize(1);
                        assertThat(secondary.messages).hasSize(1);
                        assertThat(((MailerImpl) initiating).connectionObserver().isBackgroundConnectionAllowed()).isTrue();
                        initiating.sync().sendMail(email());
                        assertThat(primary.messages).hasSize(2);
                        assertThat(secondary.messages).hasSize(1);
                        assertThat(primary.connections).hasValue(3);
                        assertThat(outcomes).hasSize(observed ? 3 : 0);
                    } finally {
                        finishFailure.countDown();
                        finishSuccess.countDown();
                    }
                }
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,true,false", "true,false,false", "true,true,false",
            "false,true,true", "true,false,true", "true,true,true"})
    void retainedScopesBorrowPoolLeasesOnlyWhenFailoverIsConfigured(final boolean usePooling, final boolean configuredFailover,
            final boolean simpleBatch) throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State selected = new State();
        final AtomicInteger closes = new AtomicInteger();
        selected.onClose = closes::incrementAndGet;
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            try (Mailer destination = builder(selected).buildMailer();
                 Mailer initiating = builder(primary).withFailoverMailer(destination, FailoverPolicy.builder().build()).buildMailer()) {
                final Mailer sender = configuredFailover ? initiating : destination;
                if (simpleBatch) {
                    sender.sync().sendMailsInSimpleBatch(List.of(email(), email()));
                } else {
                    sender.withOpenConnection(connection -> {
                        connection.sendMail(email());
                        connection.sendMail(email());
                        assertThat(closes).hasValue(0);
                    });
                }
                final boolean retainedLease = usePooling && configuredFailover;
                assertThat(selected.messages).hasSize(2);
                assertThat(selected.connections).hasValue(1);
                assertThat(closes).hasValue(retainedLease ? 0 : 1);
                destination.sync().sendMail(email());
                assertThat(selected.connections).hasValue(retainedLease ? 1 : 2);
                assertThat(selected.messages).hasSize(3);
            }
        }
    }

    /** Mockito's static module selection is thread-local; make it match the classpath simulated during builder construction. */
    private static ExecutorService connectionTestExecutor(final boolean usePooling) {
        return Executors.newFixedThreadPool(2, worker -> new Thread(() -> {
            try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
                modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
                worker.run();
            }
        }, "connection-contract-test"));
    }

    @Test
    void buildingWithoutFailoverLeavesBackgroundRecoveryEnabled() throws Exception {
        try (Mailer plain = mail.mailerBuilder().withSMTPServer("localhost", 2525)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            final DestinationConnectionObserver observer = ((MailerImpl) plain).connectionObserver();
            observer.connectionStarting().failed(new ConnectException("temporary outage"));
            assertThat(plain.getOperationalConfig().getFailoverPolicy()).isNull();
            assertThat(observer.isBackgroundConnectionAllowed()).isTrue();
        }
    }

    @Test
    void clearingFailoverBeforeBuildingDoesNotEnableRecoveryGatesOnEitherMailer() throws Exception {
        try (Mailer alternative = builder(new State()).buildMailer();
             Mailer plain = builder(new State()).withFailoverMailer(alternative, FailoverPolicy.builder().build())
                     .clearFailoverMailer().buildMailer()) {
            for (Mailer participant : List.of(plain, alternative)) {
                final DestinationConnectionObserver observer = ((MailerImpl) participant).connectionObserver();
                observer.connectionStarting().failed(new ConnectException("temporary outage"));
                assertThat(observer.isBackgroundConnectionAllowed()).isTrue();
            }
        }
    }

    @Test
    void configuringNestedFailoverEnablesRecoveryGatesOnlyOnItsParticipants() throws Exception {
        try (Mailer unrelated = builder(new State()).buildMailer();
             Mailer last = builder(new State()).buildMailer();
             Mailer middle = builder(new State()).withFailoverMailer(last, FailoverPolicy.builder().build()).buildMailer();
             Mailer first = builder(new State()).withFailoverMailer(middle, FailoverPolicy.builder().build()).buildMailer()) {
            assertThat(unrelated.getOperationalConfig().getFailoverPolicy()).isNull();
            for (Mailer participant : List.of(first, middle, last, unrelated)) {
                final DestinationConnectionObserver observer = ((MailerImpl) participant).connectionObserver();
                observer.connectionStarting().failed(new ConnectException("temporary outage"));
                assertThat(observer.isBackgroundConnectionAllowed()).isEqualTo(participant == unrelated);
            }
        }
    }

    @Test
    void ordinaryPoolReplenishesAfterFailedSetupWithoutAnotherSend() throws Exception {
        final State server = new State();
        server.connectFailure = new MessagingException("refused", new ConnectException());
        final CountDownLatch initialConnectionStarted = new CountDownLatch(1);
        final CountDownLatch failInitialConnection = new CountDownLatch(1);
        final CountDownLatch replacementStarted = new CountDownLatch(1);
        server.onConnect = () -> {
            if (server.connections.get() == 1) {
                initialConnectionStarted.countDown();
                await(failInitialConnection);
            } else {
                replacementStarted.countDown();
            }
        };
        server.onClose = () -> server.connectFailure = null;

        try (Mailer plain = updateMailer(builder(server), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withCoreSize(1).build())).buildMailer()) {
            // Release the failure only after the actual builder has finished configuring the recovery gate.
            try {
                await(initialConnectionStarted);
            } finally {
                failInitialConnection.countDown();
            }
            await(replacementStarted);
            assertThat(server.messages).isEmpty();

            // Only now send through the pool: foreground work must not be what triggered its replacement.
            plain.sync().sendMail(email());
            assertThat(server.connections).hasValue(2);
            assertThat(server.messages).hasSize(1);
        } finally {
            failInitialConnection.countDown();
        }
    }

    @Test
    void configuredFailoverDefersBackgroundRecoveryUntilADueOperationRecoversThePrimary() throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final CountDownLatch initialConnectionStarted = new CountDownLatch(1);
        final CountDownLatch failInitialConnection = new CountDownLatch(1);
        final CountDownLatch failedConnectionDisposed = new CountDownLatch(1);
        final CountDownLatch backgroundReplenished = new CountDownLatch(1);
        primary.onConnect = () -> {
            if (primary.connections.get() == 1) {
                initialConnectionStarted.countDown();
                await(failInitialConnection);
            } else if (primary.connections.get() == 3) {
                backgroundReplenished.countDown();
            }
        };
        primary.onClose = () -> {
            primary.connectFailure = null;
            failedConnectionDisposed.countDown();
        };
        final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofSeconds(30)).build();
        try (Mailer alternative = builder(secondary).buildMailer();
             Mailer initiating = updateMailer(builder(primary, runtime), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withCoreSize(2).withMaxSize(2).withExpireAfter(Duration.ofMillis(0)).build()))
                     // Count recovery allocations, not replacements caused by wall-clock idle expiry.

                     .withFailoverMailer(alternative, policy).buildMailer()) {
            try {
                await(initialConnectionStarted);
            } finally {
                failInitialConnection.countDown();
            }
            await(failedConnectionDisposed);
            final DestinationConnectionObserver observer = ((MailerImpl) initiating).connectionObserver();
            assertThat(observer.isBackgroundConnectionAllowed()).isFalse();
            initiating.sync().sendMail(email());
            assertThat(primary.connections).hasValue(1);
            assertThat(secondary.messages).hasSize(1);

            clock.set(Duration.ofSeconds(30).toNanos());
            initiating.sync().sendMail(email());
            assertThat(primary.messages).hasSize(1);
            assertThat(observer.isBackgroundConnectionAllowed()).isTrue();
            await(backgroundReplenished);
            assertThat(primary.connections).hasValue(3);
        } finally {
            failInitialConnection.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void additionalConnectionAttemptsDoNotSkipRecoveryBackoffSteps(final boolean usePooling) throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryConnectionAttempts(3)
                .withPrimaryRecheckInterval(Duration.ofSeconds(30)).withPrimaryRecheckBackoff(2, Duration.ofMinutes(2)).build();
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            try (Mailer alternative = builder(secondary).buildMailer();
                 Mailer initiating = builder(primary, runtime).withFailoverMailer(alternative, policy).buildMailer()) {
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(3);
                clock.set(Duration.ofSeconds(29).toNanos());
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(3);
                clock.set(Duration.ofSeconds(30).toNanos());
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(6);
                clock.set(Duration.ofSeconds(89).toNanos());
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(6);
                clock.set(Duration.ofSeconds(90).toNanos());
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(9);

                clock.set(Duration.ofSeconds(210).toNanos());
                primary.connectFailure = null;
                initiating.sync().sendMail(email());
                assertThat(primary.connections).hasValue(10);
                assertThat(primary.messages).hasSize(1);
                assertThat(secondary.messages).hasSize(5);
            }
        }
    }

    @Test
    void directSendsWithoutPoolingRetainReceiptIdentityAndCloseBothDestinations() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final AtomicInteger primaryClosed = new AtomicInteger();
        primary.onClose = primaryClosed::incrementAndGet;
        final State secondary = new State();
        final AtomicInteger secondaryClosed = new AtomicInteger();
        secondary.onClose = secondaryClosed::incrementAndGet;
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final ExecutorService direct = mock(ExecutorService.class);
        doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; }).when(direct).execute(any(Runnable.class));
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (Mailer b = builder(secondary).buildMailer();
                 Mailer a = updateMailer(builder(primary), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withExecutorService(direct).build())).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                         .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
                final var synchronous = a.sync().sendMail(email());
                final var asynchronous = a.async().sendMail(email()).getCompletion().get(5, TimeUnit.SECONDS);
                assertThat(outcomes).hasSize(2).allMatch(MailSendOutcome::isSuccessful);
                assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(synchronous);
                assertThat(outcomes.get(1).getSubmissionReceipt()).containsSame(asynchronous);
                assertThat(primary.connections).hasValue(1);
                assertThat(primaryClosed).hasValue(1);
                assertThat(secondary.connections).hasValue(2);
                assertThat(secondaryClosed).hasValue(2);
                assertThat(secondary.messages).hasSize(2);
            }
        }
    }

    @Test
    void cancellationDuringAdditionalAttemptDelayNeverVisitsTheFailoverDestination() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final CountDownLatch disposed = new CountDownLatch(1);
        primary.onClose = disposed::countDown;
        final State secondary = new State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final FailoverPolicy policy = FailoverPolicy.builder().withPrimaryConnectionAttempts(3)
                .withPrimaryConnectionRetryDelay(Duration.ofDays(1)).build();
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).withFailoverMailer(b, policy).buildMailer()) {
            final var send = a.async().sendMail(email());
            try {
                assertThat(disposed.await(5, TimeUnit.SECONDS)).isTrue();
            } finally {
                send.requestCancellation();
            }
            assertThatThrownBy(() -> send.getCompletion().get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(org.simplejavamail.api.mailer.MailSendCancelledException.class);
            assertThat(primary.connections).hasValue(1);
            assertThat(secondary.connections).hasValue(0);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getSubmissionReceipt()).isEmpty();
            assertThat(primary.messages).isEmpty();
        }
    }

    @Test
    void anEnvelopeLockCannotEscapeThroughAFailoverCustomMailer() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        final SimpleJavaMailConfig locked = ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load();
        final CustomMailer custom = new CustomMailer() {
            @Override public void testConnection(final OperationalConfig config, final Session session) { }
            @Override public void sendMessage(final OperationalConfig config, final Session session, final Email email, final MimeMessage message) {
                calls.incrementAndGet();
            }
        };
        try (Mailer destination = builder(new State()).withCustomMailer(custom).buildMailer()) {
            assertThatThrownBy(() -> builder(new State(), new FactoryMailerRuntime(locked), locked)
                    .withFailoverMailer(destination, FailoverPolicy.builder().build()).buildMailer())
                    .hasMessageContaining("simplejavamail.locked.defaults.bcc.address", "CustomMailer", "callback has not been invoked");
            assertThat(calls).hasValue(0);
            destination.sync().sendMail(email());
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void failedConstructionClosesOnlyItsOwnedNamedRouteAndExecutor() throws Exception {
        final SimpleJavaMailConfig config = ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.failover.mailer", "secondary",
                "simplejavamail.mailers.secondary.smtp.host", "secondary.example.test")).load();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(config);
        final SendingLimitsConfig shared = SendingLimitsConfig.builder().withRateLimitGroup("shared")
                .withMessageRateLimit(1, Duration.ofSeconds(1)).build();
        final IllegalStateException failure = new IllegalStateException("late primary pool initialization failure");
        try (Mailer established = new MailerRegularBuilderImpl(config, runtime).clearFailoverMailer().withTransportModeLoggingOnly(true)
                .withSendingLimitsConfig(shared).buildMailer()) {
            try (MockedConstruction<MailSendExecutor> executors = mockConstruction(MailSendExecutor.class, (executor, context) -> {
                final AtomicBoolean shutdown = new AtomicBoolean();
                when(executor.isShutdown()).thenAnswer(invocation -> shutdown.get());
                when(executor.awaitTermination(anyLong(), any())).thenAnswer(invocation -> shutdown.get());
                doAnswer(invocation -> { shutdown.set(true); return null; }).when(executor).shutdown();
            }); MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
                final BatchModule batch = mock(BatchModule.class);
                final AtomicInteger initializedChildren = new AtomicInteger();
                modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
                modules.when(ModuleLoader::batchModuleAvailable).thenReturn(true);
                doAnswer(invocation -> {
                    final Session session = invocation.getArgument(2);
                    return (BatchModule.PreparedRegistration) () -> {
                        if ("true".equals(session.getProperty("application.fail.primary"))) { throw failure; }
                        initializedChildren.incrementAndGet();
                    };
                }).when(batch).prepareRegistration(any(), any(), any(), any(), any(), any());
                when(batch.shutdownConnectionPools(any())).thenReturn(CompletableFuture.completedFuture(null));
                final MailerRegularBuilderImpl failing = new MailerRegularBuilderImpl(config, runtime);
                assertThatThrownBy(() -> failing.withSMTPServer("primary.example.test", 25).withSendingLimitsConfig(shared)
                        .withProperty("application.fail.primary", true).buildMailer()).isSameAs(failure);
                assertThat(initializedChildren).hasValue(1);
                assertThat(executors.constructed()).hasSize(2);
                for (MailSendExecutor owned : executors.constructed()) {
                    verify(owned).shutdown();
                    assertThat(owned.isShutdown()).isTrue();
                }
            }
            assertThat(established.getOperationalConfig().getExecutorService().isShutdown()).isFalse();
            established.sync().sendMail(email());
        }
    }

    @Test
    void establishedGroupConflictPrecedesOwnedNamedRouteAllocation() throws Exception {
        final SimpleJavaMailConfig config = ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.failover.mailer", "secondary",
                "simplejavamail.mailers.secondary.transport.mode.logging.only", "true")).load();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(config);
        final SendingLimitsConfig shared = SendingLimitsConfig.builder().withRateLimitGroup("shared")
                .withMessageRateLimit(1, Duration.ofSeconds(1)).build();
        try (Mailer established = new MailerRegularBuilderImpl(config, runtime).clearFailoverMailer()
                .withTransportModeLoggingOnly(true).withSendingLimitsConfig(shared).buildMailer()) {
            try (MockedConstruction<MailSendExecutor> executors = mockConstruction(MailSendExecutor.class)) {
                assertThatThrownBy(() -> new MailerRegularBuilderImpl(config, runtime).withTransportModeLoggingOnly(true)
                        .withSendingLimitsConfig(shared.toBuilder().withMessageRateLimit(2, Duration.ofSeconds(1)).build()).buildMailer())
                        .hasMessageContaining("sharing a rate-limit group");
                assertThat(executors.constructed()).isEmpty();
            }
            assertThat(established.getOperationalConfig().getExecutorService().isShutdown()).isFalse();
            established.sync().sendMail(email());
        }
    }

    @Test
    void closingASelectedParticipantWaitsForItsDelegatedSend() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final CountDownLatch submitting = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        secondary.onSend = () -> { submitting.countDown(); await(release); };
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            final var send = a.async().sendMail(email());
            try {
                assertThat(submitting.await(5, TimeUnit.SECONDS)).isTrue();
                final var shutdown = b.closeAsync();
                assertThat(shutdown.isDone()).isFalse();
                assertThat(send.getCompletion()).isNotDone();
                release.countDown();
                send.getCompletion().get(5, TimeUnit.SECONDS);
                shutdown.get(5, TimeUnit.SECONDS);
                assertThat(secondary.messages).hasSize(1);
            } finally {
                release.countDown();
            }
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void cancelledRecheckReleasesTheVisitWhileDisposalIsPending(final boolean cancel) throws Exception {
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var policy = FailoverPolicy.builder().build();
        final var primary = new State();
        final var fallback = new State();
        final var disposing = new CountDownLatch(1);
        final var finishDisposal = new CountDownLatch(1);
        final var closes = new AtomicInteger();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        primary.onClose = () -> {
            if (closes.incrementAndGet() == 1) {
                disposing.countDown();
                await(finishDisposal);
            }
        };
        // A second direct connection can proceed even while the first transport is closing.
        final var workers = connectionTestExecutor(false);
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            final var configured = updateMailer(builder(primary, runtime), fixture -> fixture.withAsyncExecutionConfig(
                    fixture.getAsyncExecutionConfig().toBuilder().withExecutorService(workers).build()));
            try (var next = builder(fallback).buildMailer();
                 var sender = configured.withFailoverMailer(next, policy).buildMailer()) {
                sender.connectionObserver().connectionStarting().failed(new ConnectException());
                clock.set(Duration.ofSeconds(30).toNanos());
                final var recheck = sender.async().sendMail(email());
                try {
                    await(disposing);
                    if (cancel) {
                        recheck.requestCancellation();
                    }
                    assertThat(recheck.getCompletion()).isNotDone();
                    final boolean due = sender.definition().recovery.eligibility(policy).isReady();
                    primary.connectFailure = null;
                    sender.sync().sendMail(email());
                    assertThat(primary.messages).as("second caller using the primary").hasSize(cancel ? 1 : 0);
                    assertThat(fallback.messages).hasSize(cancel ? 0 : 1);
                    assertThat(due).isEqualTo(cancel);
                    assertThat(recheck.getCompletion()).isNotDone();
                } finally {
                    finishDisposal.countDown();
                }
                if (cancel) {
                    assertThatThrownBy(() -> recheck.getCompletion().get(5, TimeUnit.SECONDS))
                            .hasCauseInstanceOf(org.simplejavamail.api.mailer.MailSendCancelledException.class);
                } else {
                    recheck.getCompletion().get(5, TimeUnit.SECONDS);
                }
                assertThat(sender.definition().recovery.eligibility(policy).isReady()).isEqualTo(cancel);
                assertThat(primary.messages).hasSize(cancel ? 1 : 0);
                assertThat(fallback.messages).hasSize(cancel ? 0 : 2);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void aDueRecheckDoesNotHoldOtherSendsAwayFromTheWorkingDestination() throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final CountDownLatch rechecking = new CountDownLatch(1);
        final CountDownLatch finishRecheck = new CountDownLatch(1);
        try (Mailer b = builder(secondary, runtime).buildMailer();
             Mailer a = updateMailer(builder(primary, runtime), fixture -> fixture.withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(3).build())).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            a.sync().sendMail(email());
            primary.connectFailure = null;
            primary.onConnect = () -> { rechecking.countDown(); await(finishRecheck); };
            clock.set(Duration.ofSeconds(31).toNanos());
            final var recheck = a.async().sendMail(email());
            try {
                assertThat(rechecking.await(5, TimeUnit.SECONDS)).isTrue();
                a.async().sendMail(email()).getCompletion().get(5, TimeUnit.SECONDS);
                assertThat(secondary.messages).hasSize(2);
                assertThat(primary.connections).hasValue(2);
                assertThat(recheck.getCompletion()).isNotDone();
                recheck.requestCancellation();
            } finally {
                finishRecheck.countDown();
            }
            assertThatThrownBy(() -> recheck.getCompletion().join()).hasCauseInstanceOf(org.simplejavamail.api.mailer.MailSendCancelledException.class);
            assertThat(primary.messages).isEmpty();
            a.sync().sendMail(email());
            assertThat(primary.messages).hasSize(1);
        } finally {
            finishRecheck.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"sync", "async", "batch", "callback"})
    void everyProviderInvocationProtectsTheEntireRouteUntilItReturns(final String path) throws Exception {
        final var provider = new RetryProviderTransport.State();
        final var first = new State();
        final var middle = new State();
        first.connectFailure = new MessagingException("refused", new ConnectException());
        middle.connectFailure = new MessagingException("refused", new ConnectException());
        final var policy = FailoverPolicy.builder().build();
        final var retry = MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(1)).build();
        try (var destination = (MailerImpl) mail.mailerBuilder(RetryProviderTransport.session(provider))
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                     .withMailSendRetryPolicy(retry).buildMailer();
             var via = builder(middle).withFailoverMailer(destination, policy).buildMailer();
             var sender = builder(first).withFailoverMailer(via, policy).buildMailer()) {
            final var owners = List.of(sender, via, destination);
            final var observed = new CopyOnWriteArrayList<Integer>();
            // Exercise both the first attempt and the actual retry. A missing guard would let close wait on itself.
            provider.duringAdapterSelection = () -> {
                assertThat(owners).allMatch(owner -> owner.operations().isCurrentOperation());
                observed.add(provider.invocations.get());
            };
            switch (path) {
                case "sync": sender.sync().sendMail(email()); break;
                case "async": sender.async().sendMail(email()).getCompletion().get(8, TimeUnit.SECONDS); break;
                case "batch": sender.sync().sendMailsInSimpleBatch(List.of(email())); break;
                case "callback": sender.withOpenConnection(open -> open.sendMail(email())); break;
                default: throw new AssertionError(path);
            }
            assertThat(observed).contains(0, 1);
            assertThat(provider.invocations).hasValue(2);
            assertThat(owners).noneMatch(owner -> owner.operations().isCurrentOperation());
        }
    }

    @Test
    void aLazySourceCannotWaitForItsOwnRetainedFailoverMailerToClose() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            final AtomicInteger reads = new AtomicInteger();
            final Iterable<Email> source = () -> new java.util.Iterator<>() {
                @Override public boolean hasNext() {
                    if (reads.get() > 0) {
                        assertThatThrownBy(b::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
                    }
                    return reads.get() < 2;
                }

                @Override public Email next() {
                    assertThatThrownBy(b::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
                    reads.incrementAndGet();
                    return email();
                }
            };
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(4),
                    () -> a.sync().sendMailsInSimpleBatch(source));
            assertThat(reads).hasValue(2);
            assertThat(secondary.messages).hasSize(2);
        }
    }

    @Test
    void aBatchObserverCannotWaitForItsOwnRetainedFailoverMailerToClose() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        final AtomicInteger observations = new AtomicInteger();
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> {
                 assertThatThrownBy(b::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
                 observations.incrementAndGet();
             }).build()).buildMailer()) {
            a.sync().sendMailsInSimpleBatch(List.of(email(), email()));
            assertThat(observations).hasValue(2);
            assertThat(secondary.messages).hasSize(2);
        }
    }

    @Test
    void ordinaryPoolCapacityTimeoutIsNotAFailoverIncident() throws Exception {
        final State primary = new State();
        final State secondary = new State();
        final CountDownLatch sending = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        primary.onSend = () -> { sending.countDown(); await(release); };
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = updateMailer(builder(primary), fixture -> fixture.withConnectionPoolConfig(fixture.getConnectionPoolConfig().toBuilder().withClaimTimeout(Duration.ofMillis(50)).build()).withAsyncExecutionConfig(fixture.getAsyncExecutionConfig().toBuilder().withThreadPoolSize(2).build()))
                     .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            final var occupied = a.async().sendMail(email());
            try {
                assertThat(sending.await(5, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> a.async().sendMail(email()).getCompletion().get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(org.simplejavamail.batch.BatchTransportException.class).hasRootCauseInstanceOf(IllegalStateException.class)
                        .rootCause().hasMessageContaining("Timed out waiting for an available SMTP transport");
                assertThat(secondary.connections).hasValue(0);
            } finally {
                release.countDown();
            }
            occupied.getCompletion().get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void incompleteDisposalStopsRoutingAndRetainsTheSuppressedFailure(final boolean usePooling) throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        primary.closeFailure = new MessagingException("could not close");
        final State secondary = new State();
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            try (Mailer b = builder(secondary).buildMailer();
                 Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
                assertThatThrownBy(() -> a.sync().sendMail(email())).isInstanceOf(MailerException.class)
                        .hasMessageContaining("cleaning it up also failed").satisfies(failure ->
                                assertThat((usePooling ? failure.getCause().getCause() : failure.getCause()).getSuppressed())
                                        .containsExactly(primary.closeFailure));
                // The next send sees the settled incident, including the failed disposal.
                assertThatThrownBy(() -> a.sync().sendMail(email())).isInstanceOf(MailerException.class)
                        .hasMessageContaining("earlier connection attempt").hasMessageContaining("cleanup")
                        .hasMessageNotContaining("authentication/certificate");
                assertThat(primary.connections).hasValue(1);
                assertThat(secondary.connections).hasValue(0);
            }
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @Test
    void refusalUsesSelectedTemplatesAndSubsequentSendsSkipFailedPrimary() throws Exception {
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException("refused"));
        final State secondary = new State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer b = builder(secondary).withEmailOverrides(template("b")).buildMailer();
             Mailer a = builder(primary).withEmailOverrides(template("a")).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                     .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            a.sync().sendMail(email());
            a.async().sendMail(email()).getCompletion().join();
            assertThat(primary.connections).hasValue(1);
            assertThat(primary.messages).isEmpty();
            assertThat(secondary.messages).hasSize(2);
            for (Message message : secondary.messages) {
                assertThat(message.getHeader("X-Relay")).containsExactly("b");
                assertThat(message.getFrom()).extracting(Object::toString).containsExactly("b@example.org");
                assertThat(message.getAllRecipients()).extracting(Object::toString)
                        .containsExactly("customer@example.org", "b-maintainer@example.org");
            }
            assertThat(outcomes).hasSize(2).allMatch(MailSendOutcome::isSuccessful);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getConnectionHistory()).hasSize(2);
            assertThat(outcomes.get(1).getDiagnostics().orElseThrow().getConnectionHistory().get(0).isConnectionAttempted()).isFalse();
        }
    }

    @Test
    void noReplayAfterProviderInvocationEvenWhenItReportsFailure() throws Exception {
        final State primary = new State();
        primary.sendFailure = new MessagingException("final reply lost");
        final State secondary = new State();
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            assertThatThrownBy(() -> a.sync().sendMail(email())).isInstanceOf(MailSubmissionException.class);
            assertThat(primary.messages).hasSize(1);
            assertThat(secondary.connections).hasValue(0);
            assertThat(secondary.messages).isEmpty();
        }
    }

    @Test
    void selectedMaintainerBccSupplementsMandatoryArchiveWithoutPrimaryTemplateContamination() throws Exception {
        final SimpleJavaMailConfig locked = ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load();
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        try (Mailer b = builder(secondary).withEmailDefaults(template("b")).buildMailer();
             Mailer a = builder(primary, new FactoryMailerRuntime(locked), locked).withEmailDefaults(template("a"))
                     .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            a.sync().sendMail(email());
            assertThat(secondary.messages).hasSize(1);
            // A locked archive copy belongs to the SMTP envelope and must stay out of the signed message.
            assertThat(secondary.envelopes.get(0)).extracting(Object::toString)
                    .containsExactlyInAnyOrder("customer@example.org", "b-maintainer@example.org", "archive@example.org");
            assertThat(secondary.messages.get(0).getAllRecipients()).extracting(Object::toString)
                    .containsExactlyInAnyOrder("customer@example.org", "b-maintainer@example.org");
            assertThat(secondary.messages.get(0).getHeader("X-Relay")).containsExactly("b");
        }
    }

    @Test
    void failedDestinationsDoNotReadAttachmentsOrAddSerializationWork() throws Exception {
        final AtomicInteger reads = new AtomicInteger();
        final DataSource attachment = new DataSource() {
            @Override public InputStream getInputStream() { reads.incrementAndGet(); return new ByteArrayInputStream(new byte[4096]); }
            @Override public OutputStream getOutputStream() { throw new UnsupportedOperationException(); }
            @Override public String getContentType() { return "application/octet-stream"; }
            @Override public String getName() { return "fixture.bin"; }
        };
        final Email original = mail.emailBuilder().copying(email()).withAttachment("fixture.bin", attachment).buildEmail();
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        secondary.serialize = true;
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            b.sync().sendMail(original);
            final int baseline = reads.getAndSet(0);
            assertThat(baseline).isPositive();
            a.sync().sendMail(original);
            assertThat(reads).hasValue(baseline);
            assertThat(primary.messages).isEmpty();
            assertThat(secondary.messages).hasSize(2);
        }
    }

    @Test
    void authenticationRequiresItsOwnOptIn() throws Exception {
        final State primary = new State();
        primary.connectFailure = new AuthenticationFailedException("rejected");
        final State secondary = new State();
        try (Mailer b = builder(secondary).buildMailer();
             Mailer strict = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer();
             Mailer permitted = builder(primary).withFailoverMailer(b,
                     FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
            assertThatThrownBy(() -> strict.sync().sendMail(email())).isInstanceOf(ConnectionSetupFailure.class);
            assertThat(secondary.messages).isEmpty();
            permitted.sync().sendMail(email());
            assertThat(secondary.messages).hasSize(1);
        }
    }

    @Test
    void namedDefinitionIsIndependentAndLockedRelationshipCannotBeCleared() throws Exception {
        final Properties properties = new Properties();
        properties.setProperty("simplejavamail.smtp.host", "primary.example.org");
        properties.setProperty("simplejavamail.locked.failover.mailer", "secondary");
        properties.setProperty("simplejavamail.mailers.secondary.smtp.host", "secondary.example.org");
        properties.setProperty("simplejavamail.mailers.secondary.defaults.from.address", "secondary@example.org");
        final SimpleJavaMail configured = SimpleJavaMail.withConfig(ConfigLoader.builder().withProperties(properties).load());
        assertThatThrownBy(() -> configured.mailerBuilder().clearFailoverMailer().buildMailer())
                .hasMessageContaining("simplejavamail.locked.failover.mailer");
        try (MailerImpl primary = (MailerImpl) configured.mailerBuilder().withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            assertThat(primary.failoverMailer().getServerConfig().getHost()).isEqualTo("secondary.example.org");
            assertThat(primary.failoverMailer().getOperationalConfig().getFailoverPolicy()).isNull();
            assertThat(primary.getOperationalConfig().getFailoverPolicy()).isEqualTo(FailoverPolicy.builder().build());
        }
    }

    @Test
    void namedCyclesAndIncompletePoliciesFailBeforeConstruction() {
        final Properties values = new Properties();
        values.setProperty("simplejavamail.failover.primary.connectionattempts", "2");
        assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoader.builder().withProperties(values).load()).mailerBuilder())
                .hasMessageContaining("simplejavamail.failover.mailer");
        values.setProperty("simplejavamail.failover.mailer", "a");
        values.setProperty("simplejavamail.mailers.a.failover.mailer", "b");
        values.setProperty("simplejavamail.mailers.b.failover.mailer", "a");
        assertThatThrownBy(() -> SimpleJavaMail.withConfig(ConfigLoader.builder().withProperties(values).load()).mailerBuilder().buildMailer())
                .hasMessageContaining("cycle");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void primaryRecoveryStillOwnsTheRetainedConnectionWhileChoosingTheNextRoute(final boolean pooled) {
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(6), () -> {
            try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
                modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
                verifyRetainedOwnerDuringRecheck(pooled);
            }
        });
    }

    private void verifyRetainedOwnerDuringRecheck(final boolean pooled) throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        try (Mailer b = builder(secondary, runtime).buildMailer();
             Mailer a = builder(primary, runtime).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            secondary.onSend = () -> {
                primary.connectFailure = null;
                primary.onConnect = () -> {
                    // The pool-wide refusal alone cannot prove that the retained participant is still active.
                    assertThat(((MailerImpl) b).operations().isCurrentOperation()).isTrue();
                    assertThatThrownBy(b::close).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining(pooled ? "connection pool callback" : "own shutdown");
                };
                clock.set(Duration.ofMinutes(1).toNanos());
            };
            a.sync().sendMailsInSimpleBatch(List.of(email(), email()));
            assertThat(secondary.messages).hasSize(1);
            assertThat(primary.messages).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"0,false", "1,false", "2,false", "0,true", "1,true", "2,true"})
    void eachAdmittedParticipantDrainsTheRestOfTheRetainedBatch(final int closingIndex, final boolean pooled) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            verifyParticipantDrain(closingIndex, pooled);
        }
    }

    private void verifyParticipantDrain(final int closingIndex, final boolean pooled) throws Exception {
        final State first = new State();
        final State middle = new State();
        final State last = new State();
        first.connectFailure = new MessagingException("first unavailable", new ConnectException());
        middle.connectFailure = new MessagingException("second unavailable", new ConnectException());
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var policy = FailoverPolicy.builder().build();
        try (Mailer c = builder(last, runtime).buildMailer();
             Mailer b = builder(middle, runtime).withFailoverMailer(c, policy).buildMailer();
             Mailer a = builder(first, runtime).withFailoverMailer(b, policy).buildMailer()) {
            final Mailer retiring = List.of(a, b, c).get(closingIndex);
            final var closing = new AtomicReference<CompletableFuture<Void>>();
            last.onSend = () -> {
                if (last.messages.size() == 1) {
                    closing.set(retiring.closeAsync());
                }
                assertThat(closing.get()).isNotDone();
            };
            final List<Email> batch = List.of(email(), email());
            if (pooled) {
                a.async().sendMailsInSimpleBatch(batch).getCompletion().get(6, TimeUnit.SECONDS);
            } else {
                // The optional-module override belongs to the test thread.
                a.sync().sendMailsInSimpleBatch(batch);
            }
            closing.get().get(5, TimeUnit.SECONDS);
            assertThat(last.messages).hasSize(2);
            assertThat(last.connections).hasValue(1);
            assertThat(middle.connections).hasValue(1);
            assertThat(first.connections).hasValue(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainedBatchRechecksBothRoomAndPermissionAcrossTheOriginalCluster(final boolean blockedPeer) throws Exception {
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var first = new State();
        final var peer = new State();
        final var fallback = new State();
        first.connectFailure = new MessagingException("first unavailable", new ConnectException());
        peer.connectFailure = new MessagingException("peer unavailable", new ConnectException());
        final var pool = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1)
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).withClaimTimeout(Duration.ZERO).build();
        final var busy = new AtomicReference<LifecycleDelegatingTransport>();
        try (Mailer c = builder(fallback, runtime).buildMailer();
             Mailer a = builder(first, runtime).withConnectionPoolConfig(pool).withFailoverMailer(c, FailoverPolicy.builder().build()).buildMailer();
             Mailer b = builder(peer, runtime).withConnectionPoolConfig(pool).buildMailer()) {
            fallback.onSend = () -> {
                first.connectFailure = null;
                peer.connectFailure = null;
                clock.addAndGet(Duration.ofMinutes(1).toNanos());
                if (blockedPeer) {
                    ((MailerImpl) b).connectionObserver().connectionStarting().failed(new AuthenticationFailedException("rejected"));
                } else {
                    busy.set(ModuleLoader.loadBatchModule().acquireTransport(pool.getClusterKey(), a.getSession(), true, null));
                }
            };
            final List<Email> batch = List.of(email(), email());
            try {
                if (blockedPeer) {
                    assertThatThrownBy(() -> a.sync().sendMailsInSimpleBatch(batch)).hasRootCauseInstanceOf(AuthenticationFailedException.class);
                    assertThat(peer.messages).isEmpty();
                } else {
                    a.sync().sendMailsInSimpleBatch(batch);
                    assertThat(peer.messages).hasSize(1);
                }
                assertThat(first.messages).isEmpty();
                assertThat(fallback.messages).hasSize(1);
            } finally {
                if (busy.get() != null) {
                    busy.get().signalTransportUsed();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainedBatchKeepsItsOriginalMembersAfterChangingFallback(final boolean joinsLate) throws Exception {
        checkPeerAfterHandoff(joinsLate, PeerChange.RECOVERED);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyAnOriginalPeersRefusalCanStopTheRetainedBatch(final boolean joinsLate) throws Exception {
        checkPeerAfterHandoff(joinsLate, PeerChange.REFUSED);
    }

    private enum PeerChange { RECOVERED, REFUSED }

    private void checkPeerAfterHandoff(final boolean joinsLate, final PeerChange change) throws Exception {
        final var clock = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofSeconds(1)).build();
        final var cluster = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1)
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN).build();
        final var first = new State();
        final var middle = new State();
        final var last = new State();
        final var peer = new State();
        first.connectFailure = new MessagingException("A unavailable", new ConnectException());
        middle.connectFailure = new MessagingException("B unavailable", new ConnectException());
        peer.connectFailure = new MessagingException("peer unavailable", new ConnectException());
        final var joining = builder(peer, runtime).withConnectionPoolConfig(cluster);
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (var c = builder(last, runtime).buildMailer();
             var b = builder(middle, runtime).withFailoverMailer(c, policy).buildMailer();
             var a = builder(first, runtime).withConnectionPoolConfig(cluster).withFailoverMailer(b, policy)
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
            final var source = new java.util.Iterator<Email>() {
                private Mailer registration = joinsLate ? null : joining.buildMailer();
                private int reads;

                @Override public boolean hasNext() {
                    if (reads == 1) {
                        middle.connectFailure = null;
                        clock.set(Duration.ofMinutes(1).toNanos());
                    } else if (reads == 2) {
                        assertThat(last.messages).hasSize(1);
                        assertThat(middle.messages).hasSize(1);
                        if (registration == null) {
                            registration = joining.buildMailer();
                        }
                        if (change == PeerChange.REFUSED) {
                            ((MailerImpl) registration).connectionObserver().connectionStarting()
                                    .failed(new AuthenticationFailedException("peer rejected authentication"));
                        } else {
                            peer.connectFailure = null;
                            clock.set(Duration.ofMinutes(3).toNanos());
                        }
                    }
                    return reads < 3;
                }

                @Override public Email next() {
                    return invoice(++reads);
                }
            };
            try {
                if (change == PeerChange.REFUSED && !joinsLate) {
                    assertThatThrownBy(() -> a.sync().sendMailsInSimpleBatch(() -> source))
                            .hasRootCauseInstanceOf(AuthenticationFailedException.class);
                    assertThat(source.reads).isEqualTo(2);
                } else {
                    a.sync().sendMailsInSimpleBatch(() -> source);
                    assertThat(source.reads).isEqualTo(3);
                }
                assertThat(outcomes).hasSize(source.reads).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);

                // A fresh send sees the peer regardless of when it joined the original batch.
                if (change == PeerChange.REFUSED) {
                    assertThatThrownBy(() -> a.sync().sendMail(invoice(4))).hasRootCauseInstanceOf(AuthenticationFailedException.class);
                    assertThat(peer.messages).isEmpty();
                } else {
                    a.sync().sendMail(invoice(4));
                    assertThat(peer.messages).extracting(Message::getSubject).containsExactlyElementsOf(
                            joinsLate ? List.of("invoice 4") : List.of("invoice 3", "invoice 4"));
                    assertThat(outcomes).hasSize(4).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);
                }
                assertThat(first.messages).isEmpty();
                assertThat(last.messages).extracting(Message::getSubject).containsExactly("invoice 1");
                assertThat(middle.messages).extracting(Message::getSubject).containsExactlyElementsOf(
                        joinsLate ? List.of("invoice 2", "invoice 3") : List.of("invoice 2"));
            } finally {
                if (source.registration != null) {
                    source.registration.close();
                }
            }
        }
    }

    private Email invoice(final int number) {
        return mail.emailBuilder().copying(email()).fixingMessageId("<invoice-" + number + "@example.test>")
                .withSubject("invoice " + number).buildEmail();
    }

    @Test
    void reusingAPeersSessionCannotBringItsReplacementIntoAnExistingBatch() throws Exception {
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), () -> 0);
        final var first = new State();
        final var retired = new State();
        final var fallback = new State();
        first.connectFailure = new MessagingException("first unavailable", new ConnectException());
        retired.connectFailure = new MessagingException("peer unavailable", new ConnectException());
        final var pool = ConnectionPoolConfig.builder().withClusterKey(UUID.randomUUID()).withCoreSize(0).withMaxSize(1).build();
        final var replacement = new AtomicReference<Mailer>();
        try (Mailer c = builder(fallback, runtime).buildMailer();
             Mailer a = builder(first, runtime).withConnectionPoolConfig(pool).withFailoverMailer(c, FailoverPolicy.builder().build()).buildMailer();
             Mailer b = builder(retired, runtime).withConnectionPoolConfig(pool).buildMailer()) {
            fallback.onSend = () -> {
                if (fallback.messages.size() == 1) {
                    b.closeAsync().join();
                    retired.connectFailure = null;
                    replacement.set(mail.mailerBuilder(b.getSession()).withConnectionPoolConfig(pool).buildMailer());
                }
            };
            try {
                a.sync().sendMailsInSimpleBatch(List.of(email(), email()));
                assertThat(fallback.messages).hasSize(2);
                assertThat(retired.messages).isEmpty();
                a.sync().sendMail(email());
                assertThat(retired.messages).hasSize(1);
            } finally {
                if (replacement.get() != null) {
                    replacement.get().close();
                }
            }
        }
    }

    @Test
    void lazyBatchReturnsToRecoveredPrimaryOnlyBetweenEmails() throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        secondary.onSend = () -> { primary.connectFailure = null; clock.set(Duration.ofSeconds(31).toNanos()); };
        final AtomicInteger iterators = new AtomicInteger();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        try (Mailer b = builder(secondary, runtime).withEmailOverrides(template("b")).buildMailer();
             Mailer a = builder(primary, runtime).withEmailOverrides(template("a")).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                     .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            a.async().sendMailsInSimpleBatch(() -> {
                iterators.incrementAndGet();
                return List.of(email(), email(), email(), email()).iterator();
            }).getCompletion().join();
            assertThat(iterators).hasValue(1);
            assertThat(primary.connections).hasValue(2);
            assertThat(secondary.messages).hasSize(1);
            assertThat(primary.messages).hasSize(3);
            assertThat(outcomes).hasSize(4).allMatch(MailSendOutcome::isSuccessful);
            assertThat(outcomes).allSatisfy(outcome -> {
                assertThat(outcome.getDiagnostics().orElseThrow().getConnectionHistory()).isEmpty();
                assertThat(outcome.getDiagnostics().orElseThrow().getConnectionAcquisition().getElapsed()).isNull();
            });
        }
    }

    @Test
    void openConnectionStaysPinnedAndInvokesCallbackOnceDespiteRecovery() throws Exception {
        final AtomicLong clock = new AtomicLong();
        final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final State primary = new State();
        primary.connectFailure = new MessagingException("refused", new ConnectException());
        final State secondary = new State();
        secondary.onSend = () -> { primary.connectFailure = null; clock.set(Duration.ofSeconds(31).toNanos()); };
        final AtomicInteger callbacks = new AtomicInteger();
        try (Mailer b = builder(secondary, runtime).buildMailer();
             Mailer a = builder(primary, runtime).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
            a.withOpenConnection(sender -> {
                callbacks.incrementAndGet();
                sender.sendMail(email());
                sender.sendMail(email());
                assertThatThrownBy(b::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
            });
            assertThat(callbacks).hasValue(1);
            assertThat(primary.connections).hasValue(1);
            assertThat(secondary.messages).hasSize(2);
            a.sync().sendMail(email());
            assertThat(primary.messages).hasSize(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,false", "false,true", "true,true"})
    void handledOpenConnectionSendFailureDoesNotHideCleanupFailure(final boolean usePooling, final boolean sendAgain) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            final State primary = new State();
            primary.connectFailure = new MessagingException("refused", new ConnectException());
            final State secondary = new State();
            secondary.sendFailure = new MessagingException("submission rejected");
            secondary.closeFailure = new MessagingException("shared close failed");
            final AtomicInteger closes = new AtomicInteger();
            secondary.onClose = closes::incrementAndGet;
            final AtomicReference<Throwable> handled = new AtomicReference<>();
            final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
            try (Mailer b = builder(secondary).buildMailer();
                 Mailer a = builder(primary).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                         .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
                final Throwable scopeFailure = catchThrowable(() -> a.withOpenConnection(sender -> {
                    handled.set(catchThrowable(() -> sender.sendMail(email())));
                    assertThat(handled.get()).isInstanceOf(MailSubmissionException.class);
                    if (sendAgain) {
                        secondary.sendFailure = null;
                        sender.sendMail(email());
                    }
                }));
                assertThat(scopeFailure).hasRootCause(secondary.closeFailure);
                assertThat(handled.get()).hasNoSuppressedExceptions();
                assertThat(outcomes).hasSize(sendAgain ? 2 : 1);
                assertThat(outcomes.get(0).getFailure()).containsSame(handled.get());
                if (sendAgain) {
                    assertThat(outcomes.get(1).isSuccessful()).isTrue();
                }
                assertThat(closes).hasValue(1);
                assertThat(primary.messages).isEmpty();
                assertThat(secondary.messages).hasSize(sendAgain ? 2 : 1);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void callbackFailureAfterHandledSendKeepsCleanupSuppressedOnTheEscapingException(final boolean usePooling) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            final State primary = new State();
            primary.connectFailure = new MessagingException("refused", new ConnectException());
            final State secondary = new State();
            secondary.sendFailure = new MessagingException("submission rejected");
            secondary.closeFailure = new MessagingException("shared close failed");
            final AtomicReference<Throwable> handled = new AtomicReference<>();
            final IOException callbackFailure = new IOException("application callback failed");
            try (Mailer b = builder(secondary).buildMailer();
                 Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
                final Throwable scopeFailure = catchThrowable(() -> a.withOpenConnection(sender -> {
                    handled.set(catchThrowable(() -> sender.sendMail(email())));
                    throw callbackFailure;
                }));
                assertThat(scopeFailure).isSameAs(callbackFailure);
                assertThat(scopeFailure.getSuppressed()).singleElement()
                        .satisfies(cleanup -> assertThat(cleanup).hasRootCause(secondary.closeFailure));
                assertThat(handled.get()).isInstanceOf(MailSubmissionException.class).hasNoSuppressedExceptions();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void escapingOpenConnectionSendFailureKeepsItsIdentityAndSuppressedCleanup(final boolean usePooling) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            final State primary = new State();
            primary.connectFailure = new MessagingException("refused", new ConnectException());
            final State secondary = new State();
            secondary.sendFailure = new MessagingException("submission rejected");
            secondary.closeFailure = new MessagingException("shared close failed");
            final AtomicReference<RuntimeException> escaping = new AtomicReference<>();
            final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
            try (Mailer b = builder(secondary).buildMailer();
                 Mailer a = builder(primary).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                         .withFailoverMailer(b, FailoverPolicy.builder().build()).buildMailer()) {
                final Throwable scopeFailure = catchThrowable(() -> a.withOpenConnection(sender -> {
                    try {
                        sender.sendMail(email());
                    } catch (RuntimeException failure) {
                        escaping.set(failure);
                        throw failure;
                    }
                }));
                assertThat(scopeFailure).isSameAs(escaping.get()).isInstanceOf(MailSubmissionException.class);
                assertThat(scopeFailure.getSuppressed()).singleElement()
                        .satisfies(cleanup -> assertThat(cleanup).hasRootCause(secondary.closeFailure));
                assertThat(outcomes).hasSize(1);
                assertThat(outcomes.get(0).getFailure()).containsSame(scopeFailure);
                assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(((MailSubmissionException) scopeFailure).getSubmissionReceipt().orElseThrow());
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void openConnectionRejectsForeignAndEscapedSenderCallsBeforeAnySendWork(final boolean useFailover, final boolean usePooling) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            final State primary = new State();
            if (useFailover) {
                primary.connectFailure = new MessagingException("refused", new ConnectException());
            }
            final State secondary = new State();
            final State selected = useFailover ? secondary : primary;
            final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
            final AtomicReference<MailSender> escaped = new AtomicReference<>();
            final AtomicInteger closes = new AtomicInteger();
            selected.onClose = () -> {
                closes.incrementAndGet();
                if (!usePooling) {
                    // The sender must already be unusable when same-thread direct cleanup begins.
                    assertThatThrownBy(() -> escaped.get().sendMail(null)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("callback has ended");
                }
            };
            final ExecutorService worker = Executors.newSingleThreadExecutor();
            try (Mailer b = builder(secondary).buildMailer()) {
                final MailerFromSessionBuilderImpl initiating = builder(primary).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
                if (useFailover) {
                    initiating.withFailoverMailer(b, FailoverPolicy.builder().build());
                }
                try (Mailer a = initiating.buildMailer()) {
                    a.withOpenConnection(sender -> {
                        escaped.set(sender);
                        worker.submit(() -> {
                            assertThatThrownBy(() -> sender.sendMail(null)).isInstanceOf(IllegalStateException.class)
                                    .hasMessageContaining("thread running its callback");
                            assertThatThrownBy(() -> sender.sendMail(null)).isInstanceOf(IllegalStateException.class)
                                    .hasMessageContaining("thread running its callback");
                        }).get(5, TimeUnit.SECONDS);
                        assertThat(outcomes).isEmpty();
                        assertThat(selected.messages).isEmpty();
                        final var receipt = sender.sendMail(email());
                        assertThat(outcomes).hasSize(1);
                        assertThat(outcomes.get(0).getSubmissionReceipt()).containsSame(receipt);
                    });
                    // A healthy pooled lease is returned for reuse, not physically closed at scope exit.
                    assertThat(closes).hasValue(usePooling ? 0 : 1);
                    assertThatThrownBy(() -> escaped.get().sendMail(null)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("callback has ended");
                    assertThatThrownBy(() -> escaped.get().sendMail(null)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("callback has ended");
                    assertThat(outcomes).hasSize(1);
                    assertThat(selected.messages).hasSize(1);
                }
            } finally {
                worker.shutdownNow();
                assertThat(worker.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void throwingOpenConnectionCallbackEndsSenderScopeAndPreservesItsException(final boolean useFailover, final boolean usePooling) throws Exception {
        try (MockedStatic<ModuleLoader> modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(usePooling);
            final State primary = new State();
            if (useFailover) {
                primary.connectFailure = new MessagingException("refused", new ConnectException());
            }
            final State secondary = new State();
            final AtomicReference<MailSender> escaped = new AtomicReference<>();
            final AtomicInteger closes = new AtomicInteger();
            (useFailover ? secondary : primary).onClose = () -> {
                closes.incrementAndGet();
                if (!usePooling) {
                    assertThatThrownBy(() -> escaped.get().sendMail(null)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("callback has ended");
                }
            };
            final IOException original = new IOException("application callback failed");
            try (Mailer b = builder(secondary).buildMailer()) {
                final MailerFromSessionBuilderImpl initiating = builder(primary);
                if (useFailover) {
                    initiating.withFailoverMailer(b, FailoverPolicy.builder().build());
                }
                try (Mailer a = initiating.buildMailer()) {
                    assertThatThrownBy(() -> a.withOpenConnection(sender -> {
                        escaped.set(sender);
                        throw original;
                    })).isSameAs(original);
                    assertThatThrownBy(() -> escaped.get().sendMail(null)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("callback has ended");
                    assertThat(closes).hasValue(usePooling ? 0 : 1);
                    assertThat(primary.messages).isEmpty();
                    assertThat(secondary.messages).isEmpty();
                }
            }
        }
    }

    @Test
    void nestedRelationshipsKeepOneObserverAndClosingInitiatorLeavesBorrowedMailersUsable() throws Exception {
        final State first = new State();
        final State second = new State();
        first.connectFailure = new MessagingException("refused", new ConnectException());
        second.connectFailure = new MessagingException("refused", new ConnectException());
        final State third = new State();
        final List<MailSendOutcome> outcomes = new CopyOnWriteArrayList<>();
        final AtomicInteger delegatedObservers = new AtomicInteger();
        try (Mailer c = builder(third).withSendHandlers(MailSendHandlers.builder().withResultObserver(ignored -> delegatedObservers.incrementAndGet()).build()).buildMailer();
             Mailer b = builder(second).withFailoverMailer(c, FailoverPolicy.builder().build()).buildMailer()) {
            try (Mailer a = builder(first).withFailoverMailer(b, FailoverPolicy.builder().build()).withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build()).buildMailer()) {
                a.sync().sendMail(email());
            }
            c.sync().sendMail(email());
            assertThat(third.messages).hasSize(2);
            assertThat(outcomes).hasSize(1);
            assertThat(outcomes.get(0).getDiagnostics().orElseThrow().getConnectionHistory()).hasSize(3);
            assertThat(delegatedObservers).hasValue(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void combinedSetupEvidenceRequiresBothPermissionsOnTheFirstAndCachedSend(final boolean pooled,
            final boolean allowAuthentication) throws Exception {
        final var primary = new State();
        final var alternative = new State();
        final var rejected = new AuthenticationFailedException("rejected credentials");
        final var combined = new MessagingException("combined setup evidence", rejected);
        assertThat(combined.setNextException(new MessagingException("untrusted", new CertificateException()))).isTrue();
        primary.connectFailure = combined;
        final var policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(allowAuthentication)
                .withFailoverOnCertificateVerificationFailure(true).build();
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            try (var next = builder(alternative).buildMailer();
                 var sender = builder(primary).withFailoverMailer(next, policy).buildMailer()) {
                for (int send = 0; send < 2; send++) {
                    if (allowAuthentication) {
                        sender.sync().sendMail(email());
                    } else {
                        assertThatThrownBy(() -> sender.sync().sendMail(email())).isInstanceOf(MailException.class)
                                .hasRootCauseInstanceOf(CertificateException.class);
                        assertThat(alternative.connections).hasValue(0);
                    }
                }
                assertThat(primary.connections).hasValue(1);
                assertThat(alternative.messages).hasSize(allowAuthentication ? 2 : 0);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false,true", "false,true,true", "true,false,true", "true,true,true",
            "false,true,false", "true,true,false"})
    void cleanupCannotEraseAnInterruptionDuringSetup(final boolean pooled, final boolean failed,
            final boolean interrupted) throws Exception {
        final var primary = new State();
        final var alternative = new State();
        primary.onConnect = () -> {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        };
        primary.onClose = Thread::interrupted;
        if (failed) {
            primary.connectFailure = new MessagingException("offline", new ConnectException());
        }
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            try (var next = builder(alternative).buildMailer();
                 var sender = builder(primary).withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
                final var failure = catchThrowable(() -> sender.sync().sendMail(email()));
                final boolean restored = Thread.interrupted();
                assertThat(primary.connections).hasValue(1);
                assertThat(primary.messages).isEmpty();
                if (interrupted) {
                    assertThat(alternative.connections).hasValue(0);
                    assertThat(failure).isInstanceOf(MailException.class);
                    assertThat(restored).isTrue();
                    assertThat(sender.definition().recovery.allowsBackgroundConnections()).isTrue();
                } else {
                    assertThat(alternative.messages).hasSize(1);
                    assertThat(failure).isNull();
                    assertThat(restored).isFalse();
                    assertThat(sender.definition().recovery.allowsBackgroundConnections()).isFalse();
                }
            }
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void unknownSetupFailuresStopAndCertificatePermissionIsIndependentOfAuthentication() throws Exception {
        final State primary = new State();
        final State secondary = new State();
        primary.connectFailure = new MessagingException("unclassified provider failure");
        try (Mailer b = builder(secondary).buildMailer();
             Mailer a = builder(primary).withFailoverMailer(b, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true)
                     .withFailoverOnCertificateVerificationFailure(true).build()).buildMailer()) {
            assertThatThrownBy(() -> a.sync().sendMail(email())).isInstanceOf(ConnectionSetupFailure.class);
            assertThat(secondary.connections).hasValue(0);
        }
        primary.connectFailure = new MessagingException("certificate", new CertificateException());
        try (Mailer b = builder(secondary).buildMailer();
             Mailer strict = builder(primary)
                     .withFailoverMailer(b, FailoverPolicy.builder()
                             .withFailoverOnAuthenticationFailure(true)
                             .build())
                     .buildMailer();
             Mailer permitted = builder(primary)
                     .withFailoverMailer(b, FailoverPolicy.builder()
                             .withFailoverOnCertificateVerificationFailure(true)
                             .build())
                     .buildMailer()) {
            assertThatThrownBy(() -> strict.sync().sendMail(email())).isInstanceOf(ConnectionSetupFailure.class);
            assertThat(secondary.messages).isEmpty();
            permitted.sync().sendMail(email());
            assertThat(secondary.messages).hasSize(1);
        }
    }

    private Email template(final String name) {
        return mail.emailBuilder().startingBlank().from(name + "@example.org").withHeader("X-Relay", name)
                .withRecipients(mail.recipientBuilder().withAddress(name + "-maintainer@example.org").withType(RecipientType.BCC).build())
                .buildEmail();
    }

    private Email email() {
        // Routing tests must not wait for host DNS while Jakarta Mail generates a Message-ID.
        return mail.emailBuilder().startingBlank().fixingMessageId("<failover-test@example.test>").from("sender@example.org")
                .withRecipients(mail.recipientBuilder().withAddress("customer@example.org").withType(RecipientType.TO).build())
                .withPlainText("test").buildEmail();
    }

    private MailerFromSessionBuilderImpl builder(final State state) throws Exception {
        return builder(state, new FactoryMailerRuntime(mail.getConfig()));
    }

    private MailerFromSessionBuilderImpl builder(final State state, final FactoryMailerRuntime runtime) throws Exception {
        return builder(state, runtime, mail.getConfig());
    }

    private MailerFromSessionBuilderImpl builder(final State state, final FactoryMailerRuntime runtime, final SimpleJavaMailConfig config) throws Exception {
        final Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty("mail.smtp.port", "25");
        properties.put("test.state", state);
        final Session session = Session.getInstance(properties);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", ControlledTransport.class.getName(), "test", "1"));
        return new MailerFromSessionBuilderImpl(config, runtime).usingSession(session).withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build());
    }

    private static final class State {
        final AtomicInteger connections = new AtomicInteger();
        final List<Message> messages = new CopyOnWriteArrayList<>();
        final List<List<Address>> envelopes = new CopyOnWriteArrayList<>();
        volatile MessagingException connectFailure;
        MessagingException sendFailure;
        MessagingException closeFailure;
        boolean serialize;
        Runnable onConnect = () -> { };
        Runnable onSend = () -> { };
        Runnable onClose = () -> { };
    }

    public static final class ControlledTransport extends Transport {
        private final State state;

        public ControlledTransport(final Session session, final URLName name) {
            super(session, name);
            state = (State) session.getProperties().get("test.state");
        }

        @Override
        protected boolean protocolConnect(final String host, final int port, final String user, final String password) throws MessagingException {
            state.connections.incrementAndGet();
            state.onConnect.run();
            if (state.connectFailure != null) {
                throw state.connectFailure;
            }
            return true;
        }

        @Override
        public synchronized void close() throws MessagingException {
            super.close();
            state.onClose.run();
            if (state.closeFailure != null) {
                throw state.closeFailure;
            }
        }

        @Override
        public void sendMessage(final Message message, final Address[] recipients) throws MessagingException {
            state.envelopes.add(List.of(recipients));
            state.messages.add(message);
            if (state.serialize) {
                try {
                    message.writeTo(new ByteArrayOutputStream());
                } catch (IOException failure) {
                    throw new MessagingException("Fixture serialization failed", failure);
                }
            }
            state.onSend.run();
            if (state.sendFailure != null) {
                throw state.sendFailure;
            }
        }
    }
}
