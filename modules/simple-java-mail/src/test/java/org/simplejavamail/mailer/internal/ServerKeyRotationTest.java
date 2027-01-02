package org.simplejavamail.mailer.internal;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.ScriptedSmtpServer;
import testutil.smtp.SmtpConversation;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Properties;
import java.util.Date;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.api.mailer.MailSubmissionStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.PublicKeyPinningStatus.MATCHED;
import static org.simplejavamail.api.mailer.PublicKeyPinningStatus.MISMATCHED;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.mailer.internal.ServerPublicKeyPinConfigurationTest.CURRENT;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.acceptMessage;
import static org.simplejavamail.mailer.internal.SmtpDsnCharacterizationTest.finishConnection;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.builder;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.configured;
import static org.simplejavamail.mailer.internal.SmtpPublicKeyPinningTest.invoice;
import static testutil.smtp.SmtpTestTls.testKeyStore;
import static testutil.smtp.SmtpTestTls.tlsContext;

/** Exercise real renewal and rotation on localhost without changing the JVM trust store. */
@Timeout(30)
class ServerKeyRotationTest {
    private static final char[] PASSWORD = "changeit".toCharArray();
    private static KeyPair original;
    private static KeyPair replacement;
    private static String next;

    @BeforeAll
    static void keys() throws Exception {
        KeyStore fixture = testKeyStore();
        original = new KeyPair(fixture.getCertificate("smtp-test-server").getPublicKey(),
                (PrivateKey) fixture.getKey("smtp-test-server", PASSWORD));
        replacement = KeyPairGenerator.getInstance("RSA").generateKeyPair();
        // Compute before issuing the certificate or observing a probe, independently of the library helper.
        next = "sha256/" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(replacement.getPublic().getEncoded()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"renewed", "overlap", "retired"})
    void verifyTheNegotiatedLeafAcrossRotation(String step) throws Exception {
        boolean renewed = step.equals("renewed");
        boolean allowed = !step.equals("retired");
        KeyStore identity = issue("localhost", renewed ? original : replacement);
        SSLContext relay = serverContext(identity);
        String approved = step.equals("overlap") ? CURRENT + ";" + next : CURRENT;
        try (var server = new ScriptedSmtpServer(1, peer -> {
            beginUpgrade(peer);
            peer.upgradeToTls(relay);
            if (allowed) {
                peer.expect("EHLO probe.example.test");
                peer.reply("250 localhost");
                peer.quit();
            } else {
                peer.expectClosed();
            }
        }); Mailer mailer = builder(configured(approved), SMTP_TLS, server.port())
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(tlsContext(identity).getSocketFactory()).build()).buildMailer()) {
            var report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isEqualTo(allowed);
            var tls = report.getTlsDetails().orElseThrow();
            assertThat(tls.getServerPublicKeyPin()).isEqualTo(renewed ? CURRENT : next);
            assertThat(tls.getPublicKeyPinningStatus()).isEqualTo(allowed ? MATCHED : MISMATCHED);
            assertThat(tls.getCustomHostnameVerifierAccepted()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void approvingTheKeyDoesNotGrantTrustOrPermitTheWrongHost(boolean trusted) throws Exception {
        KeyStore identity = issue(trusted ? "other.example.test" : "localhost", replacement);
        SSLContext relay = serverContext(identity);
        try (var server = new ScriptedSmtpServer(1, peer -> {
            beginUpgrade(peer);
            assertThatThrownBy(() -> peer.upgradeToTls(relay)).isInstanceOf(IOException.class);
        }); Mailer mailer = builder(configured(next), SMTP_TLS, server.port())
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(tlsContext(trusted ? identity : testKeyStore()).getSocketFactory())
                        .withServerPublicKeysFromCertificates((X509Certificate) identity.getCertificate("relay")).build()).buildMailer()) {
            var report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isStartTlsAttempted()).isTrue();
            assertThat(report.getTlsDetails()).isEmpty();
        }
    }

