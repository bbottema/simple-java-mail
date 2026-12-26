package org.simplejavamail.mailer.internal;

import jakarta.mail.AuthenticationFailedException;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.LifecycleDelegatingTransport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendProgressStage;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerRegularBuilder;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.LoadBalancingStrategy;
import org.simplejavamail.api.mailer.config.SendingLimitsConfig;
import org.simplejavamail.api.mailer.config.TransportStrategy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.time.Duration;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.function.BiConsumer;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Every choice goes through the real cluster. Only peer lifetimes, free places and SMTP replies are controlled here. */
final class RoutingReplay {
    private static final String ORIGINAL = "<original@example.test>";
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final CountDownLatch greeting = new CountDownLatch(1);
    private final CountDownLatch allowRefusal = new CountDownLatch(1);
    private final CountDownLatch disposed = new CountDownLatch(1);
    private final Map<Mailer, String> identities = new IdentityHashMap<>();
    private final CountDownLatch rateWait = new CountDownLatch(1);
    private final RouteSelectionProbe probe = new RouteSelectionProbe();
    private final AuthenticationFailedException refusal = new AuthenticationFailedException("prior refusal");
    private final ConnectionPoolConfig cluster;
    private final BiConsumer<String, String> observe;
    private final String variant;
    private final List<String> inputs;
    private RecordingSmtpServer a;
    private RecordingSmtpServer b;
    private RecordingSmtpServer c;
    private RecordingSmtpServer outside;
    private Mailer sender;
    private Mailer second;
    private Mailer otherMember;
    private Mailer replacement;
    private MailSubmission pending;
    private LifecycleDelegatingTransport busy;

    RoutingReplay(final String variant, final int waitSeconds, final List<String> inputs, final BiConsumer<String, String> observe) {
        this.variant = variant;
        this.inputs = inputs;
        this.observe = observe;
        cluster = ConnectionPoolConfig.builder()
                .withClusterKey(UUID.randomUUID())
                .withCoreSize(0)
                .withMaxSize(1)
                .withLoadBalancingStrategy(LoadBalancingStrategy.ROUND_ROBIN)
                .withClaimTimeout(Duration.ofSeconds(waitSeconds))
                .build();
    }

    @SuppressWarnings("try")
    void run() throws Exception {
        try (var first = new RecordingSmtpServer((peer, connection) -> {
                 greeting.countDown();
                 await(allowRefusal, "release the first greeting");
                 peer.reply("421 temporarily unavailable");
                 peer.expectClosed();
                 disposed.countDown();
             });
             var peer = new RecordingSmtpServer();
             var other = variant.equals("strict")
                     ? new RecordingSmtpServer((channel, connection) -> channel.reply("421 temporarily unavailable"))
                     : new RecordingSmtpServer();
             var fallback = new RecordingSmtpServer();
             var next = builder(fallback, "outside").buildMailer()) {
            a = first;
            b = peer;
            c = other;
            outside = fallback;
            try {
                register(next);
                for (String input : inputs) {
                    apply(input);
                }
            } finally {
                // Drain the sender before the registrations it borrows, even if a checkpoint failed.
                try (Mailer closeOther = otherMember; Mailer closeB = second;
                     Mailer closeReplacement = replacement; Mailer closeSender = sender) {
                    probe.release();
                    allowRefusal.countDown();
                    if (busy != null) {
                        busy.signalTransportUsed();
                    }
                }
            }
        }
    }

    private void register(final Mailer outsideStage) {
        if (variant.equals("strict")) {
            // C initiates a permissive visit. The next stage is A in the same
            // cluster, with a stricter policy that must still see B's refusal.
            otherMember = builder(a, "A").withConnectionPoolConfig(cluster)
                    .withFailoverMailer(outsideStage, FailoverPolicy.builder().build()).buildMailer();
            identities.put(otherMember, "A");
            registerB();
            registerSender(c, "C", otherMember);
            ((MailerImpl) second).connectionObserver().connectionStarting().failed(refusal);
            if (inputs.contains("inspect")) {
                probe.pauseAfterChecking(second);
            }
            return;
        }

        // Registering B first makes its retirement observable after round robin
        // has chosen it. The eligibility check and choice still run in the pool.
        if (variant.equals("selected")) {
            registerB();
        }
        registerSender(a, "A", outsideStage);
        if (second == null) {
            registerB();
        }
        if (variant.equals("cold") || variant.equals("warm")) {
            registerC();
            if (variant.equals("warm")) {
                borrow(otherMember).signalTransportUsed();
                assertThat(c.connectionCount()).isOne();
            }
        }
    }

