package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSender;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.mailer.internal.ratelimit.FactorySendingLimits;
import testutil.ConfigLoaderTestHelper;

import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold the first route across the application gap. Only the Mailer decides where the next email goes. */
final class RetainedScopeReplay {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final AtomicLong clock = new AtomicLong();
    private final FactoryMailerRuntime runtime = new FactoryMailerRuntime(mail.getConfig(), new FactorySendingLimits(), clock::get);
    private final ConnectionPoolConfig group = ConnectionPoolConfig.builder()
            .withClusterKey(UUID.randomUUID())
            .withCoreSize(0)
            .withMaxSize(1)
            .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN)
            .withClaimTimeout(Duration.ZERO)
            .build();
    private final List<MailSendOutcome> outcomes = new ArrayList<>();
    private final List<String> submissions = new ArrayList<>();
    private final Relay a = new Relay("A", false);
    private final Relay b = new Relay("B", false);
    private final Relay c = new Relay("C", true);
    private final AuthenticationFailedException refusal = new AuthenticationFailedException("rejected");
    private final MessagingException releaseFailure = new MessagingException("previous close failed");
    private final MessagingException replacementFailure = new MessagingException("new connection also failed to close");
    private final List<String> inputs;
    private final BiConsumer<String, String> observe;
    private final boolean cluster;
    private Mailer middle;
    private Mailer fallback;
    private Mailer replacement;
    private Mailer sender;
    private LifecycleDelegatingTransport lease;
    private MailSender escaped;
    private CompletableFuture<Void> draining;
    private int reads;
    private int callbacks;
    private int iterators;
    private boolean between;

    RetainedScopeReplay(final List<String> inputs, final boolean cluster, final BiConsumer<String, String> observe) {
        this.inputs = inputs;
        this.cluster = cluster;
        this.observe = observe;
    }

    void closeFromProvider() throws Exception {
        c.onRelease = () -> {
            final var operations = ((MailerImpl) middle).operations();
            // Bound an accidental self-wait. A real refusal precedes entry into shutdown.
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(middle::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
            } finally {
                Thread.interrupted();
            }
            assertThat(operations.isCurrentOperation()).isTrue();
            assertThat(operations.isClosing()).isFalse();
            draining = middle.closeAsync();
            assertThat(operations.shutdown()).as("B still owes C's physical close").isNotDone();
            assertThat(draining).isNotDone();
        };
        run();
        assertThat(draining).isCompleted();
        assertThat(((MailerImpl) middle).operations().isCurrentOperation()).isFalse();
        try (Mailer next = mail.mailerBuilder(middle.getSession()).withTransportModeLoggingOnly(true).buildMailer()) {
            assertThat(next.getSession()).isSameAs(middle.getSession());
        }
    }

    @SuppressWarnings("try")
    void run() throws Exception {
        // Direct connections make a failing close observable. Cluster cases use the actual pooled provider path.
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(cluster);
            final var policy = FailoverPolicy.builder().withFailoverOnAuthenticationFailure(inputs.contains("permit")).build();
            final var handlers = MailSendHandlers.builder().withResultObserver(outcomes::add).build();
            try (var last = builder(c).buildMailer();
                 var peer = cluster ? builder(b).withConnectionPoolConfig(group).buildMailer()
                         : builder(b).withFailoverMailer(last, policy).buildMailer();
                 var first = builder(a).withSendHandlers(handlers)
                         .withFailoverMailer(cluster ? last : peer, policy)
                         .withConnectionPoolConfig(cluster ? group : singleConnection()).buildMailer()) {
                sender = first;
                fallback = last;
                middle = peer;
                try {
                    execute();
                } finally {
                    if (lease != null) {
                        lease.signalTransportUsed();
                    }
                    if (replacement != null) {
                        replacement.close();
                    }
                }
            }
        }
    }

    private MailerFromSessionBuilderImpl builder(final Relay relay) throws MessagingException {
        final var properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", "localhost");
        properties.setProperty("mail.smtp.port", "25");
        properties.put("test.relay", relay);
        final var session = Session.getInstance(properties);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "smtp", ControlledTransport.class.getName(), "test", "1"));
        return new MailerFromSessionBuilderImpl(mail.getConfig(), runtime).usingSession(session).withConnectionPoolConfig(singleConnection());
    }

    private ConnectionPoolConfig singleConnection() {
        return ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
    }

    // Submit through the public operation and compare its result after the scope closes.
    private void execute() throws Exception {
        MailException cleanup = null;
        final boolean open = inputs.get(0).equals("open");
        String failure = null;
        try {
            if (open) {
                sender.withOpenConnection(this::pinned);
            } else {
                sender.sync().sendMailsInSimpleBatch(this::source);
            }
        } catch (MailException error) {
            if (error.getKind() == MailFailureKind.CLEANUP) {
                assertThat(error).hasRootCause(releaseFailure);
                cleanup = error;
                failure = "cleanup";
            } else {
                assertThat(error).hasRootCause(refusal);
                if (inputs.contains("fail-both")) {
                    assertThat(error.getSuppressed()).hasSize(2);
                    assertThat(error.getSuppressed()[0]).hasRootCause(replacementFailure);
                    assertThat(error.getSuppressed()[1]).hasRootCause(releaseFailure);
                }
                failure = "denied";
            }
        }
        observe.accept("next", failure == null ? submissions.get(1) : failure);
        if (draining != null) {
            await(draining, "intermediate participant drained");
        }
        verifySubmissions(open, failure == null ? 2 : 1);
        verifyRelease(cleanup);
        if (replacement != null) {
            // A new send sees the new B registration, even though the retained
            // traversal could not use it to deliver the second email.
            sender.sync().sendMail(email(3));
            assertThat(submissions.get(2)).isEqualTo("B");
        }
    }

    private void verifySubmissions(final boolean open, final int accepted) {
        assertThat(reads).as("untouched emails stay unread").isEqualTo(accepted);
        assertThat(outcomes).hasSize(accepted).allMatch(MailSendOutcome::isSuccessfulAndFullyAccepted);
        assertThat(submissions).hasSize(accepted);
        for (int i = 0; i < accepted; i++) {
            assertThat(outcomes.get(i).getSubmissionReceipt().orElseThrow().getEmailId()).isEqualTo(id(i + 1));
        }
        assertThat(iterators).isEqualTo(open ? 0 : 1);
        assertThat(callbacks).isEqualTo(open ? 1 : 0);
        if (open) {
            assertThatThrownBy(() -> escaped.sendMail(email(3))).isInstanceOf(IllegalStateException.class);
            assertThat(outcomes).hasSize(2);
            assertThat(a.attempts).isOne();
        }
    }

    private void verifyRelease(final MailException cleanup) {
        observe.accept("finish", released() ? "released" : "leaked");
        if (cleanup != null) {
            assertThat(cleanup.getSuppressed()).singleElement()
                    .satisfies(extra -> assertThat(extra).hasRootCause(replacementFailure));
            assertThat(a.closes).isOne();
        }
        assertThat(c.attempts).isOne();
        if (!cluster) {
            assertThat(c.closes).isOne();
            if (inputs.contains("recover-middle")) {
                assertThat(b.closes).isOne();
            }
            if (inputs.contains("unavailable")) {
                assertThat(a.attempts).isEqualTo(2);
                assertThat(b.attempts).isOne();
            }
        }
    }

    private boolean released() {
        if (!cluster) {
            return a.open == 0 && b.open == 0 && c.open == 0;
        }
        // Physical connections can remain in the pool. Check whether each used
        // destination can be borrowed again without taking another lease.
        return roomFor(fallback) && (!submissions.contains("B") || roomFor(middle));
    }

    private boolean roomFor(final Mailer member) {
        final var identity = ((MailerImpl) member).connectionObserver();
        return ModuleLoader.loadBatchModule().hasPoolCapacity(member.getOperationalConfig().getClusterKey(),
                observer -> observer == identity);
    }

    private Iterator<Email> source() {
        iterators++;
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                if (reads == 1 && !between) {
                    betweenEmails();
                }
                return reads < 2;
            }

            @Override
            public Email next() {
                return email(++reads);
            }
        };
    }

    private void pinned(final MailSender connection) {
        callbacks++;
        escaped = connection;
        connection.sendMail(email(++reads));
        betweenEmails();
        connection.sendMail(email(++reads));
    }

    private void betweenEmails() {
        between = true;
        assertThat(outcomes).hasSize(1);
        assertThat(c.open).as("first connection retained across application work").isOne();
        observe.accept("first", submissions.get(0));
        for (String event : inputs.subList(2, inputs.size() - 2)) {
            switch (event) {
                case "permit":
                    break;
                case "recover-middle":
                    b.available = true;
                    advance();
                    break;
                case "while-claiming":
                    b.onConnect = this::refusePrimary;
                    break;
                case "while-retiring":
                    c.onRelease = this::refusePrimary;
                    break;
                case "fail-both":
                    c.failure = releaseFailure;
                    b.failure = replacementFailure;
                    break;
                case "recover":
                    a.available = true;
                    advance();
                    break;
                case "unavailable":
                    advance();
                    break;
                case "drain":
                    drainMiddle();
                    break;
                case "during":
                    a.onConnect = this::drainMiddle;
                    break;
                case "self-close":
                    a.onConnect = this::closeFromRecheck;
                    break;
                case "fail-release":
                    c.failure = releaseFailure;
                    a.failure = replacementFailure;
                    break;
                case "busy-a":
                    advance();
                    a.available = true;
                    b.available = true;
                    lease = ModuleLoader.loadBatchModule().acquireTransport(group.getClusterKey(), sender.getSession(), true, null);
                    break;
                case "refuse-middle":
                    ((MailerImpl) middle).connectionObserver().connectionStarting().failed(refusal);
                    break;
                case "deny-b":
                    advance();
                    ((MailerImpl) middle).connectionObserver().connectionStarting().failed(refusal);
                    break;
                case "replace-b":
                    replacePeer();
                    break;
                default:
                    throw new AssertionError(event);
            }
        }
    }

    private void refusePrimary() {
        ((MailerImpl) sender).connectionObserver().connectionStarting().failed(refusal);
    }

    private void advance() {
        clock.addAndGet(Duration.ofMinutes(1).toNanos());
    }

    private void replacePeer() {
        try {
            await(middle.closeAsync(), "retire B");
            b.available = true;
            replacement = mail.mailerBuilder(middle.getSession()).withConnectionPoolConfig(group).buildMailer();
            assertThat(replacement.getSession()).isSameAs(middle.getSession());
            assertThat(((MailerImpl) replacement).connectionObserver()).isNotSameAs(((MailerImpl) middle).connectionObserver());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private void drainMiddle() {
        // Another thread requests shutdown while C still owns the original route.
        assertThat(c.open).isOne();
        try {
            draining = await(CompletableFuture.supplyAsync(middle::closeAsync), "begin external drain");
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
        observe.accept("drain", draining.isDone() ? "closed" : "waiting");
    }

    private void closeFromRecheck() {
        // A missing participant would block the setup thread on its own batch.
        assertThat(((MailerImpl) middle).operations().isCurrentOperation()).isTrue();
        assertThatThrownBy(middle::close).isInstanceOf(IllegalStateException.class).hasMessageContaining("own shutdown");
        observe.accept("owner", "guarded");
    }

    private String id(final int n) {
        return "<retained-" + n + "@example.test>";
    }

    private Email email(final int n) {
        return mail.emailBuilder().startingBlank().fixingMessageId(id(n))
                .from("sender@example.org").to("reader@example.org").withPlainText("invoice").buildEmail();
    }

    private final class Relay {
        private final String label;
        private volatile boolean available;
        private volatile int attempts;
        private volatile int open;
        private volatile int closes;
        private MessagingException failure;
        private Runnable onConnect = () -> { };
        private Runnable onRelease = () -> { };

        private void sent(final Message message) throws MessagingException {
            assertThat(message.getHeader("Message-ID")).containsExactly(id(submissions.size() + 1));
            if (label.equals("A")) {
                assertThat(c.closes).as("the previous connection closed before submitting the next email").isOne();
            }
            if (draining != null && label.equals("C")) {
                assertThat(draining).as("C still retains the previous owners").isNotDone();
            }
            submissions.add(label);
        }

        private void beforeRelease() {
            onRelease.run();
            if (label.equals("C") && draining != null) {
                assertThat(draining).as("delegated ownership includes disposal").isNotDone();
            }
        }

        private Relay(final String label, final boolean available) {
            this.label = label;
            this.available = available;
        }
    }

    public static final class ControlledTransport extends Transport {
        private final Relay relay;

        public ControlledTransport(final Session session, final URLName name) {
            super(session, name);
            relay = (Relay) session.getProperties().get("test.relay");
        }

        @Override
        protected boolean protocolConnect(final String host, final int port, final String user, final String password) throws MessagingException {
            relay.attempts++;
            relay.onConnect.run();
            if (!relay.available) {
                throw new MessagingException("relay unavailable", new ConnectException());
            }
            relay.open++;
            return true;
        }

        @Override
        public void sendMessage(final Message message, final Address[] recipients) throws MessagingException {
            relay.sent(message);
        }

        @Override
        public synchronized void close() throws MessagingException {
            if (isConnected()) {
                relay.beforeRelease();
                relay.closes++;
                relay.open--;
            }
            super.close();
            if (relay.failure != null) {
                throw relay.failure;
            }
        }
    }
}