    @Test
    void drainingOwnersKeepTheirPinsAndTheNextOwnerRechecksTheSameHost() throws Exception {
        var old = configured(CURRENT);
        CountDownLatch handshake = new CountDownLatch(1);
        CountDownLatch continueHandshake = new CountDownLatch(1);
        AtomicInteger connections = new AtomicInteger();
        try (var server = new ScriptedSmtpServer(2, peer -> {
            beginUpgrade(peer);
            if (connections.incrementAndGet() == 1) {
                handshake.countDown();
                assertThat(continueHandshake.await(5, TimeUnit.SECONDS)).isTrue();
                peer.upgradeToTls();
                peer.expect("EHLO probe.example.test");
                peer.reply("250-localhost\r\n250 AUTH LOGIN");
                peer.authenticate();
                acceptMessage(peer, "MAIL FROM:<sender@example.test>", "", "buyer@example.test");
                finishConnection(peer);
            } else {
                peer.upgradeToTls();
                peer.expectClosed();
            }
        }); Mailer previous = builder(old, SMTP_TLS, server.port()).buildMailer()) {
            var send = previous.async().sendMail(invoice(old));
            assertThat(handshake.await(5, TimeUnit.SECONDS)).isTrue();
            var closing = previous.closeAsync();
            try (Mailer rotated = builder(configured(next), SMTP_TLS, server.port()).buildMailer()) {
                var report = rotated.sync().probe().connection();
                assertThat(report.getTlsDetails().orElseThrow().getPublicKeyPinningStatus()).isEqualTo(MISMATCHED);
                assertThat(closing).isNotDone();
            } finally {
                continueHandshake.countDown();
            }
            assertThat(send.getCompletion().get(15, TimeUnit.SECONDS).getStatus()).isEqualTo(ACCEPTED);
            closing.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void retryRejectsANewUnapprovedKeyAndRetainsTheRefusalReceipt() throws Exception {
        KeyStore changed = issue("localhost", replacement);
        SSLContext relay = serverContext(changed);
        KeyStore trust = testKeyStore();
        trust.setCertificateEntry("replacement", changed.getCertificate("relay"));
        var mail = configured(CURRENT);
        AtomicInteger connections = new AtomicInteger();
        try (var server = new RecordingSmtpServer((peer, connection) -> {
            beginUpgrade(peer);
            if (connections.incrementAndGet() == 1) {
                peer.upgradeToTls();
                peer.expect("EHLO probe.example.test");
                peer.reply("250-localhost\r\n250 AUTH LOGIN");
                peer.authenticate();
                connection.acceptMessages(peer, "451 Please retry");
            } else {
                peer.upgradeToTls(relay);
                peer.expectClosed();
            }
        }); Mailer mailer = builder(mail, SMTP_TLS, server.port())
                .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance(tlsContext(trust).getSocketFactory()).build())
                .withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(2).withRetryDelay(Duration.ofMillis(1)).build())
                .buildMailer()) {
            assertThatThrownBy(() -> mailer.sync().sendMail(invoice(mail))).isInstanceOfSatisfying(ConnectionSetupFailure.class, failure -> {
                assertThat(failure).hasMessageContaining("public key");
                assertThat(failure.getSubmissionReceipt().orElseThrow().getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
            });
            assertThat(connections).hasValue(2);
            assertThat(server.messages()).hasSize(1);
        }
    }

    @Test
    void backgroundWarmupChecksTheRelayKeyBeforeLogin() throws Exception {
        CountDownLatch stopped = new CountDownLatch(1);
        try (var server = new ScriptedSmtpServer(java.nio.charset.StandardCharsets.US_ASCII, peer -> {
            beginUpgrade(peer);
            peer.upgradeToTls();
            peer.expectClosed();
            stopped.countDown();
        }); Mailer unused = builder(configured(next), SMTP_TLS, server.port())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(1).withMaxSize(1).build()).buildMailer()) {
            assertThat(stopped.await(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aResumedMutualTlsSessionStillChecksTheNewOwnersPins() throws Exception {
        SSLContext relay = tlsContext(testKeyStore());
        SSLSocketFactory client = tlsContext(testKeyStore()).getSocketFactory();
        var sessionIds = new ArrayList<byte[]>();
        var callbacks = new Properties();
        callbacks.put("mail.smtp.ssl.hostnameverifier", (HostnameVerifier) (host, tls) -> {
            sessionIds.add(tls.getId());
            return true;
        });
        AtomicInteger connections = new AtomicInteger();
        try (var server = new ScriptedSmtpServer(2, peer -> {
            beginUpgrade(peer);
            var session = peer.upgradeToTls(relay, true);
            assertThat(session.getPeerCertificates()).isNotEmpty();
            if (connections.incrementAndGet() == 1) {
                peer.expect("EHLO probe.example.test");
                peer.reply("250 localhost");
                peer.quit();
            } else {
                peer.expectClosed();
            }
        })) {
            var tls = TlsConfig.builder().withCustomSSLFactoryInstance(client).build();
            try (Mailer first = builder(configured(CURRENT), SMTP_TLS, server.port()).withTlsConfig(tls).withProperties(callbacks).buildMailer()) {
                assertThat(first.sync().probe().connection().isSuccessful()).isTrue();
            }
            try (Mailer second = builder(configured(next), SMTP_TLS, server.port()).withTlsConfig(tls).withProperties(callbacks).buildMailer()) {
                var report = second.sync().probe().connection();
                assertThat(report.isSuccessful()).isFalse();
                assertThat(report.getTlsDetails().orElseThrow().getPublicKeyPinningStatus()).isEqualTo(MISMATCHED);
            }
        }
        assertThat(sessionIds).hasSize(2);
        assertThat(sessionIds.get(0)).isNotEmpty().isEqualTo(sessionIds.get(1));
    }

    private static void beginUpgrade(SmtpConversation peer) throws IOException {
        peer.greet(SmtpConversation.PLAIN_EHLO);
        peer.expect("STARTTLS");
        peer.reply("220 begin TLS");
    }

    private static KeyStore issue(String hostname, KeyPair key) throws Exception {
        var name = new X500Name("CN=" + hostname);
        var certificate = new JcaX509v3CertificateBuilder(name, BigInteger.valueOf(2027),
                Date.from(Instant.parse("2026-01-01T00:00:00Z")), Date.from(Instant.parse("2050-01-01T00:00:00Z")), name, key.getPublic())
                .build(new JcaContentSignerBuilder("SHA256withRSA").build(key.getPrivate()));
        KeyStore identity = KeyStore.getInstance("JKS");
        identity.load(null, null);
        identity.setKeyEntry("relay", key.getPrivate(), PASSWORD,
                new X509Certificate[]{new JcaX509CertificateConverter().getCertificate(certificate)});
        return identity;
    }

    private static SSLContext serverContext(KeyStore identity) throws Exception {
        var keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(identity, PASSWORD);
        var context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, null);
        return context;
    }
}
