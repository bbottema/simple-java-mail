package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendTimeoutException;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** C serves the first message. Hold C's release on either side of the real pool handoff while A is ready. */
@Timeout(35)
class BatchSwitchTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong();
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final BatchModule pool = ModuleLoader.loadBatchModule();
    private final CountDownLatch acquired = new CountDownLatch(1);
    private final CountDownLatch publish = new CountDownLatch(1);
    private final CountDownLatch retiring = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);
    private final CountDownLatch settle = new CountDownLatch(1);
    private final List<String> exits = new ArrayList<>();
    private final List<MailSendOutcome> reports = new ArrayList<>();
    private final MailerException cleanup = new MailerException(MailFailureKind.CLEANUP, "C release failed", null);
    private LifecycleDelegatingTransport previous;
    private int reads;
    private boolean failRelease;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(BatchSwitchTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid switch variant");
        scenario.checkConfiguration(Map.of("emails", 2, "leases", 2), Map.of("Variant", "correct"), constants);
        require(List.of("acquire publish cancel release settle finish", "acquire publish drain deadline release settle finish",
                "acquire publish release fail finish", "acquire drain publish release settle finish",
                "acquire publish release borrow cancel-late settle finish", "acquire publish drain cancel release fail finish")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported switch");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try (var a = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var fallback = relay("C", c.port(), null);
             var middle = relay("B", 1, fallback);
             var primary = relay("A", a.port(), middle)) {
            primary.connectionObserver().connectionStarting().failed(new ConnectException());
            middle.connectionObserver().connectionStarting().failed(new ConnectException());
            play(scenario.inputs, replay, primary, middle, fallback);
            assertThat(exits).containsExactly("C", "A");
            assertThat(c.messages()).hasSize(1);
            assertThat(a.messages()).hasSize(reads - 1);
            assertThat(reports).hasSize(reads).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void play(final List<String> inputs, final ExecutionScenario.Replay replay,
                      final MailerImpl a, final MailerImpl b, final MailerImpl c) throws Exception {
        CompletableFuture<Void> draining = null;
        LifecycleDelegatingTransport successor = null;
        try (var deadline = inputs.contains("deadline") ? spy(new MailSendControl(Duration.ofHours(1), a.operations().timers())) : null) {
            final var send = deadline != null ? controlledDeadline(a, deadline)
                    : a.async().sendMailsInSimpleBatch(this::source);
            try {
                for (String input : inputs) {
                    switch (input) {
                        case "acquire":
                            await(acquired, "A acquired");
                            break;
                        case "publish":
                            publish.countDown();
                            await(retiring, "C about to retire");
                            assertThat(reads).isOne();
                            replay.observe("room", competingClaim(a));
                            break;
                        case "drain":
                            draining = b.closeAsync();
                            replay.observe("middle", draining.isDone() ? "closed" : "waiting");
                            break;
                        case "cancel":
                            send.requestCancellation();
                            break;
                        case "deadline":
                            // Expire the elapsed budget while disposal is blocked. No sleep or private field writes.
                            doReturn(0L).when(deadline).remainingNanos();
                            assertThat(catchThrowable(deadline::checkStopped)).isInstanceOf(MailSendTimeoutException.class);
                            break;
                        case "release":
                            release.countDown();
                            await(released, "C settled with the pool");
                            if (draining != null) {
                                assertThat(draining).isNotDone();
                            }
                            break;
                        case "borrow":
                            successor = pool.acquireTransport(c.getOperationalConfig().getClusterKey(), c.getSession(), true, null);
                            assertThat(successor.getTransport()).isSameAs(previous.getTransport());
                            break;
                        case "cancel-late":
                            send.requestCancellation();
                            replay.observe("borrower", successor.getTransport().isConnected() ? "live" : "aborted");
                            successor.signalTransportUsed();
                            successor = null;
                            break;
                        case "fail":
                            failRelease = true;
                            settle.countDown();
                            break;
                        case "settle":
                            settle.countDown();
                            break;
                        case "finish":
                            final var failure = await(send.getCompletion().handle((v, error) -> error), "batch finished");
                            if (draining != null) {
                                await(draining, "B drained");
                            }
                            replay.observe("result", outcome(failure) + (reads == 1 ? "/one" : "/two")
                                    + (hasRoom(a) && hasRoom(c) ? "/free" : "/held"));
                            break;
                        default: throw new AssertionError(input);
                    }
                }
            } finally {
                publish.countDown();
                release.countDown();
                settle.countDown();
                if (successor != null) { successor.signalTransportUsed(); }
            }
        }
    }

    /** A zero-wait caller tries A's actual one-place pool while retirement of C is suspended. */
    private String competingClaim(final MailerImpl primary) {
        try {
            final var lease = pool.acquireTransport(primary.getOperationalConfig().getClusterKey(), primary.getSession(), true, null);
            lease.signalTransportUsed();
            return "free";
        } catch (MailException failure) {
            assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY);
            return "busy";
        }
    }

    private String outcome(final Throwable failure) {
        if (failure == null) { return "accepted"; }
        if (failure == cleanup) { return "cleanup"; }
        if (failure instanceof MailSendCancelledException) { return "cancelled"; }
        if (failure instanceof MailSendTimeoutException) { return "deadline"; }
        throw new AssertionError(failure);
    }

    private boolean hasRoom(final MailerImpl mailer) {
        return pool.hasPoolCapacity(mailer.getOperationalConfig().getClusterKey(), member -> member == mailer.connectionObserver());
    }

    private MailSend<Void> controlledDeadline(final MailerImpl primary, final MailSendControl control) {
        final var operations = primary.operations();
        final var sends = new FailoverSharedSends(primary, operations, new MailSendObserverNotifier(reports::add, false));
        final var operation = operations.<Void>begin(unused -> { }, failure -> { });
        operation.schedule(() -> {
            sends.sendBatch(this::source, control);
            return null;
        });
        return operation.handle();
    }

    private Iterator<Email> source() {
        return new Iterator<>() {
            @Override public boolean hasNext() {
                if (reads == 1) {
                    assertThat(reports).hasSize(1);
                    clock.set(Duration.ofMinutes(1).toNanos());
                }
                return reads < 2;
            }

            @Override public Email next() {
                return mail.emailBuilder().startingBlank().fixingMessageId("<invoice-" + ++reads + "@example.org>")
                        .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
            }
        };
    }

    private MailerImpl relay(final String name, final int port, final MailerImpl next) {
        final var builder = new MailerRegularBuilderImpl(mail.getConfig(), runtime).withSMTPServer("localhost", port)
                .withTransportStrategy(TransportStrategy.SMTP)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1)
                        .withClaimTimeout(Duration.ZERO).build())
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(reports::add).build());
        if (next != null) {
            builder.withFailoverMailer(next, FailoverPolicy.builder().build());
        }
        // Only wrap this Mailer's actual selected leases. Leave membership, selection, cancellation and release to the pool.
        final var observed = mock(BatchModule.class, delegatesTo(pool));
        doAnswer(call -> {
            final var selected = pool.selectTransportCandidates(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), call.getArgument(4));
            if (selected.chosen == null) { return selected; }
            final var choice = mock(SelectedPoolTransport.class, delegatesTo(selected.chosen));
            doAnswer(claim -> hold(name, selected.chosen.acquireTransport(claim.getArgument(0), claim.getArgument(1), claim.getArgument(2))))
                    .when(choice).acquireTransport(any(), any(), any());
            return new BatchModule.CandidateSelection(selected.members, choice);
        }).when(observed).selectTransportCandidates(any(), any(), any(), any(), anyLong());
        doAnswer(call -> {
            final var selected = pool.trySelectAvailableTransport(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3));
            if (selected == null) { return null; }
            final var choice = mock(SelectedPoolTransport.class, delegatesTo(selected));
            doAnswer(claim -> hold(name, selected.tryAcquireTransport(claim.getArgument(0), claim.getArgument(1), claim.getArgument(2))))
                    .when(choice).tryAcquireTransport(any(), any(), any());
            return choice;
        }).when(observed).trySelectAvailableTransport(any(), any(), any(), anyLong());
        try (var loader = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            loader.when(ModuleLoader::loadBatchModule).thenReturn(observed);
            return (MailerImpl) builder.buildMailer();
        }
    }

    private LifecycleDelegatingTransport hold(final String name, final LifecycleDelegatingTransport lease) {
        if (name.equals("A")) {
            acquired.countDown();
            await(publish, "allow the replacement to return");
        }
        final var observed = mock(LifecycleDelegatingTransport.class, delegatesTo(lease));
        doAnswer(call -> {
            exits.add(name);
            if (name.equals("C")) {
                previous = lease;
                retiring.countDown();
                await(release, "return C to the pool");
            }
            lease.signalTransportUsed();
            if (name.equals("C")) {
                released.countDown();
                await(settle, "allow C to finish cleanup");
                if (failRelease) { throw cleanup; }
            }
            return null;
        }).when(observed).signalTransportUsed();
        return observed;
    }
}