    private void registerSender(final RecordingSmtpServer server, final String label, final Mailer stage) {
        final var policy = FailoverPolicy.builder()
                .withFailoverOnAuthenticationFailure(true)
                .withPrimaryRecheckInterval(Duration.ofHours(1))
                .build();
        final var handlers = MailSendHandlers.builder().withProgressObserver(progress -> {
            if ("<followup@example.test>".equals(progress.getInitialMessageId())
                    && progress.getStage() == MailSendProgressStage.WAITING_FOR_RATE_LIMIT) {
                rateWait.countDown();
            }
        }).build();
        sender = probe.build(() -> builder(server, label)
                .withConnectionPoolConfig(cluster)
                .withSendHandlers(handlers)
                .withFailoverMailer(stage, policy)
                .buildMailer());
        identities.put(sender, label);
    }

    private void registerB() {
        second = builder(b, "B").withConnectionPoolConfig(cluster).buildMailer();
        identities.put(second, "B");
    }

    private void registerC() {
        otherMember = builder(c, "C").withConnectionPoolConfig(cluster)
                .withSendingLimitsConfig(SendingLimitsConfig.builder().withMessageRateLimit(1, Duration.ofHours(1)).build())
                .buildMailer();
        identities.put(otherMember, "C");
    }

    private MailerRegularBuilder<?> builder(final RecordingSmtpServer server, final String route) {
        return mail.mailerBuilder()
                .withSMTPServer("localhost", server.port())
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withTransportStrategy(TransportStrategy.SMTP)
                .withEmailOverrides(template(route));
    }

    private Email template(final String route) {
        return mail.emailBuilder().startingBlank().withHeader("X-Route", route).buildEmail();
    }

    private Email message(final String id) {
        return mail.emailBuilder().startingBlank().fixingMessageId(id).from("sender@example.org")
                .to("reader@example.org").withPlainText("invoice").buildEmail();
    }

    private LifecycleDelegatingTransport borrow(final Mailer member) {
        return ((MailerImpl) sender).poolModule().acquireTransport(cluster.getClusterKey(), member.getSession(), true, null);
    }

    private void apply(final String input) throws Exception {
        switch (input) {
            case "inspect":
                pending = sender.async().sendMail(message(ORIGINAL));
                observe.accept("eligibility", probe.wasExcluded() ? "excluded" : "eligible");
                break;
            case "select":
                pending = sender.async().sendMail(message(ORIGINAL));
                checkBinding();
                break;
            case "bind":
                checkBinding();
                break;
            case "occupy-b":
                busy = borrow(second);
                break;
            case "replace-b":
                replacePeer();
                break;
            case "join-c":
                registerC();
                break;
            case "prepare":
                probe.release();
                break;
            case "connect":
                await(greeting, "A started SMTP setup");
                break;
            case "refuse-a":
                allowRefusal.countDown();
                break;
            case "cancel":
                probe.awaitCapacityWait();
                pending.requestCancellation();
                break;
            case "strict":
            case "retired":
            case "no-room":
            case "complete":
                finish();
                break;
            default:
                throw new AssertionError(input);
        }
    }

    private void checkBinding() {
        final var bound = probe.bound();
        final var member = MailerImpl.selectedOwner(bound.getSession());
        assertThat(bound.getConnectionObserver()).isSameAs(member.connectionObserver());
        assertThat(bound.getSendingAllowance()).isSameAs(member.sendingAllowance());
        observe.accept("bound", identities.get(member));
    }

