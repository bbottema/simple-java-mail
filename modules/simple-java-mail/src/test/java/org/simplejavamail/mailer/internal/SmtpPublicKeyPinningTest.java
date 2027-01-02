package org.simplejavamail.mailer.internal;

import jakarta.mail.Session;
import jakarta.mail.Provider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.PublicKeyPinningStatus;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import testutil.smtp.ScriptedSmtpServer;
import testutil.smtp.SmtpConversation;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSocketFactory;
import java.net.Socket;
import java.io.IOException;
import javax.net.ssl.SSLPeerUnverifiedException;
import java.nio.charset.StandardCharsets;
import java.util.function.BiFunction;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.acceptMessage;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.finishConnection;
import static testutil.smtp.SmtpTestTls.testKeyStore;
import static testutil.smtp.SmtpTestTls.tlsContext;

@Timeout(30)
class SmtpPublicKeyPinningTest {
    private static final String PROPERTY = "simplejavamail.smtp.tls.publickeypins";
    // Independently computed from the SubjectPublicKeyInfo in smtp_test_server.jks using OpenSSL.
    private static final String CURRENT = "sha256/PbY9nxBE0ZWy589mZrWaQyVVpWCiu5hDuCPXSiKZIgk=";
    private static final String OTHER = "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    @ParameterizedTest
    @EnumSource(value = TransportStrategy.class, names = {"SMTP_TLS", "SMTPS"})
    void trustedRelayWithAnUnapprovedKeyStopsBeforeLogin(TransportStrategy strategy) throws Exception {
        SimpleJavaMail mail = configured(OTHER);
        try (var server = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, strategy);
            peer.expectClosed();
        }); Mailer mailer = builder(mail, strategy, server.port()).buildMailer()) {
            Throwable failure = catchThrowable(() -> mailer.sync().sendMail(invoice(mail)));
            assertThat(failure).isInstanceOf(ConnectionSetupFailure.class)
                    .hasMessageContaining("public key").hasMessageContaining("pin")
                    .hasRootCauseInstanceOf(SSLPeerUnverifiedException.class)
                    .hasStackTraceContaining("public key").hasStackTraceContaining("pin");
            assertThat(failure).hasMessageNotContaining(CURRENT).hasMessageNotContaining(OTHER);
        }
    }

    @ParameterizedTest
    @EnumSource(value = TransportStrategy.class, names = {"SMTP_TLS", "SMTPS"})
    void approvedKeyAllowsLoginAndSubmission(TransportStrategy strategy) throws Exception {
        SimpleJavaMail mail = configured(OTHER + ";" + CURRENT);
        try (var server = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, strategy);
            if (strategy != SMTP_TLS) {
                peer.reply(SmtpConversation.GREETING);
            }
            peer.expect("EHLO probe.example.test");
            peer.reply("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            finishConnection(peer);
        }); Mailer mailer = builder(mail, strategy, server.port()).buildMailer()) {
            assertThat(mailer.sync().sendMail(invoice(mail)).getStatus()).isEqualTo(ACCEPTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"MATCHED", "MISMATCHED", "NOT_CONFIGURED"})
    void probesDescribeTheLeafKeyAndTheApplicationVetoIndependently(String expected) throws Exception {
        SimpleJavaMail mail = expected.equals("NOT_CONFIGURED") ? SimpleJavaMail.withConfig(ConfigLoader.builder().load())
                : configured(expected.equals("MISMATCHED") ? OTHER : CURRENT);
        AtomicInteger calls = new AtomicInteger();
        Properties verifier = new Properties();
        verifier.put("mail.smtp.ssl.hostnameverifier", (HostnameVerifier) (host, tls) -> calls.incrementAndGet() == 1);
        try (var server = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, SMTP_TLS);
            if (expected.equals("MISMATCHED")) {
                peer.expectClosed();
            } else {
                peer.expect("EHLO probe.example.test");
                peer.reply("250 localhost");
                peer.quit();
            }
        }); Mailer mailer = builder(mail, SMTP_TLS, server.port()).withProperties(verifier).buildMailer()) {
            var report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isEqualTo(!expected.equals("MISMATCHED"));
            if (expected.equals("MISMATCHED")) {
                assertThat(report.getFailureDescription()).contains("public key", "pin").doesNotContain(CURRENT, OTHER);
            }
            var details = report.getTlsDetails().orElseThrow();
            assertThat(details.getServerPublicKeyPin()).isEqualTo(CURRENT);
            assertThat(details.getPublicKeyPinningStatus().name()).isEqualTo(expected);
            assertThat(details.getCustomHostnameVerifierAccepted()).isTrue();
            assertThat(report.toString()).contains(CURRENT, expected).doesNotContain(OTHER);
            assertThat(calls).hasValue(1);
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void sendsAndBothProbesUseTheSameMutualTlsIdentity(boolean supplied, boolean pipeline) throws Exception {
        var mail = configured(CURRENT);
        var context = tlsContext(testKeyStore());
        var engines = new AtomicInteger();
        var clientFactory = org.mockito.Mockito.spy(context.getSocketFactory());
        var settings = SMTP_TLS.generateProperties();
        settings.setProperty("mail.smtp.pipelining", Boolean.toString(pipeline));
        settings.setProperty("mail.smtp.usesocketchannels", Boolean.toString(pipeline));
        settings.setProperty("mail.smtp.localhost", "probe.example.test");
        settings.put("mail.smtp.ssl.engineFactory", (BiFunction<String, Integer, SSLEngine>) (host, port) -> {
            engines.incrementAndGet();
            return context.createSSLEngine(host, port);
        });
        var operations = new AtomicInteger();
        // testConnection and send share one lease. Both probes own fresh connections.
        try (var server = new ScriptedSmtpServer(3, peer -> {
            peer.greet(SmtpConversation.PLAIN_EHLO);
            peer.expect("STARTTLS");
            peer.reply("220 begin TLS");
            var negotiated = peer.upgradeToTls(context, true);
            assertThat(negotiated.getPeerCertificates()[0]).isEqualTo(testKeyStore().getCertificate("smtp-test-server"));
            peer.expect("EHLO probe.example.test");
            peer.reply("250 localhost");
            int operation = operations.incrementAndGet();
            if (operation == 3) {
                peer.expect("MAIL FROM:<sender@example.test>");
                peer.reply("250 OK");
                peer.expect("RCPT TO:<buyer@example.test>");
                peer.reply("250 accepted");
                peer.expect("RSET");
                peer.reply("250 reset");
            } else if (operation == 1) {
                acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            }
            finishConnection(peer);
        })) {
            settings.setProperty("mail.smtp.host", "localhost");
            settings.setProperty("mail.smtp.port", Integer.toString(server.port()));
            settings.put("mail.smtp.ssl.socketFactory", clientFactory);
            var builder = supplied ? mail.mailerBuilder(Session.getInstance(settings))
                    : mail.mailerBuilder().withTransportStrategy(SMTP_TLS).withSMTPServer("localhost", server.port())
                            .withProperties(settings);
            try (Mailer sender = builder.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build())
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                    .withConnectionConfig(ConnectionConfig.builder().withSessionTimeout(Duration.ofSeconds(5)).build()).buildMailer()) {
                sender.sync().testConnection();
                var connection = sender.sync().probe().connection();
                assertThat(connection.isSuccessful()).as(connection.toString()).isTrue();
                var recipients = sender.sync().probe().recipients(invoice(mail));
                assertThat(recipients.isSuccessful()).as(recipients.toString()).isTrue();
                assertThat(sender.sync().sendMail(invoice(mail)).getStatus()).isEqualTo(ACCEPTED);
            }
            assertThat(operations).hasValue(3);
            // The managed provider's duplex capability depends on the transport version.
            // A supplied Angus Session is an independent control for both the engine and socket paths.
            if (supplied || !pipeline) { assertThat(engines).hasValue(pipeline ? 3 : 0); }
            else { assertThat(engines.get()).isIn(0, 3); }
            org.mockito.Mockito.verify(clientFactory, org.mockito.Mockito.times(3 - engines.get()))
                    .createSocket(any(Socket.class), eq("localhost"), anyInt(), eq(true));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stockAngusChecksTheKeyOnAnActualPipeliningEngine(boolean match) throws Exception {
        SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        var context = tlsContext(testKeyStore());
        AtomicInteger engines = new AtomicInteger();
        try (var server = new ScriptedSmtpServer(2, peer -> {
            negotiate(peer, SMTP_TLS);
            if (match) {
                peer.expect("EHLO probe.example.test");
                peer.reply("250 localhost");
                peer.quit();
            } else {
                peer.expectClosed();
            }
        })) {
            Properties settings = SMTP_TLS.generateProperties();
            settings.setProperty("mail.smtp.pipelining", "true");
            settings.setProperty("mail.smtp.localhost", "probe.example.test");
            settings.setProperty("mail.smtp.host", "localhost");
            settings.setProperty("mail.smtp.port", Integer.toString(server.port()));
            settings.put("mail.smtp.ssl.engineFactory", (BiFunction<String, Integer, SSLEngine>) (host, port) -> {
                engines.incrementAndGet();
                return context.createSSLEngine(host, port);
            });
            try (Mailer mailer = mail.mailerBuilder(Session.getInstance(settings))
                    .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(match ? CURRENT : OTHER).build()).buildMailer()) {
                Throwable failure = catchThrowable(() -> mailer.sync().testConnection());
                assertThat(engines).hasValue(1);
                if (match) { assertThat(failure).isNull(); }
                else { assertThat(failure).hasRootCauseInstanceOf(SSLPeerUnverifiedException.class); }
                var report = mailer.sync().probe().connection();
                assertThat(engines).hasValue(2);
                assertThat(report.isSuccessful()).isEqualTo(match);
                assertThat(report.getTlsDetails().orElseThrow().getServerPublicKeyPin()).isEqualTo(CURRENT);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aMismatchRequiresCertificatePermissionAndTheOtherRelayChecksItsOwnPins(boolean permitted) throws Exception {
        AtomicInteger alternatives = new AtomicInteger();
        SimpleJavaMail primary = configured(OTHER);
        try (var first = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, SMTP_TLS);
            peer.expectClosed();
        }); var second = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> {
            alternatives.incrementAndGet();
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            finishConnection(peer);
        }); Mailer alternative = builder(configured(CURRENT), SMTP_TLS, second.port()).buildMailer();
             Mailer mailer = builder(primary, SMTP_TLS, first.port()).withFailoverMailer(alternative,
                     FailoverPolicy.builder().withFailoverOnCertificateVerificationFailure(permitted).build()).buildMailer()) {
            if (permitted) {
                assertThat(mailer.sync().sendMail(invoice(primary)).getStatus()).isEqualTo(ACCEPTED);
                assertThat(alternatives).hasValue(1);
            } else {
                assertThat(catchThrowable(() -> mailer.sync().sendMail(invoice(primary)))).hasRootCauseInstanceOf(SSLPeerUnverifiedException.class);
                assertThat(alternatives).hasValue(0);
            }
        }
    }

    @Test
    void aCachedMismatchStillRequiresEachCallersCertificatePermission() throws Exception {
        var sender = configured(OTHER);
        var handshakes = new AtomicInteger();
        var permitted = FailoverPolicy.builder().withFailoverOnCertificateVerificationFailure(true)
                .withPrimaryRecheckInterval(Duration.ofHours(1)).build();
        var strict = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build();
        try (var primary = new ScriptedSmtpServer(1, peer -> {
            handshakes.incrementAndGet();
            peer.upgradeToTls();
            peer.expectClosed();
        }); var secondary = new ScriptedSmtpServer(1, peer -> {
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            finishConnection(peer);
        }); Mailer other = builder(configured(CURRENT), SMTP_TLS, secondary.port()).buildMailer();
             Mailer mailer = builder(sender, TransportStrategy.SMTPS, primary.port())
                     .withFailoverMailer(other, permitted).buildMailer()) {
            assertThat(mailer.sync().sendMail(invoice(sender)).getStatus()).isEqualTo(ACCEPTED);
            var incidents = ((MailerImpl) mailer).connectionObserver().recovery();
            assertThat(incidents.eligibility(permitted).maySkip()).isTrue();
            assertThat(incidents.eligibility(strict).maySkip()).isFalse();
            assertThatThrownBy(() -> incidents.requireBypassPermission(strict))
                    .isInstanceOf(MailerException.class).hasMessageContaining("earlier failure");
            assertThat(mailer.sync().sendMail(invoice(sender)).getStatus()).isEqualTo(ACCEPTED);
            assertThat(handshakes).hasValue(1);
        }
    }

    @Test
    void aPinnedImplicitFactoryCannotOpenEitherRelayWhenFallbackCouldHideRejection() throws Exception {
        var primary = configured(OTHER);
        var attempts = new AtomicInteger();
        try (var first = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> attempts.incrementAndGet());
             var second = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> attempts.incrementAndGet());
             Mailer alternative = builder(configured(CURRENT), SMTP_TLS, second.port()).buildMailer()) {
            var rejected = builder(primary, TransportStrategy.SMTPS, first.port())
                    .withProperty("mail.smtps.socketFactory.fallback", "true")
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(1).withMaxSize(1).build())
                    .withFailoverMailer(alternative, FailoverPolicy.builder().build());
            assertThatThrownBy(() -> {
                try (Mailer unexpected = rejected.buildMailer()) { unexpected.sync().sendMail(invoice(primary)); }
            }).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mail.smtps.socketFactory.fallback");
        }
        assertThat(attempts).hasValue(0);
    }

    @ParameterizedTest
    @CsvSource({"true,protocols,clone", "true,ciphersuites,clone", "false,protocols,clone", "false,ciphersuites,clone",
            "true,protocols,observer", "false,protocols,observer", "true,ciphersuites,observer", "false,ciphersuites,observer",
            "true,protocols,discard", "false,protocols,throw", "true,protocols,throw", "false,protocols,discard"})
    void bothProbesRejectALostTlsRestrictionBeforeOpeningAnotherConnection(boolean pinned, String restriction, String stage) throws Exception {
        var visits = new AtomicInteger();
        var context = tlsContext(testKeyStore());
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (var relay = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> {
            visits.incrementAndGet();
            try {
                peer.upgradeToTls(context, false);
            } catch (IOException incompatible) {
                return; // The fixture only speaks TLS 1.2.
            }
            peer.greet("250 localhost");
            peer.quit();
        })) {
            var key = "mail.smtps.ssl." + restriction;
            var settings = new Properties() {
                boolean armed;
                @Override public Object clone() {
                    var copy = (Properties) super.clone();
                    if (armed && "clone".equals(stage)) { copy.remove(key); }
                    return copy;
                }

                @Override public Object put(Object name, Object value) {
                    if (armed && "mail.smtps.ssl.hostnameverifier".equals(name)) {
                        if ("observer".equals(stage)) { remove(key); }
                        if ("discard".equals(stage)) { return get(name); }
                        if ("throw".equals(stage)) {
                            super.put(name, value);
                            throw new IllegalStateException("local write failed");
                        }
                    }
                    return super.put(name, value);
                }
            };
            settings.putAll(TransportStrategy.SMTPS.generateProperties());
            settings.setProperty("mail.smtps.host", "localhost");
            settings.setProperty("mail.smtps.port", Integer.toString(relay.port()));
            settings.setProperty("mail.smtps.socketFactory.fallback", "false");
            settings.setProperty("mail.smtps.localhost", "probe.example.test");
            settings.put("mail.smtps.ssl.socketFactory", context.getSocketFactory());
            settings.setProperty(key, "protocols".equals(restriction) ? "TLSv1.3" : "TLS_AES_256_GCM_SHA384");
            var builder = mail.mailerBuilder(Session.getInstance(settings));
            if (pinned) { builder.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()); }
            try (Mailer sender = builder.buildMailer()) {
                assertThatThrownBy(() -> sender.sync().testConnection()).isInstanceOf(Exception.class);
                assertThatThrownBy(() -> sender.sync().sendMail(invoice(mail))).isInstanceOf(Exception.class);
                var faithful = sender.sync().probe().connection();
                assertThat(faithful.isSuccessful()).isFalse();
                assertThat(faithful.getFailurePhase()).isNotEqualTo(SmtpConnectionPhase.SETUP);
                assertThat(visits).hasValue(3);
                settings.armed = true;
                var connection = sender.sync().probe().connection();
                assertThat(connection.getFailurePhase()).as(connection.toString()).isEqualTo(SmtpConnectionPhase.SETUP);
                var recipients = sender.async().probe().recipients(invoice(mail)).get();
                assertThat(recipients.getConnectionReport().getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
                assertThat(recipients.getRecipientResults()).singleElement().satisfies(recipient -> {
                    assertThat(recipient.getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
                    assertThat(recipient.getRcptResponse()).isEmpty();
                });
                assertThat(recipients.getSenderResponse()).isEmpty();
                assertThat(visits).hasValue(3);
                settings.armed = false;
                assertThat(sender.sync().probe().connection().getFailurePhase()).isEqualTo(faithful.getFailurePhase());
                assertThat(visits).hasValue(4);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void copiedEndpointUsesMailWideHostAndNumericPortValue(boolean pinned) throws Exception {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        var context = tlsContext(testKeyStore());
        var visits = new AtomicInteger();
        try (var relay = new ScriptedSmtpServer(StandardCharsets.US_ASCII, peer -> {
            visits.incrementAndGet();
            peer.upgradeToTls(context);
            peer.greet("250 localhost");
            String command = peer.readLine();
            if (command.startsWith("MAIL FROM:")) {
                peer.reply("250 OK");
                peer.expect("RCPT TO:<buyer@example.test>");
                peer.reply("250 OK");
                peer.expect("RSET");
                peer.reply("250 OK");
                command = peer.readLine();
            }
            assertThat(command).isEqualTo("QUIT");
            peer.reply("221 bye");
        })) {
            var settings = new Properties() {
                boolean drop;
                boolean rebox;
                @Override public Object clone() {
                    Properties copy = (Properties) super.clone();
                    if (drop) { copy.remove("mail.host"); }
                    if (rebox) { copy.put("mail.smtps.port", Integer.valueOf(relay.port())); }
                    return copy;
                }
            };
            settings.putAll(TransportStrategy.SMTPS.generateProperties());
            settings.setProperty("mail.host", "127.0.0.2");
            settings.setProperty("mail.smtps.localhost", "probe.example.test");
            settings.put("mail.smtps.port", relay.port());
            settings.put("mail.smtps.ssl.socketFactory", context.getSocketFactory());
            settings.setProperty("mail.smtps.socketFactory.fallback", "false");
            var builder = mail.mailerBuilder(Session.getInstance(settings));
            if (pinned) { builder.withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()); }
            try (Mailer sender = builder.buildMailer()) {
                settings.drop = true;
                var connection = sender.sync().probe().connection();
                var sample = sender.async().probe().recipients(invoice(mail)).get();
                assertThat(connection.getFailurePhase()).as(connection.toString()).isEqualTo(SmtpConnectionPhase.SETUP);
                assertThat(sample.getConnectionReport().getFailurePhase()).isEqualTo(SmtpConnectionPhase.SETUP);
                assertThat(sample.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
                assertThat(visits).hasValue(0);
                // The protocol host wins. The clone may omit the unused fallback and rebox the same port.
                settings.setProperty("mail.smtps.host", "localhost");
                settings.rebox = true;
                assertThat(sender.sync().probe().connection().isSuccessful()).isTrue();
                assertThat(sender.sync().probe().recipients(invoice(mail)).isSuccessful()).isTrue();
                assertThat(visits).hasValue(2);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"smtp", "smtps"})
    void unsupportedProtocolProviderPairStaysOffline(String protocol) throws Exception {
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        var settings = new Properties();
        settings.setProperty("mail.transport.protocol", protocol);
        settings.setProperty("mail." + protocol + ".host", "localhost");
        settings.setProperty("mail." + protocol + ".port", "0");
        var session = Session.getInstance(settings);
        String other = "smtp".equals(protocol) ? "SMTPSSLTransport" : "SMTPTransport";
        var provider = new Provider(Provider.Type.TRANSPORT, protocol, "org.eclipse.angus.mail.smtp." + other, "fixture", "1");
        session.addProvider(provider);
        session.setProvider(provider);
        try (Mailer sender = mail.mailerBuilder(session).buildMailer()) {
            assertThat(sender.sync().probe().connection().isSupported()).isFalse();
            var results = sender.sync().probe().recipients(invoice(mail));
            assertThat(results.getConnectionReport().isSupported()).isFalse();
            assertThat(results.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void theStockAngusFactoryRetainsItsEngineAndTrustSettings() throws Exception {
        var settings = SMTP_TLS.generateProperties();
        settings.setProperty("mail.smtp.host", "localhost");
        settings.setProperty("mail.smtp.pipelining", "true");
        var factory = new org.eclipse.angus.mail.util.MailSSLSocketFactory();
        var trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        trust.init(testKeyStore());
        factory.setTrustManagers(trust.getTrustManagers());
        settings.put("mail.smtp.ssl.socketFactory", factory);
        settings.setProperty("mail.smtp.localhost", "probe.example.test");
        try (var server = new ScriptedSmtpServer(2, peer -> {
            peer.startTls("250 localhost");
            peer.quit();
        })) {
            settings.setProperty("mail.smtp.port", Integer.toString(server.port()));
            try (Mailer mailer = configured(CURRENT).mailerBuilder(Session.getInstance(settings))
                    .withTlsConfig(TlsConfig.builder().withServerPublicKeyPins(CURRENT).build()).buildMailer()) {
                assertThat(mailer.getSession().getProperties().get("mail.smtp.ssl.socketFactory")).isSameAs(factory);
                mailer.sync().testConnection();
                assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
            }
        }
    }

    @Test
    void aVerifierCanStillVetoAnApprovedKey() throws Exception {
        Properties settings = new Properties();
        AtomicInteger called = new AtomicInteger();
        settings.put("mail.smtp.ssl.hostnameverifier", (HostnameVerifier) (host, session) -> {
            called.incrementAndGet();
            return false;
        });
        try (var server = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, SMTP_TLS);
            peer.expectClosed();
        }); Mailer mailer = builder(configured(CURRENT), SMTP_TLS, server.port()).withProperties(settings).buildMailer()) {
            var report = mailer.async().probe().withAuthentication().connection().get();
            assertThat(report.isSuccessful()).isFalse();
            var tls = report.getTlsDetails().orElseThrow();
            assertThat(tls.getServerPublicKeyPin()).isEqualTo(CURRENT);
            assertThat(tls.getPublicKeyPinningStatus()).isEqualTo(PublicKeyPinningStatus.UNAVAILABLE);
            assertThat(tls.getCustomHostnameVerifierAccepted()).isFalse();
            assertThat(called).hasValue(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCustomTlsFactoryMustReturnATlsSocket(boolean suppliedSession) throws Exception {
        SSLSocketFactory application = mock(SSLSocketFactory.class);
        Socket ordinary = mock(Socket.class);
        Socket connected = mock(Socket.class);
        when(application.createSocket(any(Socket.class), eq("localhost"), anyInt(), eq(true))).thenReturn(ordinary);
        var mail = configured(CURRENT);
        var properties = SMTP_TLS.generateProperties();
        properties.setProperty("mail.smtp.host", "localhost");
        properties.put("mail.smtp.ssl.socketFactory", application);
        var tls = TlsConfig.builder().withServerPublicKeyPins(CURRENT);
        try (Mailer pinned = suppliedSession ? mail.mailerBuilder(Session.getInstance(properties)).withTlsConfig(tls.build()).buildMailer()
                : mail.mailerBuilder().withSMTPServer("localhost", 587).withTransportStrategy(SMTP_TLS)
                        .withTlsConfig(tls.withCustomSSLFactoryInstance(application).build()).buildMailer()) {
            var installed = (SSLSocketFactory) pinned.getSession().getProperties().get("mail.smtp.ssl.socketFactory");
            assertThatThrownBy(() -> installed.createSocket(connected, "localhost", 587, true))
                    .isInstanceOf(IOException.class).hasMessageContaining("TLS socket");
            org.mockito.Mockito.verify(ordinary).close();
        }
        assertThat(properties.get("mail.smtp.ssl.socketFactory")).isSameAs(application);
    }

    @Test
    void allRoutesKeepTheirOwnPinEvidenceWhenCheckingRecipients() throws Exception {
        SimpleJavaMail mail = configured(OTHER);
        try (var first = new ScriptedSmtpServer(1, peer -> {
            negotiate(peer, SMTP_TLS);
            peer.expectClosed();
        }); var second = new ScriptedSmtpServer(1, peer -> {
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            peer.expect("MAIL FROM:<sender@example.test>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.test>");
            peer.reply("250 accepted");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer alternative = builder(configured(CURRENT), SMTP_TLS, second.port()).buildMailer();
             Mailer mailer = builder(mail, SMTP_TLS, first.port()).withFailoverMailer(alternative, FailoverPolicy.builder().build()).buildMailer()) {
            var routes = mailer.sync().probe().withAuthentication().allRoutes().recipients(invoice(mail)).getRoutes();
            assertThat(routes).hasSize(2);
            var rejected = routes.get(0).getResult().orElseThrow();
            var accepted = routes.get(1).getResult().orElseThrow();
            assertThat(rejected.isSuccessful()).isFalse();
            assertThat(rejected.toString()).contains("MISMATCHED", CURRENT).doesNotContain(OTHER);
            assertThat(accepted.isSuccessful()).isTrue();
            assertThat(accepted.toString()).contains("MATCHED", CURRENT);
        }
    }

    @Test
    void poolBorrowsDoNotRepeatTheCheck() throws Exception {
        var mail = configured(CURRENT);
        AtomicInteger checks = new AtomicInteger();
        var properties = new Properties();
        properties.put("mail.smtp.ssl.hostnameverifier", (HostnameVerifier) (host, tls) -> checks.incrementAndGet() == 1);
        try (var server = new ScriptedSmtpServer(1, peer -> {
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.authenticate();
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
            finishConnection(peer);
        }); Mailer mailer = builder(mail, SMTP_TLS, server.port()).withProperties(properties).buildMailer()) {
            assertThat(mailer.sync().sendMail(invoice(mail)).getStatus()).isEqualTo(ACCEPTED);
            assertThat(mailer.sync().sendMail(invoice(mail)).getStatus()).isEqualTo(ACCEPTED);
            assertThat(checks).hasValue(1);
        }
    }

    @Test
    void anHttpTunnelKeepsTheRelayAsTheTlsPeer() throws Exception {
        try (var proxy = new ScriptedSmtpServer(1, peer -> {
            peer.expect("CONNECT localhost:2525 HTTP/1.1");
            peer.expect("Host: localhost:2525");
            peer.expect("Proxy-Connection: keep-alive");
            peer.expect("");
            peer.reply("HTTP/1.1 200 Connection established\r\n");
            negotiate(peer, SMTP_TLS);
            peer.expect("EHLO probe.example.test");
            peer.reply("250 localhost");
            peer.quit();
        }); Mailer mailer = builder(configured(CURRENT), SMTP_TLS, 2525)
                .withProperty("mail.smtp.proxy.host", "127.0.0.1")
                .withProperty("mail.smtp.proxy.port", Integer.toString(proxy.port())).buildMailer()) {
            var report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getTlsDetails().orElseThrow().getPublicKeyPinningStatus()).isEqualTo(PublicKeyPinningStatus.MATCHED);
        }
    }

    @Test
    void clusterMembersAtOneHostEachUseTheirOwnLockedKeys() throws Exception {
        var pool = ConnectionPoolConfig.builder().withMaxSize(1).withCoreSize(0)
                .withClusterKey(java.util.UUID.randomUUID())
                .withLoadBalancingStrategy(org.simplejavamail.api.mailer.config.LoadBalancingStrategy.ROUND_ROBIN).build();
        var primary = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(ServerPublicKeyPinConfigurationTest.LOCK, CURRENT)).load());
        var member = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(ServerPublicKeyPinConfigurationTest.LOCK, OTHER)).load());
        var visits = new AtomicInteger();
        try (var relay = new ScriptedSmtpServer(2, peer -> {
            negotiate(peer, SMTP_TLS);
            if (visits.incrementAndGet() == 1) {
                peer.expect("EHLO probe.example.test");
                peer.reply("250-localhost\r\n250 AUTH LOGIN");
                peer.authenticate();
                acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
                finishConnection(peer);
            } else {
                peer.expectClosed();
            }
        }); Mailer a = builder(primary, SMTP_TLS, relay.port()).withConnectionPoolConfig(pool).buildMailer();
             Mailer b = builder(member, SMTP_TLS, relay.port()).withConnectionPoolConfig(pool).buildMailer()) {
            assertThat(a.sync().sendMail(invoice(primary)).getStatus()).isEqualTo(ACCEPTED);
            assertThatThrownBy(() -> a.sync().sendMail(invoice(primary))).hasMessageContaining("public key");
            assertThat(visits).hasValue(2);
        }
    }

    @Test
    void rejectedLoginDoesNotLoseEvidenceOfTheSuccessfulKeyCheck() throws Exception {
        try (var server = new ScriptedSmtpServer(1, peer -> {
            peer.startTls("250-localhost\r\n250 AUTH LOGIN");
            peer.expect("AUTH LOGIN");
            peer.reply("535 5.7.8 incorrect credentials");
            peer.expectClosed();
        }); Mailer mailer = builder(configured(CURRENT), SMTP_TLS, server.port()).buildMailer()) {
            var report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getTlsDetails().orElseThrow().getPublicKeyPinningStatus()).isEqualTo(PublicKeyPinningStatus.MATCHED);
        }
    }

    private static void negotiate(SmtpConversation peer, TransportStrategy strategy) throws Exception {
        if (strategy == SMTP_TLS) {
            peer.greet(SmtpConversation.PLAIN_EHLO);
            peer.expect("STARTTLS");
            peer.reply("220 begin TLS");
        }
        peer.upgradeToTls();
    }

    static SimpleJavaMail configured(String pins) {
        return SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(PROPERTY, pins)).load());
    }

    static MailerRegularBuilder<?> builder(SimpleJavaMail mail, TransportStrategy strategy, int port) throws Exception {
        return mail.mailerBuilder().withSMTPServer("localhost", port, "sender", "fixture")
                .withTransportStrategy(strategy)
                .withProperty("mail.host", "localhost")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withSessionTimeout(Duration.ofSeconds(4)).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build())
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(tlsContext(testKeyStore()).getSocketFactory()).build());
    }

    static Email invoice(SimpleJavaMail mail) {
        return mail.emailBuilder().startingBlank().fixingMessageId("<invoice@example.test>").from("sender@example.test").to("buyer@example.test")
                .withPlainText("Invoice enclosed").buildEmail();
    }
}
