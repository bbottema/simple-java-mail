package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.io.IOException;
import java.net.ConnectException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** The clock stays fixed while two outstanding observations arrive in the order chosen by the replay. */
@Timeout(15)
class IncidentTest {
    private final AtomicLong clock = new AtomicLong();
    private final ConnectionRecovery recovery = new ConnectionRecovery(clock::get);

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(IncidentTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid incident variant");
        scenario.checkConfiguration(Map.of("observations", 2), Map.of("Variant", "correct"), constants);
        final var inputs = scenario.inputs;
        if (inputs.contains("late")) {
            require(inputs.equals(List.of("auth", "due", "late", "ask-cert")), scenario.id + " unsupported late caller");
        }
        require(inputs.get(inputs.size() - 1).startsWith("ask-")
                && inputs.stream().filter(step -> step.startsWith("ask-")).count() == 1, scenario.id + " expected one policy check");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var inputs = scenario.inputs;
        final var policy = policy(inputs.get(inputs.size() - 1));
        replay.observe("decision", inputs.contains("late") ? lateCaller(policy) : inspect(inputs, policy));
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private String inspect(final List<String> inputs, final FailoverPolicy policy) {
        try (var first = recovery.openVisit(policy); var second = recovery.openVisit(policy)) {
            final var pending = List.of(first.observeConnection(), second.observeConnection()).iterator();
            ConnectionRecovery.ConnectionRecoveryVisit recheck = null;
            try {
                for (String action : inputs.subList(0, inputs.size() - 1)) {
                    switch (action) {
                        case "due":
                            clock.set(10);
                            recheck = recovery.openVisit(policy);
                            assertThat(recheck.shouldAttemptConnection()).isTrue();
                            break;
                        case "failed":
                            recheck.observeConnection().recordFailedConnection(failure("outage"));
                            recheck.close();
                            break;
                        case "recover":
                            assertThat(recheck.observeConnection().recordSuccessfulConnection()).isTrue();
                            break;
                        case "new":
                            recovery.observeConnection().recordFailedConnection(failure("outage"));
                            break;
                        default:
                            pending.next().recordFailedConnection(failure(action));
                    }
                }
                return decision(policy);
            } finally {
                if (recheck != null) {
                    recheck.close();
                }
            }
        }
    }

    /** This caller started its connection before the rejection. A due recheck fences its late outage. */
    private String lateCaller(final FailoverPolicy policy) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
        final var greeting = new CountDownLatch(1);
        final var refuse = new CountDownLatch(1);
        final var denied = new AuthenticationFailedException("rejected on another connection");
        final var identity = ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build();
        try (var primary = new RecordingSmtpServer((peer, connection) -> {
                 greeting.countDown();
                 await(refuse, "release the late greeting");
                 peer.reply("421 temporarily unavailable");
                 peer.expectClosed();
             });
             var alternative = new RecordingSmtpServer();
             var next = mail.mailerBuilder().withSMTPServer("localhost", alternative.port())
                     .withTransportStrategy(TransportStrategy.SMTP).withConnectionConfig(identity)
                     .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer();
             var sender = (MailerImpl) new MailerRegularBuilderImpl(mail.getConfig(), runtime)
                     .withSMTPServer("localhost", primary.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionConfig(identity).withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build())
                     .withFailoverMailer(next, policy).buildMailer()) {
            final var email = mail.emailBuilder().startingBlank().from("sender@example.org")
                    .to("reader@example.org").withPlainText("invoice").buildEmail();
            final var send = sender.async().sendMail(email);
            try {
                await(greeting, "older connection started");
                sender.connectionObserver().connectionStarting().failed(denied);
                clock.set(10);
                try (var recheck = sender.definition().recovery.openVisit(policy)) {
                    assertThat(recheck.shouldAttemptConnection()).isTrue();
                    refuse.countDown();
                    final var outcome = await(send.getOutcome(), "older caller settled");
                    if (outcome.isSuccessfulAndFullyAccepted()) {
                        assertThat(alternative.messages()).hasSize(1);
                        return "skip";
                    }
                    final var failure = outcome.getFailure().orElseThrow();
                    assertThat(failure).hasRootCause(denied);
                    assertThat(failure.getSuppressed()).singleElement().isInstanceOf(ConnectionSetupFailure.class);
                    assertThat(alternative.connectionCount()).isZero();
                    return "blocked";
                }
            } finally {
                refuse.countDown();
            }
        }
    }

    private static FailoverPolicy policy(final String caller) {
        return FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofNanos(10))
                .withFailoverOnAuthenticationFailure(caller.equals("ask-auth") || caller.equals("ask-both"))
                .withFailoverOnCertificateVerificationFailure(caller.equals("ask-cert") || caller.equals("ask-both"))
                .build();
    }

    private static ConnectionSetupFailure failure(final String kind) {
        switch (kind) {
            case "auth": return new ConnectionSetupFailure(new AuthenticationFailedException());
            case "cert": return new ConnectionSetupFailure(new CertificateException());
            case "unknown": return new ConnectionSetupFailure(new MessagingException("unknown"));
            case "outage": return new ConnectionSetupFailure(new ConnectException());
            case "cleanup":
                final var failure = new ConnectionSetupFailure(new ConnectException());
                failure.addSuppressed(new IOException("disposal failed"));
                return failure;
            default: throw new AssertionError(kind);
        }
    }

    private String decision(final FailoverPolicy policy) {
        final var passive = recovery.eligibility(policy);
        final String actual = claim(policy);
        assertThat(passive.isReady()).isEqualTo(actual.equals("ready"));
        assertThat(passive.maySkip()).isEqualTo(actual.equals("skip"));
        return actual;
    }

    private String claim(final FailoverPolicy policy) {
        try (var visit = recovery.openVisit(policy)) {
            return visit.shouldAttemptConnection() ? "ready" : "skip";
        } catch (MailerException blocked) {
            assertThat(blocked).hasCauseInstanceOf(ConnectionSetupFailure.class);
            return "blocked";
        }
    }
}