    private void replacePeer() throws Exception {
        final var session = second.getSession();
        await(second.closeAsync(), "retire B");
        replacement = mail.mailerBuilder(session).withConnectionPoolConfig(cluster).withEmailOverrides(template("B2")).buildMailer();
        identities.put(replacement, "B2");
        assertThat(replacement.getSession()).isSameAs(session);
        assertThat(((MailerImpl) replacement).connectionObserver()).isNotSameAs(((MailerImpl) second).connectionObserver());
    }

    private void finish() throws Exception {
        final var outcome = await(pending.getOutcome(), "route result");
        observe.accept("result", destination() + "/" + result(outcome));
        assertThat(a.messages()).isEmpty();
        assertThat(b.messages().size() + c.messages().size() + outside.messages().size()).isEqualTo(outcome.isSuccessful() ? 1 : 0);
        if (inputs.contains("refuse-a")) {
            await(disposed, "A closed after refusing setup");
            assertThat(a.connectionCount()).isOne();
        }
        if (!variant.equals("pair")) {
            assertThat(outside.connectionCount()).isZero();
        }
        if (outcome.isSuccessful()) {
            final var receipt = await(pending.getCompletion(), "accepted receipt");
            assertThat(outcome.getSubmissionReceipt().orElseThrow()).isSameAs(receipt);
            assertThat(receipt.getEmailId()).isEqualTo(ORIGINAL);
        } else {
            assertThat(outcome.getSubmissionReceipt()).isEmpty();
            if (variant.equals("strict")) {
                assertThat(c.connectionCount()).isOne();
            }
        }
        if (variant.equals("warm") || variant.equals("cold")) {
            verifyThirdMember();
        }
        if (replacement != null) {
            verifyReplacement();
        }
    }

    private String destination() {
        if (!b.messages().isEmpty()) {
            return replacement == null ? "B" : "B2";
        }
        if (!c.messages().isEmpty()) {
            return "C";
        }
        if (!outside.messages().isEmpty()) {
            return "outside";
        }
        return "None";
    }

    private String result(final MailSendOutcome outcome) {
        if (outcome.isSuccessfulAndFullyAccepted()) {
            return "Accepted";
        }
        final Throwable failure = outcome.getFailure().orElseThrow();
        if (failure instanceof MailSendCancelledException) {
            return "Cancelled";
        }
        if (failure instanceof MailException && ((MailException) failure).getKind() == MailFailureKind.CAPACITY) {
            return "Capacity";
        }
        if (failure instanceof MailException && ((MailException) failure).getKind() == MailFailureKind.CONNECTION) {
            assertThat(failure).hasRootCause(refusal);
            return "Security";
        }
        throw new AssertionError("Unexpected routing failure", failure);
    }

    private void verifyThirdMember() throws Exception {
        assertThat(c.connectionCount()).isOne();
        assertThat(c.messages()).singleElement().satisfies(body -> assertThat(new String(body, UTF_8))
                .contains("X-Route: C", ORIGINAL).doesNotContain("X-Route: A", "X-Route: B"));
        // A second send must encounter C's spent allowance while B is still occupied.
        final var next = sender.async().sendMail(message("<followup@example.test>"));
        try {
            await(rateWait, "C's sending allowance");
        } finally {
            next.requestCancellation();
        }
        assertThat(await(next.getOutcome(), "cancel followup").getFailure().orElseThrow()).isInstanceOf(MailSendCancelledException.class);
        assertThat(c.messages()).hasSize(1);
    }

    private void verifyReplacement() throws Exception {
        assertThat(b.connectionCount()).isZero();
        allowRefusal.countDown();
        final var fresh = sender.async().sendMail(message("<new@example.test>"));
        assertThat(await(fresh.getCompletion(), "independent route").isFullyAcceptedForSubmission()).isTrue();
        assertThat(b.messages()).singleElement().satisfies(body -> assertThat(new String(body, UTF_8))
                .contains("X-Route: B2", "<new@example.test>").doesNotContain(ORIGINAL));
    }
}
