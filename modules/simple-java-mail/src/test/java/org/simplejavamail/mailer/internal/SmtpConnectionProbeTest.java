package org.simplejavamail.mailer.internal;

import jakarta.mail.Authenticator;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.URLName;
import org.bbottema.javasocksproxyserver.RunningSocksServer;
import org.bbottema.javasocksproxyserver.SyncSocksServer;
import org.bbottema.javasocksproxyserver.auth.UsernamePasswordAuthenticator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Recipient;
import org.simplejavamail.api.email.SmtpDeliveryEnvelope;
import org.simplejavamail.api.email.config.DeliveryStatusNotification;
import org.simplejavamail.api.email.config.SmtpDeliveryOptions;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.SmtpProbeReports;
import org.subethamail.wiser.Wiser;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.SmtpConversation;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.net.ServerSocketFactory;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.simplejavamail.mailer.internal.SmtpCapabilityProbeCharacterizationTest.session;
import static org.simplejavamail.mailer.internal.SmtpCapabilityProbeCharacterizationTest.tlsContext;

/** Exercises the actual Mailer API, not the characterization subclass. Every endpoint is local and no email is submitted. */
@Timeout(30)
class SmtpConnectionProbeTest {
    private static final String PLAIN = "250-localhost\r\n250-SIZE 1024\r\n250 AUTH LOGIN";
    private static final String SECURE = "250-localhost\r\n250-SIZE 4096\r\n250-DSN\r\n250 AUTH LOGIN";
    private static final String PROXY_USERNAME = "proxy-user";
    private static final String PROXY_PASSWORD = "proxy-secret";
    private static final AtomicInteger CLASS_VERIFIER_CALLS = new AtomicInteger();

