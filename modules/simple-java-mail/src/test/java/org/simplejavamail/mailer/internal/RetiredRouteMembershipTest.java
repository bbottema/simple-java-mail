package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Exercise the original-members input at the route boundary. An ordinary send still owns its initiating member. */
@Timeout(25)
class RetiredRouteMembershipTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBusyRecheckStillRequiresPermissionToBypassAnEarlierFailure(final boolean permitted) throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var now = new AtomicLong();
        final var runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), now::get);
        final var connection = ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build();
        final var settings = ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
        final var policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(permitted).build();
        try (var a = new RecordingSmtpServer(); var b = new RecordingSmtpServer();
             var fallback = new MailerRegularBuilderImpl(mail.getConfig(), runtime).withSMTPServer("localhost", b.port())
                     .withTransportStrategy(TransportStrategy.SMTP).withConnectionConfig(connection)
                     .withProperty("mail.host", "localhost").withConnectionPoolConfig(settings).buildMailer();
             var primary = (MailerImpl) new MailerRegularBuilderImpl(mail.getConfig(), runtime).withSMTPServer("localhost", a.port())
                     .withTransportStrategy(TransportStrategy.SMTP).withConnectionConfig(connection)
                     .withProperty("mail.host", "localhost").withConnectionPoolConfig(settings)
                     .withFailoverMailer(fallback, policy).buildMailer()) {
            final var message = mail.emailBuilder().startingBlank().from("sender@example.org").to("reader@example.org")
                    .withPlainText("invoice").buildEmail();
            final var held = primary.poolModule().acquireTransport(primary.getOperationalConfig().getClusterKey(),
                    primary.getSession(), true, null);
            try {
                primary.connectionObserver().connectionStarting().failed(new ConnectException());
                final var source = new Iterator<Email>() {
                    private int reads;

                    @Override public boolean hasNext() {
                        if (reads == 1) {
                            // A second caller encountered a different failure. A is due but still occupied.
                            primary.connectionObserver().connectionStarting().failed(new AuthenticationFailedException());
                            now.set(Duration.ofMinutes(1).toNanos());
                        }
                        return reads < 2;
                    }

                    @Override public Email next() {
                        reads++;
                        return message;
                    }
                };
                if (permitted) {
                    primary.sync().sendMailsInSimpleBatch(() -> source);
                } else {
                    assertThatThrownBy(() -> primary.sync().sendMailsInSimpleBatch(() -> source))
                            .isInstanceOf(MailException.class).hasRootCauseInstanceOf(AuthenticationFailedException.class);
                }
                assertThat(source.reads).isEqualTo(permitted ? 2 : 1);
                assertThat(b.messages()).hasSize(source.reads);
            } finally {
                held.signalTransportUsed();
            }
        }
    }

    @Test
    void drainingADirectParticipantCannotBypassItsRefusal() throws Exception {
        final List<String> events = new ArrayList<>();
        new RetainedScopeReplay(List.of("batch", "first", "refuse-middle", "drain", "next", "finish"), false,
                (key, value) -> events.add(key + "=" + value)).run();
        assertThat(events).containsExactly("first=C", "drain=waiting", "next=denied", "finish=released");
    }

    @Test
    @SuppressWarnings("try")
    void retirementAloneDoesNotJustifyFailoverEvenIfTheOldMemberOnceFailed() throws Exception {
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final UUID clusterKey = UUID.randomUUID();
        final var config = ConnectionPoolConfig.builder().withClusterKey(clusterKey).withCoreSize(0).withMaxSize(1).build();
        try (var primary = new RecordingSmtpServer();
             var other = new RecordingSmtpServer();
             var old = mail.mailerBuilder().withSMTPServer("localhost", primary.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .withConnectionPoolConfig(config).buildMailer();
             var outside = mail.mailerBuilder().withSMTPServer("localhost", other.port()).withTransportStrategy(TransportStrategy.SMTP)
                     .buildMailer()) {
            final var original = (MailerImpl) old;
            final Set<PoolConnectionObserver> captured = Set.copyOf(original.poolModule().poolMembers(clusterKey).values());
            assertThat(captured).containsExactly(original.connectionObserver());
            original.connectionObserver().connectionStarting().failed(new AuthenticationFailedException("prior refusal"));
            await(old.closeAsync(), "retire the last original member");

            // Supply a real earlier membership snapshot to the same entry point used on a retained recheck.
            // Reusing the key and Session cannot bring this registration into the captured set.
            try (var replacement = mail.mailerBuilder(old.getSession()).withConnectionPoolConfig(config)
                    .withFailoverMailer(outside, FailoverPolicy.builder().withFailoverOnAuthenticationFailure(true).build()).buildMailer()) {
                final var current = (MailerImpl) replacement;
                assertThat(captured).doesNotContain(current.connectionObserver());
                try (var control = new MailSendControl(null, current.operations().timers())) {
                    final var route = new MailConnectionRoute<RoutedMailConnection>(current, null, control,
                            (destination, selected, stages) -> {
                                throw new AssertionError("Retirement must stop the route before preparation");
                            }, Map.of(clusterKey, captured));
                    assertThatThrownBy(route::execute).isInstanceOfSatisfying(MailException.class, failure -> {
                        assertThat(failure.getKind()).isEqualTo(MailFailureKind.CAPACITY);
                        assertThat(failure.getSubmissionReceipt()).isEmpty();
                    });
                }
                assertThat(primary.connectionCount()).isZero();
                assertThat(other.connectionCount()).isZero();
            }
        }
    }
}
