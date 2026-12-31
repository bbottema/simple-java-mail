package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** Setup failures can be followed by a separate failure disposing the same directly owned transport. */
@Timeout(20)
class CheckedProviderSetupTest {
    private final IOException problem = new IOException();
    private final IOException disposal = new IOException();
    private final MessagingException declared = new MessagingException();
    private final MessagingException declaredDisposal = new MessagingException();
    private int submissions, closes, reads;
    private String stage;
    private boolean closeFails;

    @ParameterizedTest
    @CsvSource({"connect,false", "connect,true", "declared,false", "declared,true", "declaredBoth,true", "endpoint,false", "normal,false"})
    void anAcquiredTransportMustAlwaysBeDisposed(final String stage, final boolean closeFails) throws Exception {
        this.stage = stage;
        this.closeFails = closeFails;
        final var props = new Properties();
        props.put("test.provider", this);
        props.setProperty("mail.host", "localhost");
        props.setProperty("mail.transport.protocol", "setup-test");
        final var session = Session.getInstance(props);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "setup-test", SetupTransport.class.getName(), "fixture", "1"));
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        final var executor = mock(ExecutorService.class);
        final var tasks = new LinkedBlockingQueue<Runnable>();
        doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any());
        final var observed = new ArrayList<MailSendOutcome>();
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            final var sender = mail.mailerBuilder(session)
                    .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                    .withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::add).build()).buildMailer();
            try {
                final var send = sender.async().sendMail(mail.emailBuilder().startingBlank().from("a@example.test")
                        .to("b@example.test").withPlainText("fixture").buildEmail());
                final var task = tasks.poll(3, SECONDS);
                assertThat(task).isNotNull();
                task.run();
                final var outcome = send.getOutcome().get(3, SECONDS);
                assertThat(observed).singleElement().isSameAs(outcome);
                assertThat(closes).isEqualTo(1);
                if (stage.equals("endpoint") || stage.equals("normal")) {
                    assertThat(reads).isPositive();
                    assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue();
                    assertThat(submissions).isEqualTo(1);
                } else {
                    final var failure = outcome.getFailure().orElseThrow();
                    assertThat(failure).isInstanceOf(MailException.class);
                    // The route adds a terminal failure when Jakarta setup and disposal both fail.
                    final var setup = stage.startsWith("declared") && closeFails ? failure.getCause() : failure;
                    assertThat(setup.getCause()).isSameAs(stage.startsWith("declared") ? declared : problem);
                    assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CONNECTION);
                    assertThat(send.getCompletion().handle((v, error) -> error).get(3, SECONDS)).isSameAs(failure);
                    assertThat(outcome.getSubmissionReceipt()).isEmpty();
                    assertThat(submissions).isZero();
                    if (closeFails) {
                        assertThat(setup.getSuppressed()).containsExactly(stage.equals("declaredBoth") ? declaredDisposal : disposal);
                    } else {
                        assertThat(setup.getSuppressed()).isEmpty();
                    }
                }
            } finally {
                sender.closeAsync();
            }
            assertThat(((MailerImpl) sender).operations().shutdown()).isDone();
            sender.closeAsync().get(3, SECONDS);
        }
    }

    public static final class SetupTransport extends Transport {
        private final CheckedProviderSetupTest owner;

        public SetupTransport(final Session session, final URLName url) {
            super(session, url);
            owner = (CheckedProviderSetupTest) session.getProperties().get("test.provider");
        }

        @Override @SneakyThrows(IOException.class)
        protected boolean protocolConnect(final String host, final int port, final String user, final String password) throws MessagingException {
            if (owner.stage.equals("connect")) { throw owner.problem; }
            if (owner.stage.startsWith("declared")) { throw owner.declared; }
            return true;
        }

        @Override @SneakyThrows(IOException.class)
        public URLName getURLName() {
            if (owner != null && isConnected()) {
                owner.reads++;
                if (owner.stage.equals("endpoint")) { throw owner.problem; }
            }
            return super.getURLName();
        }

        @Override public void sendMessage(final Message message, final Address[] recipients) { owner.submissions++; }

        @Override @SneakyThrows(IOException.class)
        public synchronized void close() throws MessagingException {
            owner.closes++;
            setConnected(false);
            if (owner.stage.equals("declaredBoth")) { throw owner.declaredDisposal; }
            if (owner.closeFails) { throw owner.disposal; }
        }
    }
}
