package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Authenticator;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.MessagingException;
import jakarta.mail.Transport;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailerFromSessionBuilder;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import testutil.smtp.ScriptedSmtpServer;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;
import static testutil.smtp.SmtpTestTls.testKeyStore;
import static testutil.smtp.SmtpTestTls.tlsContext;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTPS;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ServerPublicKeyPinConfigurationTest.CURRENT;
import static org.simplejavamail.mailer.internal.ServerPublicKeyPinConfigurationTest.OTHER;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.acceptMessage;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.finishConnection;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.builder;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.configured;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.invoice;

/** Observe actual relay visits, including the case where the primary sent no login or envelope commands. */
@Timeout(30)
class PinRouteTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(PinRouteTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid relay mode");
        var schedules = Map.of("pin-route-incompatible", "incompatible",
                "pin-route-strict", "strict key dispose route",
                "pin-route-permitted", "permitted key dispose route",
                "pin-route-outage", "strict outage dispose route",
                "pin-route-outage-permitted", "permitted outage dispose route",
                "pin-route-unknown", "strict unknown dispose route",
                "pin-route-unknown-permitted", "permitted unknown dispose route");
        require(String.join(" ", scenario.inputs).equals(schedules.get(scenario.id)), scenario.id + " unexpected relay schedule");
        scenario.checkConfiguration(Map.of("relays", 2), Map.of("Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        verifyRoute(scenario, false);
        verifyRoute(scenario, true);
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            verifyRoute(scenario, false);
        }
        scenario.report(3);
    }

    private static void verifyRoute(ExecutionScenario scenario, boolean open) throws Exception {
        var replay = scenario.replay();
        var mail = configured(OTHER);
        var setup = new AtomicInteger();
        var alternatives = new AtomicInteger();
        var logins = new AtomicInteger();
        var submissions = new AtomicInteger();
        boolean unknown = scenario.inputs.contains("unknown");
        var cleanup = new LocalCleanup(unknown);
        boolean outage = scenario.inputs.contains("outage");
        boolean retry = scenario.inputs.contains("incompatible");
        var policy = FailoverPolicy.builder().withFailoverOnCertificateVerificationFailure(scenario.inputs.contains("permitted")).build();
        try (var first = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> {
            setup.incrementAndGet();
            if (outage) {
                peer.reply("421 4.3.2 Service unavailable");
            } else {
                peer.upgradeToTls();
                peer.expectClosed();
            }
        }); var second = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> {
            alternatives.incrementAndGet();
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            logins.incrementAndGet();
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            submissions.incrementAndGet();
            finishConnection(peer);
        }); Mailer other = cleanup.observedMailer(configured(CURRENT), SMTP_TLS, second.port(), false).buildMailer()) {
            if (retry) {
                var primary = builder(mail, SMTPS, first.port()).withFailoverMailer(other, policy)
                        .withProperty("mail.smtps.socketFactory.fallback", "true");
                var failure = catchThrowable(() -> {
                    try (Mailer unexpected = primary.buildMailer()) { replay.observe("build", "ready"); }
                });
                assertThat(failure).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mail.smtps.socketFactory.fallback");
                replay.observe("build", "rejected");
            } else {
                var primary = cleanup.observedMailer(mail, outage ? SMTP_TLS : SMTPS, first.port(), true)
                        .withFailoverMailer(other, policy);
                try (Mailer sender = primary.buildMailer()) {
                    replay.observe("build", "ready");
                    Email message = invoice(mail);
                    var send = CompletableFuture.supplyAsync(() -> catchThrowable(() -> {
                        if (open) { sender.withOpenConnection(scope -> scope.sendMail(message)); }
                        else { sender.sync().sendMail(message); }
                    }));
                    try {
                        assertThat(cleanup.closing.await(5, SECONDS)).as("A entered close").isTrue();
                        assertThat(cleanup.secondStarted).isFalse();
                    } finally {
                        cleanup.release.countDown();
                    }
                    var failure = send.get(10, SECONDS);
                    replay.observe("disposal", cleanup.returned.get() && !cleanup.overlap.get() ? "returned" : "pending");
                    if (unknown) {
                        assertThat(failure).hasRootCause(cleanup.unclassified);
                        assertThat(cleanup.failedSetups).hasValue(1);
                        assertThat(cleanup.closed).hasValue(1);
                        assertThat(alternatives).hasValue(0);
                    } else if (failure != null) {
                        assertThat(failure).hasRootCauseInstanceOf(SSLPeerUnverifiedException.class);
                    }
                    replay.observe("visit", alternatives.get() == 1 ? "B" : "stop");
                    assertThat(failure == null).isEqualTo(alternatives.get() == 1);
                }
            }
        }
        assertThat(setup).hasValue(retry || unknown ? 0 : 1);
        assertThat(alternatives.get()).isBetween(0, 1);
        assertThat(logins).hasValue(alternatives.get());
        assertThat(submissions).hasValue(alternatives.get());
        assertThat(cleanup.secondStarted.get()).isEqualTo(alternatives.get() == 1);
        replay.finish();
    }

    /** Hold only A. If routing starts B too early, record that fact immediately without delaying B. */
    private static final class LocalCleanup {
        final CountDownLatch closing = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean returned = new AtomicBoolean();
        final AtomicBoolean secondStarted = new AtomicBoolean();
        final AtomicBoolean overlap = new AtomicBoolean();

        final AtomicInteger failedSetups = new AtomicInteger();
        final AtomicInteger closed = new AtomicInteger();
        final MessagingException unclassified = new MessagingException("Provider stopped setup without a classified cause");
        private final boolean unknown;

        LocalCleanup(boolean unknown) {
            this.unknown = unknown;
        }

        MailerFromSessionBuilder<?> observedMailer(SimpleJavaMail mail, TransportStrategy strategy,
                int port, boolean first) throws Exception {
            var properties = strategy.generateProperties();
            String prefix = strategy == SMTPS ? "mail.smtps." : "mail.smtp.";
            properties.setProperty(prefix + "host", "localhost");
            properties.setProperty(prefix + "port", Integer.toString(port));
            properties.setProperty(prefix + "localhost", "probe.example.test");
            properties.setProperty(prefix + "user", "sender");
            properties.setProperty(prefix + "auth", "true");
            properties.setProperty(prefix + "socketFactory.fallback", "false");
            properties.setProperty(prefix + "timeout", "4000");
            properties.put(prefix + "ssl.socketFactory", tlsContext(testKeyStore()).getSocketFactory());
            var session = spy(Session.getInstance(properties, new Authenticator() {
                @Override protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication("sender", "fixture");
                }
            }));
            // A plain Jakarta transport exposes only text for a 421 greeting. Use SJM's managed provider
            // so that both pooled and direct paths receive the same classified setup failure.
            MailTransportLifecycleResolver.configureOwnedSession(session);
            doAnswer(call -> {
                if (first) { return holdClose((Transport) call.callRealMethod()); }
                secondStarted.set(true);
                if (!returned.get()) { overlap.set(true); }
                return call.callRealMethod();
            }).when(session).getTransport();
            return mail.mailerBuilder(session)
                    .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(first ? OTHER : CURRENT).build())
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build());
        }

        private Transport holdClose(Transport original) throws Exception {
            var actual = spy(original);
            if (unknown) {
                doAnswer(call -> {
                    failedSetups.incrementAndGet();
                    throw unclassified;
                }).when(actual).connect();
            }
            doAnswer(call -> {
                closed.incrementAndGet();
                closing.countDown();
                assertThat(release.await(5, SECONDS)).isTrue();
                call.callRealMethod();
                returned.set(true);
                return null;
            }).when(actual).close();
            return actual;
        }
    }
}
