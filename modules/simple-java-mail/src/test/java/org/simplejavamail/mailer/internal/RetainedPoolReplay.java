package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Real one-place pools. Take the preferred place before selection or between selection and claim. */
final class RetainedPoolReplay {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong();
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final CountDownLatch selected = new CountDownLatch(1);
    private final CountDownLatch compete = new CountDownLatch(1);
    private final BatchModule pool = ModuleLoader.loadBatchModule();
    private volatile int reads;

    void loseSelection(final ExecutionScenario.Replay replay) throws Exception {
        try (var a = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = relay(c.port(), null); var primary = relay(a.port(), fallback)) {
            primary.connectionObserver().connectionStarting().failed(new ConnectException());
            final var batch = primary.async().sendMailsInSimpleBatch(this::source);
            try {
                await(selected, "preferred relay selected");
                assertThat(reads).isOne();
                replay.observe("selected", c.messages().size() == 1 ? "C" : "A");
                final var other = pool.acquireTransport(primary.getOperationalConfig().getClusterKey(), primary.getSession(), true, null);
                try {
                    compete.countDown();
                    batch.getCompletion().get(6, SECONDS);
                    replay.observe("result", (c.messages().size() == 2 ? "C" : "A") + (reads == 2 ? "/two" : "/one"));
                    assertThat(a.messages()).isEmpty();
                    assertThat(c.connectionCount()).isOne();
                } finally {
                    other.signalTransportUsed();
                }
            } finally {
                compete.countDown();
                batch.requestCancellation();
            }
            // A failed claim must not advance backoff, consume the recheck or report an outage.
            primary.sync().sendMail(email());
            assertThat(a.messages()).hasSize(1);
            assertThat(c.messages()).hasSize(2);
        }
    }

