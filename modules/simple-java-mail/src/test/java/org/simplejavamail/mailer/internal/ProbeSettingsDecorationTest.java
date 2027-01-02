package org.simplejavamail.mailer.internal;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import javax.net.ssl.SSLSocketFactory;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ProbeSessionTest.session;

/** The adapter can still trigger a custom setter after the first configuration comparison. */
@Timeout(20)
class ProbeSettingsDecorationTest {

    @ParameterizedTest
    @CsvSource({"socketFactory, host, false", "ssl.socketFactory, host, false",
            "executor.writetimeout, host, false", "ssl.hostnameverifier, host, false",
            "executor.writetimeout, port, false", "socketFactory, port, true"})
    void theLastProviderWriteCannotChangeTheDestination(final String hook, final String setting, final boolean interrupt) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var invoice = mail.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
        final var changes = new AtomicInteger();
        final var settings = new Properties() {
            String replacement;

            @Override public Object put(final Object name, final Object value) {
                final Object result = super.put(name, value);
                if (replacement != null && ("mail.smtp." + hook).equals(name)) {
                    changes.incrementAndGet();
                    super.put("mail.smtp." + setting, replacement);
                    if (interrupt) { Thread.currentThread().interrupt(); }
                }
                return result;
            }
        };
        try (var relay = new RecordingSmtpServer(); var other = new RecordingSmtpServer()) {
            final var source = session(relay, settings);
            settings.setProperty("mail.smtp.writetimeout", "2000");
            if ("ssl.socketFactory".equals(hook)) {
                settings.put("mail.smtp.ssl.socketFactory", SSLSocketFactory.getDefault());
            }
            MailTransportLifecycleResolver.configureOwnedSession(source);
            try (var sender = mail.mailerBuilder(source)
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
                final var original = Map.copyOf(settings);
                settings.replacement = "host".equals(setting) ? "127.0.0.1" : Integer.toString(other.port());
                final SmtpConnectionReport connection;
                final boolean restored;
                try {
                    connection = sender.sync().probe().connection();
                } finally {
                    restored = Thread.interrupted();
                }
                final var results = sender.async().probe().recipients(invoice).get();
                settings.replacement = null;
                assertThat(changes).as(hook).hasValue(2);
                assertThat(relay.connectionCount()).as(hook).isZero();
                assertThat(other.connectionCount()).isZero();
                assertThat(settings).isEqualTo(original);
                assertThat(restored).isEqualTo(interrupt);
                for (var report : List.of(connection, results.getConnectionReport())) {
                    assertThat(report.isSupported()).isTrue();
                    assertThat(report.isConnected()).isFalse();
                    assertThat(report.isInterrupted()).isEqualTo(interrupt);
                    assertThat(report.getFailurePhase()).isEqualTo(interrupt ? null : SmtpConnectionPhase.SETUP);
                    assertThat(report.getHost()).isEqualTo("localhost");
                    assertThat(report.getPort()).isEqualTo(relay.port());
                    assertThat(report.getProtocol()).isEqualTo("smtp");
                }
                assertThat(results.getSenderResponse()).isEmpty();
                assertThat(results.getRecipientResults()).singleElement().satisfies(recipient ->
                        assertThat(recipient.getRcptStatus()).isEqualTo(SmtpRecipientStatus.NOT_ATTEMPTED));
                assertThat(sender.sync().probe().connection().isSuccessful()).isTrue();
                assertThat(sender.sync().probe().recipients(invoice).isSuccessful()).isTrue();
                assertThat(relay.connectionCount()).isEqualTo(2);
                assertThat(other.connectionCount()).isZero();
            }
        }
    }
}
