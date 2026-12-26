package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.spi.MailTransportCompatibilityException;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.net.ConnectException;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** The next customer of a real, one-connection pool tells us how the preceding callback left its lease. */
@Timeout(25)
class LeaseHealthTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicInteger closes = new AtomicInteger();
    private final AtomicInteger submissions = new AtomicInteger();
    private final MessagingException refusal = new MessagingException("provider failed");
    private volatile boolean refuse;
    private volatile Transport lastSubmission;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(LeaseHealthTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid lease variant");
        scenario.checkConfiguration(Map.of("emails", 2), Map.of("Variant", "correct"), constants);
        final var inputs = scenario.inputs;
        require(inputs.size() >= 2 && inputs.size() <= 3 && inputs.indexOf("borrow") == inputs.size() - 1,
                scenario.id + " must end with one borrower");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var pool = ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
        final var ordinary = mail.emailBuilder().startingBlank().fixingMessageId("<lease@example.org>")
                .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
        final var exact = mail.emailBuilder().startingFromExactEml(("From: sender@example.org\r\n"
                + "To: reader@example.org\r\nMessage-ID: <exact@example.org>\r\n\r\ninvoice\r\n").getBytes(US_ASCII))
                .withEnvelopeSender("sender@example.org").withEnvelopeRecipients("reader@example.org").buildEmail();
        try (var destination = mail.mailerBuilder(session(true)).withConnectionPoolConfig(pool).buildMailer();
             var source = mail.mailerBuilder(session(false)).withConnectionPoolConfig(pool)
                     .withFailoverMailer(destination, FailoverPolicy.builder().build()).buildMailer()) {
            source.withOpenConnection(sender -> {
                for (String action : scenario.inputs.subList(0, scenario.inputs.size() - 1)) {
                    refuse = action.equals("provider");
                    final int before = submissions.get();
                    final boolean local = action.equals("local");
                    final Throwable failure = catchThrowable(() -> sender.sendMail(local ? exact : ordinary));
                    if (local) {
                        assertThat(failure).isInstanceOf(MailSubmissionException.class)
                                .hasCauseInstanceOf(MailTransportCompatibilityException.class);
                    } else if (refuse) {
                        assertThat(failure).isInstanceOf(MailSubmissionException.class).hasCause(refusal);
                    } else {
                        assertThat(failure).isNull();
                    }
                    assertThat(submissions).hasValue(before + (local ? 0 : 1));
                    assertThat(connections).hasValue(1);
                }
            });
            final var prior = lastSubmission;
            final int closed = closes.get();
            refuse = false;
            destination.sync().sendMail(ordinary);
            final boolean reused = connections.get() == 1;
            replay.observe("transport", reused ? "same" : "fresh");
            if (prior != null) {
                assertThat(lastSubmission == prior).isEqualTo(reused);
            }
            assertThat(closed).isEqualTo(reused ? 0 : 1);
            assertThat(connections).hasValue(reused ? 1 : 2);
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private Session session(final boolean available) throws Exception {
        final var properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.put("test.lease", this);
        properties.put("test.available", available);
        final var session = Session.getInstance(properties);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", Relay.class.getName(), "test", "1"));
        return session;
    }

    public static final class Relay extends Transport {
        private final LeaseHealthTest fixture;

        public Relay(final Session session, final URLName name) {
            super(session, name);
            fixture = (LeaseHealthTest) session.getProperties().get("test.lease");
        }

        @Override
        protected boolean protocolConnect(final String host, final int port, final String user, final String password)
                throws MessagingException {
            if (!Boolean.TRUE.equals(session.getProperties().get("test.available"))) {
                throw new MessagingException("unavailable", new ConnectException());
            }
            fixture.connections.incrementAndGet();
            return true;
        }

        @Override
        public void sendMessage(final Message message, final Address[] recipients) throws MessagingException {
            fixture.submissions.incrementAndGet();
            fixture.lastSubmission = this;
            if (fixture.refuse) {
                throw fixture.refusal;
            }
        }

        @Override
        public synchronized void close() throws MessagingException {
            if (isConnected()) {
                fixture.closes.incrementAndGet();
            }
            super.close();
        }
    }
}