    // A permits authentication failover, B does not. After the first acceptance on C
    // an unrelated caller occupies A and B records an authentication refusal.
    void busyPrimary(final boolean shared, final boolean drain, final ExecutionScenario.Replay replay) throws Exception {
        final var group = UUID.randomUUID();
        final var outcomes = new ArrayList<MailSendOutcome>();
        final var failure = new AuthenticationFailedException("B refused");
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = relay(c.port(), null);
             var middle = chain(b.port(), fallback, shared ? group : UUID.randomUUID(), false, new ArrayList<>());
             var primary = chain(a.port(), middle, group, true, outcomes)) {
            final var held = pool.acquireTransport(group, primary.getSession(), true, null);
            try {
                primary.connectionObserver().connectionStarting().failed(new ConnectException());
                middle.connectionObserver().connectionStarting().failed(new ConnectException());
                final var source = new Iterator<Email>() {
                    @Override public boolean hasNext() {
                        if (reads == 1) {
                            if (replay != null) {
                                replay.observe("selected", c.messages().size() == 1 ? "C" : "other");
                            }
                            clock.set(Duration.ofMinutes(1).toNanos());
                            middle.connectionObserver().connectionStarting().failed(failure);
                            if (drain) {
                                assertThat(middle.closeAsync()).isNotDone();
                            }
                        }
                        return reads < 2;
                    }

                    @Override public Email next() {
                        reads++;
                        return email();
                    }
                };
                assertThatThrownBy(() -> primary.sync().sendMailsInSimpleBatch(() -> source))
                        .isInstanceOf(MailException.class).hasRootCause(failure);
                assertThat(reads).isOne();
                assertThat(outcomes).singleElement().matches(MailSendOutcome::isSuccessfulAndFullyAccepted);
                assertThat(c.messages()).hasSize(1);
                assertThat(a.messages()).isEmpty();
                assertThat(b.messages()).isEmpty();
                assertThat(pool.hasPoolCapacity(fallback.getOperationalConfig().getClusterKey(), member -> true)).isTrue();
                if (replay != null) {
                    replay.observe("result", c.messages().size() == 1 && reads == 1 ? "C/one" : "other");
                }
            } finally {
                held.signalTransportUsed();
            }
        }
    }

    enum Refusal {
        BEFORE_A, A_DURING_B, B_DURING_B, AFTER_B
    }

    /** Hold A busy while the batch remains on C. Both owners require a stop for an authentication refusal. */
    void checkBusyRoute(final Refusal event, final ExecutionScenario.Replay replay) throws Exception {
        final var group = UUID.randomUUID();
        final var middleGroup = UUID.randomUUID();
        final var bridge = mock(BatchModule.class, delegatesTo(pool));
        final var outcomes = new ArrayList<MailSendOutcome>();
        final var failure = new AuthenticationFailedException("authentication refused");
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = relay(c.port(), null);
             var middle = observedMailer(chainSettings(b.port(), fallback, middleGroup, false, new ArrayList<>()), bridge);
             var primary = observedMailer(chainSettings(a.port(), middle, group, false, outcomes), bridge)) {
            final var held = pool.acquireTransport(group, primary.getSession(), true, null);
            try {
                primary.connectionObserver().connectionStarting().failed(new ConnectException());
                middle.connectionObserver().connectionStarting().failed(new ConnectException());
                final var owner = event == Refusal.BEFORE_A || event == Refusal.A_DURING_B ? primary : middle;
                sendUntilRefusal(primary, owner, event, failure, bridge, middleGroup, c, replay);
                verifyAcceptedInvoices(outcomes, c);
                assertThat(a.messages()).isEmpty();
                assertThat(b.messages()).isEmpty();
                if (replay != null) {
                    // TLC covers one decision. Java also checks that a late incident stops the third invoice.
                    replay.observe("result", reads == 1 ? "C/one" : "C/two");
                } else {
                    assertThat(reads).isEqualTo(event == Refusal.BEFORE_A ? 1 : 2);
                }
                pool.acquireTransport(fallback.getOperationalConfig().getClusterKey(), fallback.getSession(), true, null)
                        .signalTransportUsed();
            } finally {
                held.signalTransportUsed();
            }
        }
    }

    private void sendUntilRefusal(final MailerImpl primary, final MailerImpl owner, final Refusal event,
                                  final AuthenticationFailedException failure, final BatchModule bridge,
                                  final UUID middleGroup, final RecordingSmtpServer c, final ExecutionScenario.Replay replay) {
        final var injected = new AtomicBoolean();
        final Runnable refusal = () -> {
            assertThat(injected.compareAndSet(false, true)).as("one incident").isTrue();
            owner.connectionObserver().connectionStarting().failed(failure);
        };
        if (event != Refusal.AFTER_B) {
            final UUID group = event == Refusal.BEFORE_A ? primary.getOperationalConfig().getClusterKey() : middleGroup;
            refuseAtMembershipRead(bridge, group, refusal);
        }
        final var iterators = new AtomicInteger();
        assertThatThrownBy(() -> primary.sync().sendMailsInSimpleBatch(() -> {
            iterators.incrementAndGet();
            return invoices(c, replay, event == Refusal.AFTER_B ? refusal : () -> { });
        })).isInstanceOf(MailException.class).hasRootCause(failure);
        assertThat(injected).isTrue();
        assertThat(iterators).hasValue(1);
    }

    private void verifyAcceptedInvoices(final List<MailSendOutcome> outcomes, final RecordingSmtpServer c) {
        assertThat(reads).isBetween(1, 2);
        assertThat(c.messages()).hasSize(reads);
        assertThat(outcomes).hasSize(reads).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);
        for (int i = 0; i < reads; i++) {
            assertThat(outcomes.get(i).getSubmissionReceipt().orElseThrow().getEmailId()).isEqualTo(invoiceId(i + 1));
        }
    }

    private void refuseAtMembershipRead(final BatchModule bridge, final UUID checkedGroup, final Runnable refusal) {
        doAnswer(call -> {
            final var members = pool.poolMembers(call.getArgument(0));
            if (reads == 1 && checkedGroup.equals(call.getArgument(0))) {
                refusal.run();
            }
            return members;
        }).when(bridge).poolMembers(any());
    }

    private Iterator<Email> invoices(final RecordingSmtpServer c, final ExecutionScenario.Replay replay, final Runnable afterChecks) {
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                if (reads == 1) {
                    if (replay != null) {
                        replay.observe("selected", c.messages().size() == 1 ? "C" : "other");
                    }
                    clock.set(Duration.ofMinutes(1).toNanos());
                }
                return reads < 3;
            }

            @Override
            public Email next() {
                if (reads == 1) {
                    afterChecks.run();
                }
                return mail.emailBuilder().startingBlank().fixingMessageId(invoiceId(++reads))
                        .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
            }
        };
    }

    private static String invoiceId(final int number) {
        return "<invoice-" + number + "@example.test>";
    }

    void anotherBorrowerWinsBetweenSelectionAndClaim(final String due, final String denied) throws Exception {
        final var refusal = new AuthenticationFailedException("rejected");
        final var bridge = mock(BatchModule.class, delegatesTo(pool));
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = relay(c.port(), null);
             var middle = participant(b.port(), fallback, bridge, due.equals("B"));
             var primary = participant(a.port(), middle, bridge, due.equals("A"))) {
            primary.connectionObserver().connectionStarting().failed(new ConnectException());
            middle.connectionObserver().connectionStarting().failed(new ConnectException());
            final var other = due.equals("A") ? middle : primary;
            final var misses = new AtomicLong();
            doAnswer(call -> {
                final var choice = pool.trySelectAvailableTransport(call.getArgument(0), call.getArgument(1),
                        call.getArgument(2), call.getArgument(3));
                if (choice == null || misses.get() == 2) {
                    return choice;
                }
                final var pin = mock(SelectedPoolTransport.class, delegatesTo(choice));
                doAnswer(attempt -> {
                    // The other borrower has independent setup evidence. Losing the place must
                    // release the batch's recheck without clearing the other stage's new refusal.
                    final var held = choice.acquireTransport(null);
                    try {
                        if (!denied.equals("none")) {
                            other.connectionObserver().connectionStarting().failed(refusal);
                        }
                        misses.incrementAndGet();
                        return choice.tryAcquireTransport(attempt.getArgument(0), attempt.getArgument(1), attempt.getArgument(2));
                    } finally {
                        held.signalTransportUsed();
                    }
                }).when(pin).tryAcquireTransport(any(), any(), any());
                return pin;
            }).when(bridge).trySelectAvailableTransport(any(), any(), any(), anyLong());

            if (denied.equals("none")) {
                primary.sync().sendMailsInSimpleBatch(() -> source(4));
                assertThat(misses).hasValue(2);
                assertThat(a.messages()).hasSize(1);
                assertThat(c.messages()).hasSize(3);
                assertThat(reads).isEqualTo(4);
            } else {
                assertThatThrownBy(() -> primary.sync().sendMailsInSimpleBatch(this::source))
                        .isInstanceOf(MailException.class).hasRootCause(refusal);
                assertThat(misses).hasValue(1);
                assertThat(c.messages()).hasSize(1);
                assertThat(reads).isOne();
            }
            assertThat(b.messages()).isEmpty();
        }
    }

    /** B is due before A. Report an incident on A either at B's claim or during C's release. */
    void returnToMiddle(final ExecutionScenario.Replay replay, final boolean late) throws Exception {
        final var refusal = new AuthenticationFailedException("rejected");
        final var exits = new ArrayList<String>();
        final var outcomes = new ArrayList<MailSendOutcome>();
        final var bridge = mock(BatchModule.class, delegatesTo(pool));
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = observedMailer(settings(c.port()), bridge);
             var middle = participant(b.port(), fallback, bridge, true);
             var primary = observedMailer(settings(a.port())
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build())
                     .withFailoverMailer(middle, FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofMinutes(5)).build()), bridge)) {
            primary.connectionObserver().connectionStarting().failed(new ConnectException());
            middle.connectionObserver().connectionStarting().failed(new ConnectException());
            observeSwitch(bridge, exits, () -> primary.connectionObserver().connectionStarting().failed(refusal), late,
                    () -> replay.observe("selected", reads == 1 && c.messages().size() == 1 ? "C" : "other"));

            String result = "accepted";
            try {
                primary.sync().sendMailsInSimpleBatch(this::source);
            } catch (MailException failure) {
                assertThat(failure).hasRootCause(refusal);
                result = "refused";
            }
            replay.observe("result", result + "/" + String.join("", exits));
            assertThat(reads).isEqualTo(late ? 2 : 1);
            assertThat(outcomes).hasSize(reads).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);
            assertThat(a.messages()).isEmpty();
            assertThat(b.messages()).hasSize(reads - 1);
            assertThat(c.messages()).hasSize(1);
            // Each registration has only one place. A subsequent borrower must get it back.
            for (var member : List.of(middle, fallback)) {
                final var cluster = member.getOperationalConfig().getClusterKey();
                pool.acquireTransport(cluster, member.getSession(), true, null).signalTransportUsed();
            }
        }
    }

    private void observeSwitch(final BatchModule bridge, final List<String> exits, final Runnable refuse,
                               final boolean late, final Runnable onSelection) {
        doAnswer(call -> {
            final var selection = pool.selectTransportCandidates(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), call.getArgument(4));
            if (selection.chosen == null) {
                return selection;
            }
            final var pin = mock(SelectedPoolTransport.class, delegatesTo(selection.chosen));
            doAnswer(attempt -> {
                final var lease = selection.chosen.acquireTransport(attempt.getArgument(0), attempt.getArgument(1), attempt.getArgument(2));
                return observeReturn(lease, exits, "C", late ? refuse : () -> { });
            }).when(pin).acquireTransport(any(), any(), any());
            return new BatchModule.CandidateSelection(selection.members, pin);
        }).when(bridge).selectTransportCandidates(any(), any(), any(), any(), anyLong());
        doAnswer(call -> {
            final var choice = pool.trySelectAvailableTransport(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3));
            if (choice == null) {
                return null;
            }
            onSelection.run();
            final var pin = mock(SelectedPoolTransport.class, delegatesTo(choice));
            doAnswer(attempt -> {
                if (!late) {
                    refuse.run();
                }
                final var lease = choice.tryAcquireTransport(attempt.getArgument(0), attempt.getArgument(1), attempt.getArgument(2));
                return observeReturn(lease, exits, "B", () -> { });
            }).when(pin).tryAcquireTransport(any(), any(), any());
            return pin;
        }).when(bridge).trySelectAvailableTransport(any(), any(), any(), anyLong());
    }

    private static LifecycleDelegatingTransport observeReturn(final LifecycleDelegatingTransport lease, final List<String> exits,
                                                              final String name, final Runnable beforeRelease) {
        final var observed = mock(LifecycleDelegatingTransport.class, delegatesTo(lease));
        doAnswer(call -> {
            exits.add(name);
            beforeRelease.run();
            lease.signalTransportUsed();
            return null;
        }).when(observed).signalTransportUsed();
        return observed;
    }

    private MailerImpl participant(final int port, final MailerImpl fallback, final BatchModule bridge, final boolean due) {
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofSeconds(due ? 30 : 300)).build();
        return observedMailer(settings(port).withFailoverMailer(fallback, policy), bridge);
    }

    private MailerImpl observedMailer(final MailerRegularBuilderImpl builder, final BatchModule bridge) {
        try (var loader = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            loader.when(ModuleLoader::loadBatchModule).thenReturn(bridge);
            return (MailerImpl) builder.buildMailer();
        }
    }

    private MailerImpl chain(final int port, final MailerImpl fallback, final UUID cluster, final boolean permit,
                             final List<MailSendOutcome> outcomes) {
        return (MailerImpl) chainSettings(port, fallback, cluster, permit, outcomes).buildMailer();
    }

    private MailerRegularBuilderImpl chainSettings(final int port, final MailerImpl fallback, final UUID cluster,
                                                   final boolean permit, final List<MailSendOutcome> outcomes) {
        return settings(port).withConnectionPoolConfig(ConnectionPoolConfig.builder()
                .withMaxSize(1).withCoreSize(0).withClusterKey(cluster).build())
                .withFailoverMailer(fallback, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(permit).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcomes::add).build());
    }

    private Email email() {
        return mail.emailBuilder().startingBlank().from("sender@example.org").to("reader@example.org")
                .withSubject("invoice").withPlainText("invoice").buildEmail();
    }

    private Iterator<Email> source() {
        return source(2);
    }

    private Iterator<Email> source(final int count) {
        return new Iterator<>() {
            @Override public boolean hasNext() {
                if (reads == 1) {
                    clock.set(Duration.ofMinutes(1).toNanos());
                }
                return reads < count;
            }

            @Override public Email next() {
                reads++;
                return email();
            }
        };
    }

    private MailerRegularBuilderImpl settings(final int port) {
        return new MailerRegularBuilderImpl(mail.getConfig(), runtime).withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP).withProperty("mail.host", "localhost")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withMaxSize(1).withCoreSize(0)
                        .withClaimTimeout(Duration.ofSeconds(2)).build());
    }

    private MailerImpl relay(final int port, final MailerImpl fallback) {
        final var builder = settings(port);
        if (fallback == null) {
            return (MailerImpl) builder.buildMailer();
        }
        builder.withFailoverMailer(fallback, FailoverPolicy.builder().build());
        final var bridge = mock(BatchModule.class, delegatesTo(pool));
        doAnswer(call -> {
            final var choice = pool.trySelectAvailableTransport(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3));
            assertThat(choice).isNotNull();
            selected.countDown();
            await(compete, "another caller borrowed A");
            return choice;
        }).when(bridge).trySelectAvailableTransport(any(), any(), any(), anyLong());
        try (var loader = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            loader.when(ModuleLoader::loadBatchModule).thenReturn(bridge);
            return (MailerImpl) builder.buildMailer();
        }
    }
}