    @Test
    void realParserPreservesDuplicatesAndUnknownExtensionsAndSkipsMalformedLines() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250-size 100\r\n250-SIZE 200\r\n250-\r\n250-X-UNKNOWN one two\r\n250 DSN");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server))
                .withTransportModeLoggingOnly(true).buildMailer()) {
            assertThat(mailer.getOperationalConfig().isTransportModeLoggingOnly()).isTrue();
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isTrue();
            assertThat(report.getBeforeTls().orElseThrow().getExtensions().get("SIZE")).containsExactly("100", "200");
            assertThat(report.getBeforeTls().orElseThrow().getExtensions().get("X-UNKNOWN")).containsExactly("one two");
            assertThat(report.getBeforeTls().orElseThrow().getMaximumMessageSize()).isNull();
            assertThat(report.getWarnings()).contains("An invalid EHLO extension line was ignored.");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void endpointDefaultsMatchAngusIncludingInheritedImplicitTls(final boolean implicitTls) {
        final Properties defaults = new Properties();
        defaults.setProperty("mail.transport.protocol", "smtp");
        defaults.setProperty("mail.smtp.ssl.enable", Boolean.toString(implicitTls));
        final Properties properties = new Properties(defaults);
        final Session session = Session.getInstance(properties);
        assertThat(SmtpProbeReports.begin(session, false).completedAt(Instant.now()).build().getPort()).isEqualTo(implicitTls ? 465 : 25);
        properties.setProperty("mail.smtp.port", "-1");
        assertThat(SmtpProbeReports.begin(session, false).completedAt(Instant.now()).build().getPort()).isEqualTo(implicitTls ? 465 : 25);
        properties.put("mail.smtp.port", 12345);
        assertThat(SmtpProbeReports.begin(session, false).completedAt(Instant.now()).build().getPort()).isEqualTo(12345);
        properties.put("mail.smtp.ssl.enable", Boolean.FALSE);
        properties.remove("mail.smtp.port");
        assertThat(SmtpProbeReports.begin(session, false).completedAt(Instant.now()).build().getPort()).isEqualTo(25);
    }

    @ParameterizedTest
    @ValueSource(ints = {4096, 70000})
    void aLongExtensionIsOnlyOmittedWhenTheAggregateBudgetIsExceeded(final int parameterLength) throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250-X-UNKNOWN " + "x".repeat(parameterLength) + "\r\n250 DSN");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isTrue();
            if (parameterLength == 4096) {
                assertThat(report.getEffectiveCapabilities().orElseThrow().getExtensions().get("X-UNKNOWN"))
                        .containsExactly("x".repeat(parameterLength));
                assertThat(report.getWarnings()).isEmpty();
            } else {
                assertThat(report.getEffectiveCapabilities()).isEmpty();
                assertThat(report.getWarnings()).singleElement().asString().contains("64 KiB");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,true"})
    void loggingOnlyRegularBuilderRetainsTheEndpointAndCredentialsForExplicitProbes(final boolean async, final boolean authenticate) throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            if (authenticate) {
                peer.authenticate();
            }
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTransportModeLoggingOnly(true).withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).buildMailer()) {
            final SmtpConnectionReport report = async ? (authenticate ? mailer.async().probe().withAuthentication() : mailer.async().probe()).connection().get(10, SECONDS)
                    : (authenticate ? mailer.sync().probe().withAuthentication() : mailer.sync().probe()).connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getHost()).isEqualTo("localhost");
            assertThat(report.getPort()).isEqualTo(server.port());
            assertThat(report.isAuthenticated()).isEqualTo(authenticate);
            assertThat(mailer.getServerConfig().getHost()).isEqualTo("localhost");
            assertThat(mailer.getServerConfig().getPort()).isEqualTo(server.port());
            assertThat(mailer.getSession().getProperty("mail.smtp.port")).isEqualTo(Integer.toString(server.port()));
            assertThat(mailer.getOperationalConfig().isTransportModeLoggingOnly()).isTrue();
            assertThat(report.toString()).doesNotContain("probe-user", "probe-secret");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void callerVerifierCanRejectTlsWhetherSuppliedAsAnObjectOrClass(final boolean byClass) throws Exception {
        CLASS_VERIFIER_CALLS.set(0);
        final Session session = session(true);
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        if (byClass) {
            session.getProperties().setProperty("mail.smtp.ssl.hostnameverifier.class", RejectingHostnameVerifier.class.getName());
        } else {
            session.getProperties().put("mail.smtp.ssl.hostnameverifier", new RejectingHostnameVerifier());
        }
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250 STARTTLS");
            peer.expect("STARTTLS");
            peer.reply("220 begin TLS");
            peer.upgradeToTls();
            peer.expectClosed();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.STARTTLS);
            assertThat(report.isStartTlsCompleted()).isFalse();
            assertThat(CLASS_VERIFIER_CALLS).hasValue(1);
            if (byClass) {
                assertThat(report.getTlsDetails()).isEmpty();
            } else {
                assertThat(report.getTlsDetails().orElseThrow().getCustomHostnameVerifierAccepted()).isEqualTo(false);
            }
        }
    }

    @Test
    void untrustedCertificateStillFailsWithTheMetadataObserverInstalled() throws Exception {
        final Session session = session(false);
        final KeyStore trust = KeyStore.getInstance("JKS");
        trust.load(null, null);
        session.getProperties().put("mail.smtp.ssl.socketFactory", tlsContext(trust).getSocketFactory());
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250 STARTTLS");
            peer.expect("STARTTLS");
            peer.reply("220 begin TLS");
            assertThatThrownBy(peer::upgradeToTls).isInstanceOf(IOException.class);
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.STARTTLS);
            assertThat(report.getAfterTls()).isEmpty();
            assertThat(report.isTlsActive()).isFalse();
        }
    }

    @Test
    void nativeEndpointIdentificationStillRejectsAMismatchedPeerName() throws Exception {
        final Session session = session(true);
        final SSLSocketFactory trusted = (SSLSocketFactory) session.getProperties().get("mail.smtp.ssl.socketFactory");
        final SSLSocketFactory mismatchedPeer = mock(SSLSocketFactory.class);
        when(mismatchedPeer.createSocket(any(Socket.class), anyString(), anyInt(), anyBoolean()))
                .thenAnswer(call -> trusted.createSocket(call.getArgument(0), "not-localhost.invalid", call.getArgument(2), call.getArgument(3)));
        session.getProperties().put("mail.smtp.ssl.socketFactory", mismatchedPeer);
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250 STARTTLS");
            peer.expect("STARTTLS");
            peer.reply("220 begin TLS");
            assertThatThrownBy(peer::upgradeToTls).isInstanceOf(IOException.class);
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.STARTTLS);
            assertThat(report.isStartTlsCompleted()).isFalse();
            assertThat(report.getTlsDetails()).isEmpty();
            verify(mismatchedPeer).createSocket(any(Socket.class), anyString(), anyInt(), anyBoolean());
        }
    }

    @Test
    void aLaterProbeCannotChangeAnEarlierSnapshot() throws Exception {
        final Session session = session(false);
        final AtomicInteger observations = new AtomicInteger();
        session.getProperties().setProperty("mail.mime.allowutf8", "true");
        try (Peer first = new Peer(false, peer -> { peer.greet(PLAIN); peer.quit(); });
             Peer second = new Peer(false, peer -> { peer.greet(SECURE); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, first))
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> observations.incrementAndGet()).build()).buildMailer()) {
            final Properties before = (Properties) session.getProperties().clone();
            final Provider provider = session.getProvider("smtp");
            final SmtpConnectionReport earlier = mailer.sync().probe().connection();
            assertThat(earlier.isSuccessful()).as(earlier.toString()).isTrue();
            assertThat(earlier.getGreeting()).isEqualTo("220 localhost capability test peer");
            assertThat(earlier.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize()).isEqualTo(1024);
            assertThat(earlier.getBeforeTls()).isPresent();
            assertThat(earlier.getAfterTls()).isEmpty();
            assertThat(earlier.getAuthenticationMechanism()).isNull();
            assertThat(earlier.getWarnings()).isEmpty();
            assertThat(earlier.isAuthenticated()).isFalse();
            assertThat(earlier.getCompletedAt()).isAfterOrEqualTo(earlier.getStartedAt());
            assertThat(session.getProperties()).isEqualTo(before);
            assertThat(session.getProvider("smtp")).isSameAs(provider);
            assertThat(observations).hasValue(0);

            atEndpoint(session, second);
            final Properties beforeSecondProbe = (Properties) session.getProperties().clone();
            final SmtpConnectionReport later = mailer.sync().probe().connection();
            assertThat(later.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize()).isEqualTo(4096);
            assertThat(earlier.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize()).isEqualTo(1024);
            assertThat(earlier.getBeforeTls().orElseThrow().supports("DSN")).isFalse();
            assertThat(session.getProperties()).isEqualTo(beforeSecondProbe);
            assertThat(session.getProvider("smtp")).isSameAs(provider);
            assertThat(observations).hasValue(0);
        }
    }

    /** Public constructor is required by Angus's configured hostname-verifier class hook. */
    public static final class RejectingHostnameVerifier implements HostnameVerifier {
        public RejectingHostnameVerifier() {
        }

        @Override
        public boolean verify(final String host, final SSLSession session) {
            CLASS_VERIFIER_CALLS.incrementAndGet();
            return false;
        }
    }

    @Test
    void asyncProbeDoesNotChangeTheSessionOrNotifySendObservers() throws Exception {
        final Session session = session(false);
        final AtomicInteger observations = new AtomicInteger();
        session.getProperties().setProperty("mail.mime.allowutf8", "true");
        try (Peer server = new Peer(false, peer -> { peer.greet(PLAIN); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server))
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> observations.incrementAndGet()).build()).buildMailer()) {
            final Properties before = (Properties) session.getProperties().clone();
            final Provider provider = session.getProvider("smtp");
            final SmtpConnectionReport report = mailer.async().probe().connection().get(10, SECONDS);
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getGreeting()).isEqualTo("220 localhost capability test peer");
            assertThat(report.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize()).isEqualTo(1024);
            assertThat(report.getBeforeTls()).isPresent();
            assertThat(report.getAfterTls()).isEmpty();
            assertThat(report.getAuthenticationMechanism()).isNull();
            assertThat(report.getWarnings()).isEmpty();
            assertThat(report.isAuthenticated()).isFalse();
            assertThat(report.getCompletedAt()).isAfterOrEqualTo(report.getStartedAt());
            assertThat(session.getProperties()).isEqualTo(before);
            assertThat(session.getProvider("smtp")).isSameAs(provider);
            assertThat(observations).hasValue(0);
        }
    }

    @Test
    void authenticationIsOptInEvenWithAnAuthenticatorAndCachedCredentials() throws Exception {
        final AtomicInteger requested = new AtomicInteger();
        final Session session = Session.getInstance(session(false).getProperties(), new Authenticator() {
            @Override protected PasswordAuthentication getPasswordAuthentication() {
                requested.incrementAndGet();
                return new PasswordAuthentication("probe-user", "probe-secret");
            }
        });
        session.getProperties().setProperty("mail.smtp.auth", "true");
        session.getProperties().setProperty("mail.smtp.user", "probe-user");
        final URLName cacheKey = new URLName("smtp", "localhost", -1, null, "probe-user", null);
        session.setPasswordAuthentication(cacheKey, new PasswordAuthentication("probe-user", "cached-secret"));
        try (Peer server = new Peer(false, peer -> { peer.greet(PLAIN); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
            assertThat(requested).hasValue(0);
            assertThat(session.getPasswordAuthentication(cacheKey).getPassword()).isEqualTo("cached-secret");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void explicitAuthenticationUsesSessionAuthenticatorOrItsCache(final boolean cached) throws Exception {
        final AtomicInteger requested = new AtomicInteger();
        final Session session = Session.getInstance(session(false).getProperties(), new Authenticator() {
            @Override protected PasswordAuthentication getPasswordAuthentication() {
                requested.incrementAndGet();
                return new PasswordAuthentication("probe-user", "probe-secret");
            }
        });
        session.getProperties().setProperty("mail.smtp.user", "probe-user");
        if (cached) {
            session.setPasswordAuthentication(new URLName("smtp", "localhost", -1, null, "probe-user", null),
                    new PasswordAuthentication("probe-user", "probe-secret"));
        }
        try (Peer server = new Peer(false, peer -> { peer.greet(PLAIN); peer.authenticate(); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.isAuthenticationRequested()).isTrue();
            assertThat(report.isAuthenticated()).isTrue();
            assertThat(report.getAuthenticationMechanism()).isEqualTo("LOGIN");
            assertThat(requested).hasValue(cached ? 0 : 1);
            // Match the authentication exchange, not digits that can also occur in the random port or elapsed time.
            assertThat(report.toString()).doesNotContain("probe-user", "probe-secret",
                    Base64.getEncoder().encodeToString("probe-user".getBytes(StandardCharsets.UTF_8)),
                    Base64.getEncoder().encodeToString("probe-secret".getBytes(StandardCharsets.UTF_8)),
                    "334 VXNlcm5hbWU6", "334 UGFzc3dvcmQ6", "235 authenticated");
        }
    }

    @Test
    void regularBuilderPasswordReachesTheAuthenticatedProbe() throws Exception {
        try (Peer server = new Peer(false, peer -> { peer.greet(PLAIN); peer.authenticate(); peer.quit(); });
             Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                     .withProperty("mail.smtp.localhost", "probe.example.test").withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).buildMailer()) {
            assertThat(mailer.sync().probe().withAuthentication().connection().isAuthenticated()).isTrue();
        }
    }

    @Test
    void noAuthDoesNotResolveOAuth2TokenProvider() throws Exception {
        final AtomicInteger tokenRequests = new AtomicInteger();
        try (Peer server = new Peer(false, peer -> { peer.startTls(SECURE); peer.quit(); });
             Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user")
                     .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                         tokenRequests.incrementAndGet();
                         return "secret-oauth-token";
                     }).withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance((SSLSocketFactory) session(true).getProperties().get("mail.smtp.ssl.socketFactory")).build())
                     .withProperty("mail.smtp.localhost", "probe.example.test")
                     .buildMailer()) {
            assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
            assertThat(tokenRequests).hasValue(0);
        }
    }

    @Test
    void explicitAuthenticationUsesTheNormalOAuth2TokenProviderWithoutRetainingTheExchange() throws Exception {
        final AtomicInteger tokenRequests = new AtomicInteger();
        final String initialResponse = Base64.getEncoder().encodeToString(
                "user=probe-user\u0001auth=Bearer secret-oauth-token\u0001\u0001".getBytes(StandardCharsets.UTF_8));
        try (Peer server = new Peer(false, peer -> {
            peer.startTls("250-localhost\r\n250 AUTH XOAUTH2");
            peer.expect("AUTH XOAUTH2 " + initialResponse);
            peer.reply("235 authenticated");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user")
                .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                    tokenRequests.incrementAndGet();
                    return "secret-oauth-token";
                }).withTlsConfig(TlsConfig.builder().withCustomSSLFactoryInstance((SSLSocketFactory) session(true).getProperties().get("mail.smtp.ssl.socketFactory")).build())
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.isAuthenticated()).isTrue();
            assertThat(report.getAuthenticationMechanism()).isEqualTo("XOAUTH2");
            assertThat(mailer.getTransportStrategy()).isEqualTo(TransportStrategy.SMTP_OAUTH2);
            assertThat(tokenRequests).hasValue(1);
            // Match the authentication reply, not digits that can also occur in the random port or elapsed time.
            assertThat(report.toString()).doesNotContain("probe-user", "secret-oauth-token", initialResponse, "235 authenticated",
                    "Configured strategy:", "SMTP_OAUTH2");
        }
    }

    @Test
    void tokenResolutionFailureIsSafeAndPrecedesAnyNetworkConnection() throws Exception {
        try (Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", 1, "probe-user")
                .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                    throw new IllegalStateException("credential-service leaked secret-token");
                }).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
            assertThat(report.getGreeting()).isNull();
            assertThat(report.toString()).doesNotContain("credential-service", "secret-token");
        }
    }

    @Test
    void incompatibleAuthMechanismsAreAnAuthenticationFailureEvenWithoutAnAuthCommand() throws Exception {
        try (Peer server = new Peer(false, peer -> { peer.greet("250-localhost\r\n250 AUTH X-NOT-SUPPORTED"); peer.expectClosed(); });
             Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                     .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).withProperty("mail.smtp.localhost", "probe.example.test").buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
            assertThat(report.getAuthenticationMechanism()).isNull();
            assertThat(report.getBeforeTls()).isPresent();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 35000})
    void diagnosticBudgetAcceptsManyShortLinesAndDoesNotInventMissingCapabilities(final int sizeLines) throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n" + "250-SIZE 100\r\n".repeat(sizeLines) + "250 DSN");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isTrue();
            if (sizeLines == 400) {
                assertThat(report.getEffectiveCapabilities().orElseThrow().supports("DSN")).isTrue();
                assertThat(report.getWarnings()).isEmpty();
            } else {
                assertThat(report.getEffectiveCapabilities()).isEmpty();
                assertThat(report.getWarnings()).singleElement().asString().contains("64 KiB");
            }
        }
    }

    @ParameterizedTest
    // Cover a direct HELO in plaintext and fallback from rejected EHLO over implicit TLS.
    @CsvSource({"true, false", "false, true"})
    void heloFallbackAndExplicitlyDisabledEhloLeaveCapabilitiesUnknown(final boolean disableEhlo, final boolean implicitTls) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.ehlo", Boolean.toString(!disableEhlo));
        session.getProperties().setProperty("mail.smtp.ssl.enable", Boolean.toString(implicitTls));
        if (implicitTls) {
            session.getProperties().setProperty("mail.smtp.ssl.trust", "*"); // Ordering only; strict identity/trust failures have separate tests.
        }
        try (Peer server = new Peer(implicitTls, peer -> {
            if (disableEhlo) {
                peer.reply("220 localhost capability test peer");
            } else {
                peer.greet("500 EHLO not supported");
            }
            peer.expect("HELO probe.example.test");
            peer.reply("250 localhost");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getBeforeTls()).isEmpty();
            assertThat(report.getEffectiveCapabilities()).isEmpty();
            assertThat(report.isTlsActive()).isEqualTo(implicitTls);
            assertThat(report.getWarnings()).anySatisfy(warning -> assertThat(warning).contains("HELO instead of EHLO"));
        }
    }

    @Test
    void cleanupFailureRetainsNegotiatedFactsBeforeTheAsyncFutureCompletes() throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.timeout", "500");
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("QUIT");
            peer.expectClosed();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.async().probe().connection().get(5, SECONDS);
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isConnected()).isTrue();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.CLOSE);
            assertThat(report.getEffectiveCapabilities().orElseThrow().supports("SIZE")).isTrue();
        }
    }

    @Test
    void missingAuthAdvertisementDoesNotBecomeAnAuthenticationSuccess() throws Exception {
        try (Peer server = new Peer(false, peer -> { peer.greet("250-localhost\r\n250 SIZE 100"); peer.quit(); });
             Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                     .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).withProperty("mail.smtp.localhost", "probe.example.test").buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isConnected()).isTrue();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isAuthenticated()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
        }
    }

    @Test
    void failedAuthenticationDoesNotLeakTheServersFailureText() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("AUTH LOGIN");
            peer.reply("535 refused probe-user probe-secret bearer-token");
            peer.expectClosed();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).withProperty("mail.smtp.localhost", "probe.example.test").buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().withAuthentication().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.AUTHENTICATION);
            assertThat(report.getBeforeTls()).isPresent();
            assertThat(report.toString()).doesNotContain("probe-secret", "probe-user", "bearer-token", "535 refused");
        }
    }

    @Test
    void successfulTlsRecordsBothSnapshotsAndMetadataWithoutReplacingCallerVerifier() throws Exception {
        final Session session = session(true);
        final AtomicInteger verifications = new AtomicInteger();
        final HostnameVerifier verifier = (host, tls) -> { verifications.incrementAndGet(); return true; };
        session.getProperties().put("mail.smtp.ssl.hostnameverifier", verifier);
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        try (Peer server = new Peer(false, peer -> { peer.startTls(SECURE); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.isStartTlsCompleted()).isTrue();
            assertThat(report.getBeforeTls().orElseThrow().getMaximumMessageSize()).isEqualTo(1024);
            assertThat(report.getEffectiveCapabilities().orElseThrow().getMaximumMessageSize()).isEqualTo(4096);
            assertThat(report.getTlsDetails().orElseThrow().getProtocol()).startsWith("TLS");
            assertThat(report.getTlsDetails().orElseThrow().getCustomHostnameVerifierAccepted()).isEqualTo(true);
            assertThat(verifications).hasValue(1);
            assertThat(session.getProperties().get("mail.smtp.ssl.hostnameverifier")).isSameAs(verifier);
        }
    }

    @Test
    void rejectedPostTlsEhloCannotReusePreTlsFactsOrAuthenticate() throws Exception {
        final Session session = session(true);
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        try (Peer server = new Peer(false, peer -> { peer.startTls("500 EHLO refused"); peer.expectClosed(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isStartTlsCompleted()).isTrue();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.EHLO);
            assertThat(report.getBeforeTls()).isPresent();
            assertThat(report.getAfterTls()).isEmpty();
            assertThat(report.getEffectiveCapabilities()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void absentOrRefusedRequiredStartTlsPreservesEarlierFacts(final boolean offered) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.starttls.required", "true");
        try (Peer server = new Peer(false, peer -> {
            peer.greet(offered ? "250-localhost\r\n250 STARTTLS" : PLAIN);
            if (offered) { peer.expect("STARTTLS"); peer.reply("454 unavailable"); }
            peer.expectClosed();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.STARTTLS);
            assertThat(report.getBeforeTls()).isPresent();
            assertThat(report.isStartTlsCompleted()).isFalse();
        }
    }

    @Test
    void implicitTlsHasNoPlaintextSnapshot() throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.ssl.enable", "true");
        session.getProperties().setProperty("mail.smtp.ssl.trust", "*"); // Ordering test; accommodates local TLS-inspecting mail shields.
        try (Peer server = new Peer(true, peer -> { peer.greet(SECURE); peer.quit(); });
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getBeforeTls()).isEmpty();
            assertThat(report.getAfterTls()).isPresent();
            assertThat(report.isStartTlsAttempted()).isFalse();
            assertThat(report.isTlsActive()).isTrue();
        }
    }

    @Test
    void aStalledGreetingReturnsATimeoutReportAndCloses() throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.timeout", "500");
        try (Peer server = new Peer(false, SmtpConversation::expectClosed);
             Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.GREETING);
            assertThat(report.getFailureDescription()).contains("timed out");
        }
    }

    @Test
    void customMailerAndUnsupportedProviderAreNotInvoked() throws Exception {
        try (Mailer mailer = factory().mailerBuilder().withCustomMailer(mock(CustomMailer.class)).buildMailer()) {
            assertThat(mailer.sync().probe().connection().isSupported()).isFalse();
            final var report = mailer.sync().probe().recipients(List.of(factory().recipientBuilder().to("ops@example.org")));
            assertThat(report.getConnectionReport().isSupported()).isFalse();
            assertThat(report.toString()).contains("CustomMailer").doesNotContain("ops@example.org");
        }
        final Session session = session(false);
        final Provider provider = new Provider(Provider.Type.TRANSPORT, "smtp", "not.a.real.Provider", "test", null);
        session.addProvider(provider);
        session.setProvider(provider);
        try (Mailer mailer = factory().mailerBuilder(session).buildMailer()) {
            final SmtpConnectionReport report = mailer.sync().probe().connection();
            assertThat(report.isSupported()).isFalse();
            assertThat(report.getFailureDescription()).contains("not.a.real.Provider");
        }
    }

    @Test
    void executorRejectionCompletesFutureExceptionallyWithoutOpeningAConnection() throws Exception {
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        executor.shutdown();
        try (Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", 25).withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            assertThatThrownBy(() -> mailer.async().probe().connection().get(2, SECONDS))
                    .hasCauseInstanceOf(MailSendRejectedException.class)
                    .hasRootCauseInstanceOf(RejectedExecutionException.class);
        }
    }

    @Test
    void closingAdmissionDoesNotWaitForAnActiveProbeOnABorrowedExecutor() throws Exception {
        final var connected = new CompletableFuture<Void>();
        final var finish = new CompletableFuture<Void>();
        final var executor = Executors.newSingleThreadExecutor();
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.timeout", "10000");
        try (Peer server = new Peer(false, peer -> {
            connected.complete(null);
            finish.get(5, SECONDS);
            peer.greet(PLAIN);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server))
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            final var probe = mailer.async().probe().connection();
            final CompletableFuture<Void> closing;
            try {
                connected.get(5, SECONDS);
                closing = CompletableFuture.supplyAsync(mailer::closeAsync).get(2, SECONDS);
                assertThat(closing).isNotDone();
                assertThatThrownBy(mailer.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
            } finally {
                finish.complete(null);
            }
            assertThat(probe.get(5, SECONDS).isSuccessful()).isTrue();
            closing.get(5, SECONDS);
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void aClosedMailerRejectsProbesBeforeTheyCanQueueOnABusyApplicationExecutor() throws Exception {
        final var executor = Executors.newSingleThreadExecutor();
        final var release = new CompletableFuture<Void>();
        executor.execute(release::join);
        try (Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", 25)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build()).buildMailer()) {
            mailer.close();
            final var probe = mailer.async().probe().connection();
            assertThat(probe).as("shut down Mailer should have refused the probe before scheduling").isCompletedExceptionally();
            assertThatThrownBy(probe::join).hasCauseInstanceOf(IllegalStateException.class);
        } finally {
            release.complete(null);
            executor.shutdown();
            assertThat(executor.awaitTermination(5, SECONDS)).isTrue();
        }
    }

    @Test
    void aClosedMailerRejectsNewProbes() throws Exception {
        final Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", 25).buildMailer();
        mailer.close();
        assertThatThrownBy(mailer.sync().probe()::connection).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> mailer.async().probe().connection().get(2, SECONDS))
                .hasCauseInstanceOf(IllegalStateException.class).hasRootCauseMessage(
                          "This Mailer is shutting down. Build a new Mailer before probing another connection.");
    }

    @Test
    void probeDoesNotWaitForOrDisturbALeasedPoolSizeOneConnection() throws Exception {
        final Wiser server = Wiser.port(0);
        server.start();
        // The bound checks pool isolation, not reverse DNS for Angus's automatically chosen EHLO name.
        try (Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.getServer().getPortAllocated())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).withClaimTimeout(Duration.ofMillis(500)).build())
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("localhost").build()).buildMailer()) {
            final LifecycleDelegatingTransport lease = ModuleLoader.loadBatchModule().acquireTransport(
                    mailer.getOperationalConfig().getClusterKey(), mailer.getSession(), true, null);
            try {
                final SmtpConnectionReport report = mailer.async().probe().connection().get(5, SECONDS);
                assertThat(report.isSuccessful()).as(report.toString()).isTrue();
                assertThat(lease.getTransport().isConnected()).isTrue();
            } finally {
                lease.signalTransportUsed();
            }
            assertThat(server.getMessages()).isEmpty();
        } finally {
            server.stop();
        }
    }

    @Test
    void probeHonorsAnonymousSocksProxyConfiguration() throws Exception {
        final RunningSocksServer proxy = new SyncSocksServer().startServer(0);
        try (Peer server = new Peer(false, peer -> { peer.greet(PLAIN); peer.quit(); });
             Mailer mailer = factory().mailerBuilder().withProxyConfig(SocksProxyConfig.builder().withHost("localhost").withPort(proxy.getPort()).build())
                     .withSMTPServer("localhost", server.port()).withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                     .withProperty("mail.smtp.localhost", "probe.example.test").buildMailer()) {
            assertThat(mailer.sync().probe().connection().isSuccessful()).isTrue();
        } finally {
            proxy.stop();
        }
    }

    @ParameterizedTest(name = "async={0}, SMTP authentication={1}")
    @CsvSource({"false, true", "true, false"})
    void probeAuthenticatesWithSocksProxyIndependentlyOfSmtpAuthentication(final boolean asynchronous, final boolean authenticateSmtp) throws Exception {
        final AtomicInteger proxyAuthenticationAttempts = new AtomicInteger();
        final RunningSocksServer proxy = startAuthenticatedProxy(proxyAuthenticationAttempts);
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            if (authenticateSmtp) {
                peer.authenticate();
            }
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withProxyConfig(SocksProxyConfig.builder().withHost("localhost").withPort(proxy.getPort()).withUsername(PROXY_USERNAME).withPassword(PROXY_PASSWORD).build())
                .withSMTPServer("localhost", server.port(), "probe-user", "probe-secret").withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                .withConnectionConfig(ConnectionConfig.builder().withSessionTimeout(Duration.ofMillis(2000)).build()).withProperty("mail.smtp.localhost", "probe.example.test").buildMailer()) {
            final SmtpConnectionReport report = asynchronous ? (authenticateSmtp ? mailer.async().probe().withAuthentication() : mailer.async().probe()).connection().get(5, SECONDS)
                    : (authenticateSmtp ? mailer.sync().probe().withAuthentication() : mailer.sync().probe()).connection();

            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(proxyAuthenticationAttempts).hasValue(1);
            assertThat(report.isAuthenticationRequested()).isEqualTo(authenticateSmtp);
            assertThat(report.isAuthenticated()).isEqualTo(authenticateSmtp);
            assertThat(report.toString()).doesNotContain(PROXY_USERNAME, PROXY_PASSWORD, "probe-user", "probe-secret");
        } finally {
            proxy.stop();
        }
    }

    @ParameterizedTest(name = "async={0}, proxy credentials={1}/{2}")
    @CsvSource({"false, wrong-user, proxy-secret", "true, proxy-user, wrong-secret"})
    void probeRejectsInvalidSocksProxyCredentialsBeforeReachingSmtp(final boolean asynchronous, final String username, final String password) throws Exception {
        final AtomicInteger proxyAuthenticationAttempts = new AtomicInteger();
        final RunningSocksServer proxy = startAuthenticatedProxy(proxyAuthenticationAttempts);
        try (ServerSocket smtpEndpoint = new ServerSocket(0, 1, InetAddress.getByName("localhost"));
             Mailer mailer = factory().mailerBuilder().withProxyConfig(SocksProxyConfig.builder().withHost("localhost").withPort(proxy.getPort()).withUsername(username).withPassword(password).build())
                     .withSMTPServer("localhost", smtpEndpoint.getLocalPort()).withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                     .withConnectionConfig(ConnectionConfig.builder().withSessionTimeout(Duration.ofMillis(2000)).build()).buildMailer()) {
            final SmtpConnectionReport report = asynchronous ? mailer.async().probe().connection().get(5, SECONDS)
                    : mailer.sync().probe().connection();

            assertThat(proxyAuthenticationAttempts).hasValue(1);
            assertThat(report.isSupported()).isTrue();
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isConnected()).isFalse();
            assertThat(report.getFailurePhase()).isEqualTo(SmtpConnectionPhase.CONNECT);
            assertThat(report.getGreeting()).isNull();
            assertThat(report.getEffectiveCapabilities()).isEmpty();
            assertThat(report.toString()).doesNotContain(PROXY_USERNAME, PROXY_PASSWORD, username, password);
            assertNoSmtpConnection(smtpEndpoint);
        } finally {
            proxy.stop();
        }
    }

    @Test
    void probeChecksTheGovernedEmailWithoutUploadingOrDisclosingMailboxDataInLogs() throws Exception {
        final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder()
                .withMap(Map.of("simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load());
        final var invoice = company.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org")
                .withAttachment("invoice.pdf", new jakarta.mail.util.ByteArrayDataSource(new byte[0], "application/pdf") {
                    @Override public java.io.InputStream getInputStream() { throw new AssertionError("read attachment"); }
                }).buildEmail();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.authenticate();
            peer.expect("MAIL FROM:<orders@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 2.1.5 buyer@example.org");
            peer.expect("RCPT TO:<archive@example.org>");
            peer.reply("550 5.7.1 private refusal from the server");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = company.mailerBuilder().withSMTPServer("localhost", server.port(), "probe-user", "probe-secret")
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTransportModeLoggingOnly(true).withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).buildMailer()) {
            final var result = mailer.sync().probe().withAuthentication().recipients(invoice);
            assertThat(result.getConnectionReport().isAuthenticated()).isTrue();
            assertThat(result.getEnvelopeSender()).isEqualTo("orders@example.org");
            assertThat(result.isComplete()).isTrue();
            assertThat(result.areAllRecipientsAccepted()).isFalse();
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getRecipientResults()).extracting(r -> r.getRcptStatus())
                    .containsExactly(SmtpRecipientStatus.ACCEPTED, SmtpRecipientStatus.PERMANENTLY_REJECTED);
            assertThat(result.getRecipientResults().get(1).getRcptResponse().orElseThrow().getReturnCode()).isEqualTo(550);
            assertThat(result.toString()).contains("5.7.1").doesNotContain("@", "private refusal", "probe-secret");
        }
    }

    @Test
    void aRejectedQuitCannotTurnAcceptedRecipientRepliesIntoASuccessfulCheck() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.expect("QUIT");
            peer.reply("500 cleanup failed");
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var result = mailer.sync().probe().withEnvelopeSender("returns@example.org")
                    .recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            assertThat(result.isComplete()).isTrue();
            assertThat(result.areAllRecipientsAccepted()).isTrue();
            assertThat(result.getConnectionReport().getFailurePhase()).isEqualTo(SmtpConnectionPhase.CLOSE);
            assertThat(result.isSuccessful()).isFalse();
        }
    }

    @ParameterizedTest
    @CsvSource({"HDRS, FAILURE", "hdrs, 'delay,SUCCESS'"})
    void sessionDefaultsAndFixedEnvelopeIdAreUsedWhenTheDraftHasNoFromHeader(final String returned, final String notify) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.from", "returns@example.org");
        session.getProperties().setProperty("mail.smtp.dsn.notify", notify);
        session.getProperties().setProperty("mail.smtp.dsn.ret", returned);
        try (Peer server = new Peer(false, peer -> {
            peer.greet(SECURE);
            peer.expect("MAIL FROM:<returns@example.org> RET=" + returned + " ENVID=order+2B42");
            peer.reply("250 OK");
            // An ordinary caller-owned Angus transport cannot add an automatic ORCPT.
            peer.expect("RCPT TO:<buyer@example.org> NOTIFY=" + notify);
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var draft = factory().emailBuilder().startingBlank().to("buyer@example.org")
                    .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().fixingEnvelopeId("order+42").build()).buildEmail();
            final var result = mailer.sync().probe().recipients(draft);
            assertThat(result.isSuccessful()).as(result.getFailureDescription()).isTrue();
            assertThat(result.toString()).doesNotContain("order", "@");
        }
    }

    @ParameterizedTest
    @CsvSource({"mail.smtp.from, <returns@example.org>", "mail.from, Returns <returns@example.org>"})
    void probeUsesTheSameConfiguredReturnMailboxAsAngus(final String property, final String value) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty(property, value);
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var result = mailer.sync().probe().recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            assertThat(result.getEnvelopeSender()).isEqualTo("returns@example.org");
            assertThat(result.isSuccessful()).isTrue();
        }
    }

    @ParameterizedTest
    @CsvSource({"mail.smtp.submitter, café, SMTPUTF8", "mail.smtp.mailextension, ENVID=other, ENVID",
            "mail.smtp.mailextension, X-OPAQUE=secret, mailextension",
            "mail.smtp.dsn.ret, HEADERS_ONLY, dsn.ret", "mail.smtp.dsn.notify, SUCCESS;FAILURE, dsn.notify"})
    void incompatibleEnvelopeSettingsStopBeforeMail(final String property, final String value, final String explanation) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty(property, value);
        try (Peer server = new Peer(false, peer -> {
            peer.greet(SECURE);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var draft = factory().emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org")
                    .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().fixingEnvelopeId("order+42").build()).buildEmail();
            final var result = mailer.sync().probe().recipients(draft);
            assertThat(result.getConnectionReport().isSuccessful()).isTrue();
            assertThat(result.getFailureDescription()).contains(explanation).doesNotContain(value);
            assertThat(result.getSenderResponse()).isEmpty();
            assertThat(result.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @ParameterizedTest
    @CsvSource({"agent+42, false, AUTH=agent+2B42", "café, true, SMTPUTF8 AUTH=caf+C3+A9"})
    void probeIncludesTheConfiguredSubmitterWhenTheRelaySupportsAuth(final String submitter, final boolean utf8,
            final String parameters) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.smtp.submitter", submitter);
        session.getProperties().setProperty("mail.mime.allowutf8", Boolean.toString(utf8));
        try (Peer server = new Peer(false, peer -> {
            peer.greet(utf8 ? "250-localhost\r\n250-SMTPUTF8\r\n250 AUTH LOGIN" : PLAIN);
            peer.expect("MAIL FROM:<orders@example.org> " + parameters);
            peer.reply("550 sender rejected");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var report = mailer.sync().probe().withEnvelopeSender("orders@example.org")
                    .recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            assertThat(report.getSenderResponse().orElseThrow().getReturnCode()).isEqualTo(550);
            assertThat(report.toString()).doesNotContain(submitter, parameters);
        }
    }

    @Test
    void ordinaryAngusSessionCannotHonorRecipientSpecificNotificationsEvenWhenTheRelayAdvertisesDsn() throws Exception {
        final var buyer = factory().recipientBuilder().withDeliveryStatusNotificationNotifyOptions(
                DeliveryStatusNotification.NotifyOption.FAILURE).to("buyer@example.org");
        try (Peer server = new Peer(false, peer -> {
            peer.greet(SECURE);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var report = mailer.sync().probe().withEnvelopeSender("orders@example.org").recipients(List.of(buyer));
            assertThat(report.getFailureDescription()).contains("recipient-specific", "managed Angus");
            assertThat(report.getSenderResponse()).isEmpty();
            assertThat(report.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void aTokenSupplierCannotNestConnectionChecksAcrossTwoMailerLocks() throws Exception {
        try (Mailer other = factory().mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final AtomicInteger refused = new AtomicInteger();
            try (Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", 1, "probe-user")
                    .withTransportStrategy(TransportStrategy.SMTP_OAUTH2).withOAuth2AccessTokenProvider(() -> {
                        assertThatThrownBy(() -> other.sync().probe().connection()).isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("another connection check");
                        refused.incrementAndGet();
                        throw new IllegalStateException("token unavailable");
                    }).buildMailer()) {
                final var result = mailer.sync().probe().withAuthentication().allRoutes().connection();
                assertThat(result.isSuccessful()).isFalse();
                assertThat(refused).hasValue(1);
            }
        }
    }

    @Test
    void closingDuringTheFirstGreetingCannotRedirectAPendingCheckToANewSessionOwner() throws Exception {
        final var opened = new CompletableFuture<Void>();
        final var resume = new CompletableFuture<Void>();
        final Session session = session(false);
        try (ServerSocket untouched = new ServerSocket(0, 1, InetAddress.getByName("localhost"));
             Peer server = new Peer(false, peer -> {
                 opened.complete(null);
                 resume.get(10, SECONDS);
                 peer.greet(PLAIN);
                 peer.quit();
             })) {
            session.getProperties().setProperty("mail.smtp.port", Integer.toString(untouched.getLocalPort()));
            session.getProperties().setProperty("mail.smtp.host", "localhost");
            final var mail = factory();
            try (Mailer second = mail.mailerBuilder(session).buildMailer();
                 Mailer first = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                         .withProperty("mail.smtp.localhost", "probe.example.test")
                         .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build())
                         .withFailoverMailer(second, org.simplejavamail.api.mailer.config.FailoverPolicy.builder().build()).buildMailer()) {
                final var pending = first.async().probe().allRoutes().connection();
                try {
                    opened.get(5, SECONDS);
                    // The inspection captured B but may only hold A while checking A.
                    second.closeAsync().get(5, SECONDS);
                    try (Mailer replacement = mail.mailerBuilder(session).buildMailer()) {
                        resume.complete(null);
                        final var report = pending.get(5, SECONDS);
                        assertThat(report.isSuccessful()).isFalse();
                        assertThat(report.getRoutes()).hasSize(2);
                        assertThat(report.getRoutes().get(0).getResult().orElseThrow().isSuccessful()).isTrue();
                        final var retired = report.getRoutes().get(1);
                        assertThat(retired.getResult()).isEmpty();
                        assertThat(retired.getSmtpPort()).isEqualTo(untouched.getLocalPort());
                        assertThat(retired.getFailureDescription()).contains("no longer available");
                        assertThat(replacement.getSession()).isSameAs(session);
                        assertNoSmtpConnection(untouched);
                    }
                } finally {
                    resume.complete(null);
                }
            }
        }
    }

    @Test
    void cancellingTheProbeFutureDoesNotLetShutdownSkipResetAndClose() throws Exception {
        final var received = new CompletableFuture<Void>();
        final var answer = new CompletableFuture<Void>();
        final var observations = new AtomicInteger();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            received.complete(null);
            answer.get(10, SECONDS);
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server))
                .withSendHandlers(MailSendHandlers.builder().withResultObserver(outcome -> observations.incrementAndGet()).build())
                .withTransportModeLoggingOnly(true).buildMailer()) {
            final var pending = mailer.async().probe().withEnvelopeSender("returns@example.org").allRoutes()
                    .recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            final CompletableFuture<Void> closing;
            try {
                received.get(5, SECONDS);
                assertThat(pending.cancel(true)).isTrue();
                closing = mailer.closeAsync();
                assertThat(closing).isNotDone();
            } finally {
                answer.complete(null);
            }
            closing.get(5, SECONDS);
            assertThat(pending).isCancelled();
            assertThat(observations).hasValue(0);
        }
    }

    @Test
    void aGroupAndADuplicateKeepTheirNotificationPreferencesOnTheWire() throws Exception {
        final var group = new Recipient(null, "Orders: first@example.org, second@example.org;", null, null,
                List.of(DeliveryStatusNotification.NotifyOption.FAILURE));
        final var repeat = factory().recipientBuilder().withDeliveryStatusNotificationNotifyOptions(
                DeliveryStatusNotification.NotifyOption.NEVER).to("first@example.org");
        try (Peer server = new Peer(false, peer -> {
            peer.greet(SECURE);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<first@example.org> NOTIFY=FAILURE ORCPT=rfc822;first@example.org");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<second@example.org> NOTIFY=FAILURE ORCPT=rfc822;second@example.org");
            peer.reply("450 4.2.0 unavailable");
            peer.expect("RCPT TO:<first@example.org> NOTIFY=NEVER ORCPT=rfc822;first@example.org");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port())
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).buildMailer()) {
            final var report = mailer.sync().probe().withEnvelopeSender("returns@example.org").recipients(List.of(group, repeat));
            assertThat(report.getRecipientResults()).extracting(r -> r.getRcptStatus())
                    .containsExactly(SmtpRecipientStatus.ACCEPTED, SmtpRecipientStatus.TEMPORARILY_REJECTED, SmtpRecipientStatus.ACCEPTED);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RSET", "QUIT"})
    void interruptDuringCleanupRetainsTheReplyAndPreventsSuccess(final String when) throws Exception {
        final var result = probeInterruptingBefore(when);
        assertThat(result.areAllRecipientsAccepted()).isTrue();
        assertThat(result.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(250);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getFailureDescription()).contains("interrupted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionCheckInterruptedDuringQuitKeepsFindingsWithoutSuccess(final boolean allRoutes) throws Exception {
        final var result = connectionInterruptingBefore("QUIT", allRoutes);
        assertThat(result.isConnected()).isTrue();
        assertThat(result.isSuccessful()).isFalse();
        assertThat(result.getFailureDescription()).contains("interrupted");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptionWhileReturningTheScopeCannotBeHiddenBySuccessfulCleanup(final boolean recipients) throws Exception {
        if (recipients) {
            final var result = probeInterruptingBefore("RETURN");
            assertThat(result.areAllRecipientsAccepted()).isTrue();
            assertThat(result.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(250);
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getFailureDescription()).contains("interrupted");
        } else {
            final var result = connectionInterruptingBefore("RETURN", true);
            assertThat(result.isConnected()).isTrue();
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getFailureDescription()).contains("interrupted");
        }
    }

    static SmtpConnectionReport connectionInterruptingBefore(final String when, final boolean allRoutes) throws Exception {
        final var report = probeWithCleanupBarrier(when, when, false, mailer -> {
            final var probe = mailer.sync().probe();
            return allRoutes ? onlyRoute(probe.allRoutes().connection(), SmtpConnectionReport::isSuccessful) : probe.connection();
        });
        assertThat(report.getFailurePhase()).as("successful QUIT").isNull();
        return report;
    }

    private static <T> T onlyRoute(final MailRouteReport<T> report, final Predicate<T> successful) {
        assertThat(report.getRoutes()).hasSize(1);
        final T result = report.getRoutes().get(0).getResult().orElseThrow();
        assertThat(report.isSuccessful()).isEqualTo(successful.test(result));
        return result;
    }

    static SmtpRecipientProbeReport probeInterruptingBefore(final String when) throws Exception {
        return onlyRoute(inspectInterruptingBefore(when, when), SmtpRecipientProbeReport::isSuccessful);
    }

    static MailRouteReport<SmtpRecipientProbeReport> inspectInterruptingBefore(final String when, final String expected) throws Exception {
        final var report = probeWithCleanupBarrier(when, expected, true, mailer -> mailer.sync().probe().withEnvelopeSender("returns@example.org")
                .allRoutes().recipients(List.of(factory().recipientBuilder().to("one@example.org"))));
        assertThat(report.isInterrupted()).isEqualTo(!"none".equals(expected));
        assertThat(report.getRoutes().get(0).getResult().orElseThrow().getConnectionReport().getFailurePhase())
                .as("successful QUIT").isNull();
        return report;
    }

    private static <T> T probeWithCleanupBarrier(final String when, final String expected,
            final boolean recipients, final Function<Mailer, T> probe) throws Exception {
        final var observed = new AtomicReference<>("none");
        final Thread caller = Thread.currentThread();
        final var lifecycle = new CompletableFuture<MailSendOperations>();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            if (recipients) {
                peer.expect("MAIL FROM:<returns@example.org>");
                peer.reply("250 OK");
                awaitProbeCommand(peer, "RCPT TO:<one@example.org>", when, caller, observed);
                peer.reply("250 OK");
                awaitProbeCommand(peer, "RSET", when, caller, observed);
                peer.reply("250 reset");
            }
            awaitProbeCommand(peer, "QUIT", when, caller, observed);
            if ("RETURN".equals(when)) {
                final var gate = lifecycle.get(5, SECONDS);
                synchronized (gate) {
                    peer.reply("221 closed");
                    ReplayBarrier.awaitMonitor(caller, gate, MailSendOperations.class, "finished");
                    interruptAt(caller, observed, "RETURN");
                    assertThat(caller.isInterrupted()).as("interrupted during destination return").isTrue();
                }
            } else {
                peer.reply("221 closed");
            }
            peer.expectClosed();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            lifecycle.complete(((MailerImpl) mailer).operations());
            try {
                final T result = probe.apply(mailer);
                assertThat(observed).as("actual interrupt point").hasValue(expected);
                assertThat(Thread.currentThread().isInterrupted()).isEqualTo(!"none".equals(expected));
                return result;
            } finally {
                Thread.interrupted();
            }
        }
    }

    /** Sample the command on the wire before its reply. The dispatch label cannot identify what the client is waiting for. */
    private static void awaitProbeCommand(final SmtpConversation peer, final String expected, final String when,
            final Thread caller, final AtomicReference<String> observed) throws IOException {
        final String received = peer.readLine();
        assertThat(received).isEqualTo(expected);
        final String verb = received.split(" ", 2)[0];
        if (verb.equals(when)) {
            interruptAt(caller, observed, verb);
        }
    }

    private static void interruptAt(final Thread caller, final AtomicReference<String> observed, final String point) {
        assertThat(caller.isInterrupted()).as("flag before interrupt at %s", point).isFalse();
        assertThat(observed.getAndSet(point)).as("previous interrupt point").isEqualTo("none");
        caller.interrupt();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void interruptAfterOneAnswerStopsTheNextCheckAndPreservesEarlierEvidence(final int count) throws Exception {
        final Thread caller = Thread.currentThread();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<one@example.org>");
            caller.interrupt();
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            try {
                final var recipients = List.of(factory().recipientBuilder().to("one@example.org"), factory().recipientBuilder().to("two@example.org"));
                final var result = mailer.sync().probe().withEnvelopeSender("returns@example.org").recipients(recipients.subList(0, count));
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                assertThat(result.getFailureDescription()).contains("interrupted");
                assertThat(result.isSuccessful()).isFalse();
                assertThat(result.getRecipientResults()).extracting(r -> r.getRcptStatus())
                        .containsExactlyElementsOf(List.of(SmtpRecipientStatus.ACCEPTED, SmtpRecipientStatus.NOT_ATTEMPTED).subList(0, count));
            } finally {
                Thread.interrupted();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void internationalRecipientsRequireTheCurrentRelayToAdvertiseUtf8ByDefault(final boolean advertised) throws Exception {
        final Session session = session(false);
        session.getProperties().setProperty("mail.mime.allowutf8", "true");
        try (Peer server = new Peer(false, peer -> {
            peer.greet(advertised ? "250-localhost\r\n250 SMTPUTF8" : PLAIN);
            if (advertised) {
                peer.expect("MAIL FROM:<orders@example.org> SMTPUTF8");
                peer.reply("250 OK");
                peer.expect("RCPT TO:<josé@example.org>");
                peer.reply("250 OK");
                peer.expect("RSET");
                peer.reply("250 OK");
            }
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var report = mailer.sync().probe().withEnvelopeSender("orders@example.org")
                    .recipients(List.of(factory().recipientBuilder().to("josé@example.org")));
            assertThat(report.isSuccessful()).as(report.toString()).isEqualTo(advertised);
            if (!advertised) {
                assertThat(report.getFailureDescription()).contains("SMTPUTF8");
                assertThat(report.getSenderResponse()).isEmpty();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyPermissionOnlyRelaxesTheMailboxAdvertisementCheck(final boolean advertised) throws Exception {
        final var recipient = factory().recipientBuilder()
                .withDeliveryStatusNotificationNotifyOptions(DeliveryStatusNotification.NotifyOption.FAILURE)
                .to("josé@example.org");
        final var envelope = SmtpDeliveryEnvelope.builder().withSender("zoë@example.org").withRecipients(List.of(recipient)).build();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(advertised ? "250-localhost\r\n250-SMTPUTF8\r\n250 DSN" : "250-localhost\r\n250 DSN");
            peer.expect("MAIL FROM:<zoë@example.org>" + (advertised ? " SMTPUTF8" : ""));
            peer.reply("250 OK");
            peer.expect("RCPT TO:<josé@example.org> NOTIFY=FAILURE" + (advertised ? " ORCPT=utf-8;josé@example.org" : ""));
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withLegacySmtpContentSupport(true).build()).buildMailer()) {
            final var report = mailer.sync().probe().recipients(envelope);
            assertThat(report.isSuccessful()).as(report.toString()).isTrue();
            assertThat(report.getConnectionReport().getEffectiveCapabilities().orElseThrow().supports("SMTPUTF8")).isEqualTo(advertised);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void eachProbedRouteUsesItsOwnLegacyPermission(final boolean legacyFirst) throws Exception {
        final var legacy = SimpleJavaMail.withConfig(ConfigLoader.builder()
                .withMap(Map.of("simplejavamail.smtp.legacycontentsupport", "true")).load());
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).build();
        final var mail = factory();
        final var sample = mail.emailBuilder().startingBlank().from("orders@example.org")
                .withRecipients(mail.recipientBuilder().to("josé@example.org")).buildEmail();
        try (Peer strict = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.quit();
        }); Peer tolerant = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<orders@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<josé@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer second = (legacyFirst ? mail : legacy).mailerBuilder()
                .withSMTPServer("localhost", legacyFirst ? strict.port() : tolerant.port())
                .withConnectionPoolConfig(pool).withProperty("mail.smtp.localhost", "probe.example.test").buildMailer();
             Mailer first = (legacyFirst ? legacy : mail).mailerBuilder()
                     .withSMTPServer("localhost", legacyFirst ? tolerant.port() : strict.port())
                     .withConnectionPoolConfig(pool).withProperty("mail.smtp.localhost", "probe.example.test")
                     .withFailoverMailer(second, FailoverPolicy.builder().build()).buildMailer()) {
            final var report = first.async().probe().allRoutes().recipients(sample).get(10, SECONDS);
            assertThat(report.getRoutes()).hasSize(2);
            final var allowed = report.getRoutes().get(legacyFirst ? 0 : 1).getResult().orElseThrow();
            final var refused = report.getRoutes().get(legacyFirst ? 1 : 0).getResult().orElseThrow();
            assertThat(allowed.isSuccessful()).as(allowed.toString()).isTrue();
            assertThat(refused.getFailureDescription()).contains("SMTPUTF8");
            assertThat(refused.getSenderResponse()).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void suppliedSessionMustBeAbleToEncodeTheLegacySender(final boolean allowUtf8) throws Exception {
        final Session session = session(false);
        session.getProperties().put("mail.mime.allowutf8", allowUtf8);
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            if (allowUtf8) {
                peer.expect("MAIL FROM:<zoë@example.org>");
                peer.reply("250 OK");
                peer.expect("RCPT TO:<buyer@example.org>");
                peer.reply("250 OK");
                peer.expect("RSET");
                peer.reply("250 OK");
            }
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session, server))
                .withConnectionConfig(ConnectionConfig.builder().withLegacySmtpContentSupport(true).build()).buildMailer()) {
            final var report = mailer.sync().probe().withEnvelopeSender("zoë@example.org")
                    .recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            assertThat(report.isSuccessful()).as(report.toString()).isEqualTo(allowUtf8);
            if (!allowUtf8) {
                assertThat(report.getFailureDescription()).contains("mail.mime.allowutf8");
                assertThat(report.getSenderResponse()).isEmpty();
            }
            assertThat(session.getProperties().get("mail.mime.allowutf8")).isEqualTo(allowUtf8);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"submitter", "DSN", "REQUIRETLS"})
    void legacyMailboxPermissionCannotRelaxOtherEnvelopeRequirements(final String requirement) throws Exception {
        final var choices = SmtpDeliveryOptions.builder();
        if ("DSN".equals(requirement)) {
            choices.fixingEnvelopeId("order+42");
        } else if ("REQUIRETLS".equals(requirement)) {
            choices.withTlsRequiredForOnwardDelivery();
        }
        final var envelope = SmtpDeliveryEnvelope.builder().withSender("orders@example.org")
                .withRecipients(List.of(factory().recipientBuilder().to("josé@example.org")))
                .withSmtpDeliveryOptions(choices.build()).build();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder().withSMTPServer("localhost", server.port())
                .withProperty("mail.smtp.submitter", "submitter".equals(requirement) ? "café" : "orders")
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test")
                        .withLegacySmtpContentSupport(true).build()).buildMailer()) {
            final var report = mailer.sync().probe().recipients(envelope);
            assertThat(report.getFailureDescription()).contains(requirement).doesNotContain("café", "order+42");
            assertThat(report.getSenderResponse()).isEmpty();
            assertThat(report.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void explicitListIsolatesOneAddressEvenWhenMessagesRequireAnArchive() throws Exception {
        final SimpleJavaMail company = SimpleJavaMail.withConfig(ConfigLoader.builder()
                .withMap(Map.of("simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load());
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("500 unable to reset");
            peer.quit();
        }); Mailer mailer = company.mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var probe = mailer.async().probe().withAuthentication().withoutAuthentication()
                    .withEnvelopeSender("returns@example.org");
            final var addresses = new java.util.ArrayList<>(List.of(company.recipientBuilder().to("buyer@example.org")));
            final var pending = probe.recipients(addresses);
            addresses.clear();
            probe.clearEnvelopeSender().withAuthentication();
            final var result = pending.get(10, SECONDS);
            assertThat(result.isComplete()).isTrue();
            assertThat(result.areAllRecipientsAccepted()).isTrue();
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(500);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {550, 251, 354})
    void onlyAnAngusCompatibleSenderReplyAllowsRecipientCommands(final int reply) throws Exception {
        final var envelope = SmtpDeliveryEnvelope.builder().withSender("returns@example.org")
                .withRecipients(List.of(factory().recipientBuilder().to("buyer@example.org"))).build();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply(reply + " unexpected sender response");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var result = mailer.sync().probe().recipients(envelope);
            assertThat(result.getSenderResponse().orElseThrow().getReturnCode()).isEqualTo(reply);
            assertThat(result.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
            assertThat(result.isComplete()).isFalse();
        }
    }

    @Test
    void unexpectedContinuationPreservesTheCodeAndStopsWithoutSendingContent() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<orders@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<one@example.org>");
            peer.reply("354 unexpected continuation");
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var sample = factory().emailBuilder().startingBlank().from("orders@example.org")
                    .to("one@example.org,two@example.org").buildEmail();
            final var result = mailer.sync().probe().recipients(sample);
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getRecipientResults().get(0).getRcptResponse().orElseThrow().getReturnCode()).isEqualTo(354);
            assertThat(result.getRecipientResults()).extracting(r -> r.getRcptStatus())
                    .containsExactly(SmtpRecipientStatus.UNKNOWN, SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void lostReplyRetainsEarlierRecipientsAndDistinguishesUnattemptedCommands() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<orders@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<one@example.org>");
            peer.reply("450 4.2.0 retry later");
            peer.expect("RCPT TO:<two@example.org>");
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var sample = factory().emailBuilder().startingBlank().from("orders@example.org")
                    .to("one@example.org,two@example.org,three@example.org").buildEmail();
            final var result = mailer.sync().probe().recipients(sample);
            assertThat(result.isComplete()).isFalse();
            assertThat(result.getRecipientResults()).extracting(r -> r.getRcptStatus()).containsExactly(
                    SmtpRecipientStatus.TEMPORARILY_REJECTED, SmtpRecipientStatus.UNKNOWN, SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void unsupportedOnwardTlsStopsBeforeMail() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var envelope = SmtpDeliveryEnvelope.builder().withSender("returns@example.org")
                    .withRecipients(List.of(factory().recipientBuilder().to("buyer@example.org")))
                    .withSmtpDeliveryOptions(SmtpDeliveryOptions.builder().withTlsRequiredForOnwardDelivery().build()).build();
            final var result = mailer.sync().probe().recipients(envelope);
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getFailureDescription()).contains("REQUIRETLS");
            assertThat(result.getSenderResponse()).isEmpty();
        }
    }

    @Test
    void allRoutesKeepTheirOwnAnswersAndUseTraversedMessageLocks() throws Exception {
        final var issuer = SimpleJavaMail.withConfig(ConfigLoader.builder()
                .withMap(Map.of("simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load());
        final var pooled = ConnectionPoolConfig.builder().withCoreSize(0).build();
        try (Peer primary = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("550 refused");
            peer.quit();
        }); Peer failover = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            for (String mailbox : List.of("buyer", "ops", "archive")) {
                peer.expect("RCPT TO:<" + mailbox + "@example.org>");
                peer.reply("250 OK");
            }
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer second = factory().mailerBuilder().withSMTPServer("localhost", failover.port())
                .withConnectionPoolConfig(pooled).withProperty("mail.smtp.localhost", "probe.example.test")
                .withEmailDefaults(factory().emailBuilder().startingBlank().bcc("ops@example.org").buildEmail()).buildMailer();
             Mailer first = issuer.mailerBuilder().withSMTPServer("localhost", primary.port())
                     .withConnectionPoolConfig(pooled).withProperty("mail.smtp.localhost", "probe.example.test")
                     .withFailoverMailer(second, FailoverPolicy.builder().build()).buildMailer()) {
            final var draft = issuer.emailBuilder().startingBlank().from("orders@example.org")
                    .to("buyer@example.org").withBounceTo("returns@example.org").buildEmail();
            final var report = first.async().probe().allRoutes().recipients(draft).get(10, SECONDS);
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.getRoutes()).hasSize(2);
            assertThat(report.getRoutes().get(0).getResult().orElseThrow().isSuccessful()).isFalse();
            assertThat(report.getRoutes().get(1).getResult().orElseThrow().isSuccessful()).isTrue();
        }
    }

    @Test
    void standaloneAddressesNeedAReliableSenderAndNeverInventOne() throws Exception {
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.quit();
        }); Mailer mailer = factory().mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var result = mailer.sync().probe().recipients(List.of(factory().recipientBuilder().to("buyer@example.org")));
            assertThat(result.getFailureDescription()).contains("withEnvelopeSender");
            assertThat(result.getEnvelopeSender()).isNull();
            assertThat(result.getRecipientResults().get(0).getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED);
        }
    }

    @Test
    void senderConflictIdentifiesTheNamedRouteThatRequiresIt() throws Exception {
        final String key = "simplejavamail.locked.mailers.eu2.defaults.bounceto.address";
        final var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(
                "simplejavamail.failover.mailer", "eu2",
                "simplejavamail.mailers.eu2.smtp.host", "localhost",
                "simplejavamail.mailers.eu2.defaults.connectionpool.coresize", 0,
                "simplejavamail.locked.defaults.bounceto.address", "primary@example.org",
                key, "primary@example.org")).load());
        try (Mailer primary = mail.mailerBuilder().withSMTPServer("localhost", 2525)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            final var invoice = mail.emailBuilder().startingBlank().to("buyer@example.org").from("orders@example.org").buildEmail();
            final var report = primary.sync().probe().withEnvelopeSender("sample@example.org").allRoutes().recipients(invoice);
            assertThat(report.getRoutes().get(1).getResult().orElseThrow().getFailureDescription()).contains(key);
        }
    }

    @Test
    void aLockedSenderCannotBeChangedForAnEmailButDoesNotRewriteAnExplicitEnvelope() throws Exception {
        final var company = SimpleJavaMail.withConfig(ConfigLoader.builder()
                .withMap(Map.of("simplejavamail.locked.defaults.bounceto.address", "approved@example.org",
                        "simplejavamail.locked.defaults.bcc.address", "archive@example.org")).load());
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<sample@example.org>");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer mailer = company.mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var invoice = company.emailBuilder().startingBlank().to("buyer@example.org").from("orders@example.org").buildEmail();
            final var check = mailer.sync().probe().withEnvelopeSender("sample@example.org");
            final var result = check.recipients(invoice);
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.getFailureDescription()).contains("locked.defaults.bounceto.address");
            assertThat(check.recipients(SmtpDeliveryEnvelope.builder().withSender("saved@example.org")
                    .withRecipients(invoice.getRecipients()).build()).isSuccessful()).isTrue();
        }
    }

    @Test
    void tokenReturnedWithInterruptSetCannotStartAConnection() throws Exception {
        checkInterruptedTokenReturn(null);
    }

    static void checkInterruptedTokenReturn(final ExecutionScenario.Replay replay) throws Exception {
        final var requests = new AtomicInteger();
        try (ServerSocket endpoint = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
             Mailer mailer = factory().mailerBuilder().withSMTPServer("127.0.0.1", endpoint.getLocalPort(), "operator")
                     .withTransportStrategy(TransportStrategy.SMTP_OAUTH2)
                     .withConnectionConfig(ConnectionConfig.builder().withSessionTimeout(Duration.ofMillis(500)).build())
                     .withOAuth2AccessTokenProvider(() -> {
                         requests.incrementAndGet();
                         Thread.currentThread().interrupt();
                         return "unused";
                     }).buildMailer()) {
            final MailRouteReport<SmtpConnectionReport> report;
            try {
                report = mailer.sync().probe().withAuthentication().allRoutes().connection();
            } finally {
                Thread.interrupted();
            }
            assertNoSmtpConnection(endpoint);
            assertThat(requests).hasValue(1);
            assertThat(report.isInterrupted()).isTrue();
            if (replay != null) {
                replay.observe("credentials", "requested");
                replay.observe("connection", "skipped");
                replay.observe("outcome", report.isInterrupted() ? "interrupted" : "failed");
            }
        }
    }

    @Test
    void unreadableExactFromPreservesEveryUnattemptedMailbox() throws Exception {
        final var mail = factory();
        final var exact = mail.emailBuilder().startingFromExactEml(
                        "From: broken <address\r\n\r\nStored\r\n".getBytes(StandardCharsets.US_ASCII))
                .withEnvelopeRecipients("buyer@example.org", "archive@example.org", "buyer@example.org").buildEmail();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(PLAIN);
            peer.expect("MAIL FROM:<returns@example.org>");
            peer.reply("250 OK");
            for (String mailbox : List.of("buyer", "archive", "buyer")) {
                peer.expect("RCPT TO:<" + mailbox + "@example.org>");
                peer.reply("250 OK");
            }
            peer.expect("RSET");
            peer.reply("250 reset");
            peer.quit();
        }); Mailer mailer = mail.mailerBuilder(atEndpoint(session(false), server)).withTransportModeLoggingOnly(true).buildMailer()) {
            final var check = mailer.sync().probe();
            final var incomplete = check.recipients(exact);
            assertThat(check.withEnvelopeSender("returns@example.org").recipients(exact).isSuccessful()).isTrue();
            assertThat(incomplete.getConnectionReport().isConnected()).isFalse();
            assertThat(incomplete.getRecipientResults()).extracting(result -> result.getEnvelopeAddress())
                    .containsExactly("buyer@example.org", "archive@example.org", "buyer@example.org");
            assertThat(incomplete.getRecipientResults()).allSatisfy(result ->
                    assertThat(result.getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED));
            assertThat(incomplete.getFailureDescription()).contains("From", "withEnvelopeSender").doesNotContain("broken", "@");
        }
    }

    @Test
    void exactEmailUsesTheSendingSessionsInternationalSender() throws Exception {
        final var mail = factory();
        final var exact = mail.emailBuilder().startingFromExactEml(
                "From: José <josé@example.org>\r\nTo: buyer@example.org\r\n\r\nOrdinary\r\n".getBytes(StandardCharsets.UTF_8))
                .withEnvelopeRecipients("buyer@example.org").buildEmail();
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250 SMTPUTF8");
            peer.expect("MAIL FROM:<josé@example.org> SMTPUTF8");
            peer.reply("250 OK");
            peer.expect("RCPT TO:<buyer@example.org>");
            peer.reply("250 OK");
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTransportStrategy(TransportStrategy.SMTP).buildMailer()) {
            final var result = mailer.sync().probe().recipients(exact);
            assertThat(result.getEnvelopeSender()).isEqualTo("josé@example.org");
            assertThat(result.isSuccessful()).as(result.getFailureDescription()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"notify", "ret", "session"})
    void aMalformedDsnAdvertisementCannotSilentlyDropAMailOption(final String option) throws Exception {
        final var mail = factory();
        final var options = SmtpDeliveryOptions.builder();
        if ("notify".equals(option)) {
            options.withDeliveryStatusNotification(DeliveryStatusNotification.NotifyOption.FAILURE);
        } else if ("ret".equals(option)) {
            options.withDeliveryStatusNotification(DeliveryStatusNotification.ReturnOption.HEADERS_ONLY);
        }
        try (Peer server = new Peer(false, peer -> {
            peer.greet("250-localhost\r\n250 DSN invalid");
            peer.quit();
        }); Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withTransportStrategy(TransportStrategy.SMTP).buildMailer()) {
            if ("session".equals(option)) {
                mailer.getSession().getProperties().setProperty("mail.smtp.dsn.notify", "FAILURE");
            }
            final var envelope = SmtpDeliveryEnvelope.builder().withSender("orders@example.org")
                    .withRecipients(List.of(mail.recipientBuilder().to("buyer@example.org")))
                    .withSmtpDeliveryOptions(options.build()).build();
            final var result = mailer.sync().probe().recipients(envelope);
            assertThat(result.getFailureDescription()).contains("DSN");
            assertThat(result.getSenderResponse()).isEmpty();
        }
    }

    @Test
    void dsnChoicesStayWithTheirOccurrenceAndNoIdentifierIsGenerated() throws Exception {
        final var mail = factory();
        try (Peer server = new Peer(false, peer -> {
            peer.greet(SECURE);
            peer.expect("MAIL FROM:<returns@example.org> RET=HDRS");
            peer.reply("250 accepted");
            peer.expect("RCPT TO:<buyer@example.org> NOTIFY=FAILURE ORCPT=rfc822;buyer@example.org");
            peer.reply("450 4.2.0 refused");
            peer.expect("RCPT TO:<buyer@example.org> NOTIFY=NEVER ORCPT=rfc822;buyer@example.org");
            peer.reply("250 accepted");
            peer.expect("RSET");
            peer.reply("250 OK");
            peer.quit();
        }); Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", server.port())
                .withProperty("mail.smtp.localhost", "probe.example.test").withProperty("mail.smtp.from", "returns@example.org")
                .withTlsConfig(TlsConfig.builder().withOpportunisticTLS(false).build()).buildMailer()) {
            final var first = mail.recipientBuilder().to("buyer@example.org");
            final var second = mail.recipientBuilder().withDeliveryStatusNotificationNotifyOptions(
                    DeliveryStatusNotification.NotifyOption.NEVER).to("buyer@example.org");
            final var choices = SmtpDeliveryOptions.builder().withDeliveryStatusNotification(
                    DeliveryStatusNotification.ReturnOption.HEADERS_ONLY,
                    DeliveryStatusNotification.NotifyOption.FAILURE).build();
            final var result = mailer.sync().probe().recipients(SmtpDeliveryEnvelope.builder()
                    .withRecipients(List.of(first, second)).withSmtpDeliveryOptions(choices).build());
            assertThat(result.getRecipientResults()).extracting(r -> r.getRcptStatus())
                    .containsExactly(SmtpRecipientStatus.TEMPORARILY_REJECTED, SmtpRecipientStatus.ACCEPTED);
        }
    }

    private static RunningSocksServer startAuthenticatedProxy(final AtomicInteger authenticationAttempts) {
        return new SyncSocksServer().startServer(0, ServerSocketFactory.getDefault(), new UsernamePasswordAuthenticator(false) {
            @Override
            public boolean validate(final String username, final String password) {
                authenticationAttempts.incrementAndGet();
                return PROXY_USERNAME.equals(username) && PROXY_PASSWORD.equals(password);
            }
        });
    }

    private static void assertNoSmtpConnection(final ServerSocket smtpEndpoint) throws IOException {
        smtpEndpoint.setSoTimeout(250);
        assertThatThrownBy(() -> {
            try (Socket unexpectedConnection = smtpEndpoint.accept()) {
                throw new AssertionError("The probe must stop before reaching the SMTP endpoint");
            }
        }).isInstanceOf(SocketTimeoutException.class);
    }

    private static SimpleJavaMail factory() { return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()); }

    private static Session atEndpoint(final Session session, final Peer peer) {
        session.getProperties().setProperty("mail.smtp.host", "localhost");
        session.getProperties().setProperty("mail.smtp.port", Integer.toString(peer.port()));
        return session;
    }

    @FunctionalInterface
    private interface Script { void run(SmtpConversation peer) throws Exception; }

    private static final class Peer implements AutoCloseable {
        private final ServerSocket server;
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final CompletableFuture<Void> serving;

        private Peer(final boolean implicitTls, final Script script) throws Exception {
            server = new ServerSocket(0, 1, InetAddress.getByName("localhost"));
            server.setSoTimeout(10000);
            serving = CompletableFuture.runAsync(() -> {
                try (SmtpConversation peer = new SmtpConversation(server.accept(), StandardCharsets.UTF_8)) {
                    if (implicitTls) { peer.upgradeToTls(); }
                    script.run(peer);
                } catch (Exception failure) {
                    throw new AssertionError("Scripted probe peer failed", failure);
                }
            }, worker);
        }

        private int port() { return server.getLocalPort(); }

        @Override
        public void close() throws Exception {
            try {
                serving.get(15, SECONDS);
            } finally {
                server.close();
                worker.shutdownNow();
                assertThat(worker.awaitTermination(15, SECONDS)).isTrue();
            }
        }
    }
}
