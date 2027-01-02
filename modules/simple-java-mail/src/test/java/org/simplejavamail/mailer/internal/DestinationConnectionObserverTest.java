package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.SocksProxyConfig;
import org.junit.jupiter.api.Test;
import jakarta.mail.AuthenticationFailedException;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.util.MailTransportLifecycleResolver;

import java.io.IOException;
import java.net.ConnectException;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** Exercises incident reporting and background permission without scheduling physical connections. */
class DestinationConnectionObserverTest {

    @Test
    void reportEachNewProblemOnceWithoutProviderText() {
        final var recovery = new ConnectionRecovery();
        final var observer = new DestinationConnectionObserver(recovery, mock(MailSendOperations.class), "test-relay", () -> true);
        final var outage = new ConnectException("private server reply");
        final var auth = new AuthenticationFailedException("private credentials");
        final var cleanup = new ConnectException("private route");
        cleanup.addSuppressed(new IOException("private cleanup details"));

        final var errors = new ArrayList<String>();
        final var logger = (Logger) LogManager.getLogger(DestinationConnectionObserver.class);
        final var capture = new AbstractAppender("relay-incidents", null, null, false, Property.EMPTY_ARRAY) {
            @Override public void append(final LogEvent event) {
                if (event.getLevel() == Level.ERROR) {
                    assertThat(event.getThrown()).isNull();
                    errors.add(event.getMessage().getFormattedMessage());
                }
            }
        };
        capture.start();
        logger.addAppender(capture);
        try {
            observer.connectionStarting().failed(outage);
            observer.connectionStarting().failed(auth);
            observer.connectionStarting().failed(outage);
            observer.connectionStarting().failed(cleanup);
            observer.connectionStarting().failed(cleanup);
            observer.connectionStarting().connected();
            observer.connectionStarting().failed(outage);
        } finally {
            logger.removeAppender(capture);
            capture.stop();
        }

        assertThat(errors).hasSize(4).allSatisfy(line -> assertThat(line).contains("test-relay").doesNotContain("private"));
        assertThat(errors.get(0)).contains("unavailable");
        assertThat(errors.get(1)).contains("authentication");
        assertThat(errors.get(2)).containsIgnoringCase("cleanup");
        assertThat(errors.get(3)).isEqualTo(errors.get(0));
    }

    @Test
    void authenticatedProxyNeverStartsBackgroundConnectionsOutsideAnOperationOwnedScope() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", 25).withProxyConfig(SocksProxyConfig.builder().withHost("proxy.example.com").withPort(1080).withUsername("user").withPassword("password").build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            assertThat(mailer.getProxyConfig().toString()).contains("proxy.example.com:1080").doesNotContain("bridge", "loopback", "password");
            assertThat(mailer.getSession().getProperty("mail.smtp.socks.host")).isEqualTo("proxy.example.com");
            final MailerImpl implementation = (MailerImpl) mailer;
            assertThat(MailTransportLifecycleResolver.supportsDirectAuthenticatedSocks(mailer.getSession())).isTrue();
            assertThat(mailer.getSession().getProperties().get("mail.smtp.socketFactory.transport") != null).isTrue();
            assertThat(mailer.getSession().getProperty("mail.smtp.socks.port")).isEqualTo("1080");
            assertThat(implementation.connectionObserver().isBackgroundConnectionAllowed()).isFalse();
            assertThat(implementation.connectionObserver().isBackgroundConnectionAllowed()).isFalse();
        }
    }

    @Test
    void anonymousProxyKeepsNormalBackgroundPermission() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", 25).withProxyConfig(SocksProxyConfig.builder().withHost("localhost").withPort(1080).build())
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            assertThat(((MailerImpl) mailer).connectionObserver().isBackgroundConnectionAllowed()).isTrue();
        }
    }

    @Test
    void loggingOnlyModeDoesNotWarmSmtpConnections() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", 25).withTransportModeLoggingOnly(true)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            assertThat(((MailerImpl) mailer).connectionObserver().isBackgroundConnectionAllowed()).isFalse();
        }
    }

    @Test
    void customMailerDoesNotWarmLibraryOwnedSmtpConnections() throws Exception {
        final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoader.builder().load());
        try (Mailer mailer = mail.mailerBuilder().withSMTPServer("localhost", 25).withCustomMailer(mock(CustomMailer.class))
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
            assertThat(((MailerImpl) mailer).connectionObserver().isBackgroundConnectionAllowed()).isFalse();
        }
    }
}
