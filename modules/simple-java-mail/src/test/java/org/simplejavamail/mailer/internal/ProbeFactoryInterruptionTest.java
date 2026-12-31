package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TlsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;
import testutil.smtp.ScriptedSmtpServer;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.net.Socket;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Separate the provider's possible fallback on A from the Mailer's decision to inspect B. */
@Timeout(25)
class ProbeFactoryInterruptionTest {
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final ConnectionPoolConfig COLD = ConnectionPoolConfig.builder().withCoreSize(0).build();

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true", "false,", "true,"})
    void aStoppedFactoryCannotAuthorizeTheNextRelay(final boolean recipients, final Boolean fallback) throws Exception {
        inspect(recipients, fallback, false, false);
        inspect(recipients, fallback, true, false);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedWrapperCannotLoseTheStopDuringClose(final boolean recipients) throws Exception {
        inspect(recipients, false, false, true);
        inspect(recipients, false, true, true);
    }

    private static void inspect(final boolean recipients, final Boolean fallback, final boolean interrupt,
            final boolean failWrapping) throws Exception {
        final var calls = new FactoryCalls(interrupt, failWrapping);
        final var attempts = new AtomicInteger();
        final var properties = new Properties();
        if (failWrapping) {
            properties.put("mail.smtps.socketFactory.transport", calls.transport());
        }
        if (fallback != null) {
            properties.setProperty("mail.smtps.socketFactory.fallback", Boolean.toString(fallback));
        }
        final var invoice = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
        final MailRouteReport<?> report;
        final boolean restored;
        try (var a = new ScriptedSmtpServer(java.nio.charset.StandardCharsets.US_ASCII, peer -> {
                 if (attempts.incrementAndGet() == 1) {
                     calls.firstPeer.countDown();
                     peer.expectClosed();
                 } else {
                     peer.close();
                 }
             });
             var b = new RecordingSmtpServer();
             var next = MAIL.mailerBuilder(ProbeSessionTest.session(b, new Properties())).withConnectionPoolConfig(COLD).buildMailer();
             var first = MAIL.mailerBuilder().withSMTPServer("localhost", a.port()).withTransportStrategy(TransportStrategy.SMTPS)
                     .withTlsConfig(TlsConfig.builder().withCustomSSLFactoryClass(SelectedFactory.class.getName()).build())
                     .withProperties(properties).withConnectionPoolConfig(COLD)
                     .withFailoverMailer(next, FailoverPolicy.builder().build()).buildMailer()) {
            final var probe = first.sync().probe().allRoutes();
            SelectedFactory.current.set(calls);
            try {
                report = recipients ? probe.recipients(invoice) : probe.connection();
            } finally {
                SelectedFactory.current.remove();
                restored = Thread.interrupted();
            }
            assertThat(calls.selected).isTrue();
            assertThat(b.connectionCount()).as("visits to the next relay").isEqualTo(interrupt ? 0 : 1);
            assertThat(b.commands().contains("RCPT TO:<buyer@example.org>")).isEqualTo(recipients && !interrupt);
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isInterrupted()).isEqualTo(interrupt);
            assertThat(report.getRoutes()).hasSize(2);
            assertThat(report.getRoutes().get(1).getResult().isEmpty()).isEqualTo(interrupt);
            assertThat(restored).isEqualTo(interrupt);
            assertThat(calls.created).isEqualTo(!interrupt || failWrapping);
            if (failWrapping) {
                assertThat(calls.closed).hasValue(1);
                assertThat(calls.consumed).isEqualTo(interrupt);
            }
        }
        if (Boolean.TRUE.equals(fallback) && interrupt) {
            // Angus may replace a socket inside the current call. A future provider can also stop earlier.
            assertThat(attempts.get()).isBetween(1, 2);
        } else {
            assertThat(attempts).hasValue(Boolean.TRUE.equals(fallback) ? 2 : 1);
        }
    }

    public abstract static class SelectedFactory extends SSLSocketFactory {
        private static final ThreadLocal<FactoryCalls> current = new ThreadLocal<>();

        public static SSLSocketFactory getDefault() {
            return current.get().select();
        }
    }

    private static final class FactoryCalls {
        private final SSLSocketFactory application = mock(SSLSocketFactory.class);
        private final CountDownLatch firstPeer = new CountDownLatch(1);
        private final AtomicInteger closed = new AtomicInteger();
        private final boolean interrupt;
        private final boolean failWrapping;
        private boolean selected;
        private boolean created;
        private boolean consumed;

        private FactoryCalls(final boolean interrupt, final boolean failWrapping) throws IOException {
            this.interrupt = interrupt;
            this.failWrapping = failWrapping;
            when(application.createSocket(any(Socket.class), anyString(), anyInt(), eq(true))).thenAnswer(call -> {
                created = true;
                if (failWrapping && interrupt) {
                    Thread.currentThread().interrupt();
                } else {
                    consumed = Thread.interrupted();
                }
                throw new IOException("declined before handshake");
            });
        }

        private SSLSocketFactory select() {
            // Conversation workers start independently. Identify the first socket before Angus can open a fallback.
            ReplayBarrier.await(firstPeer, "first socket at the TLS factory");
            selected = true;
            if (interrupt && !failWrapping) {
                Thread.currentThread().interrupt();
            }
            return application;
        }

        private SocketFactory transport() throws IOException {
            final var plain = mock(SocketFactory.class);
            when(plain.createSocket()).thenAnswer(call -> new Socket() {
                @Override public synchronized void close() throws IOException {
                    if (!isClosed()) {
                        consumed = Thread.interrupted();
                        closed.incrementAndGet();
                    }
                    super.close();
                }
            });
            return plain;
        }
    }
}
