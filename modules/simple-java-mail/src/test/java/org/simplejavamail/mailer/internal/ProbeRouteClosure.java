package org.simplejavamail.mailer.internal;

import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.MailRouteResult;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.RecordingSmtpServer;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold a QUIT reply while one owner closes. C was already in the captured list. */
@SuppressWarnings("try")
final class ProbeRouteClosure {
    enum Owner { INITIATOR, STAGE, MEMBER }
    private static final SimpleJavaMail MAIL = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());

    private ProbeRouteClosure() {
    }

    /** Hold an earlier stage so both members are still unvisited, in either cluster iteration order. */
    static void closeBeforeEntry(final boolean member, final boolean recipients) throws Exception {
        final var quit = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final UUID cluster = UUID.randomUUID();
        try (var earlier = pauseAtQuit(quit, resume); var a = new RecordingSmtpServer();
             var b = new RecordingSmtpServer(); var c = new RecordingSmtpServer();
             var last = mailer(c, null, UUID.randomUUID());
             var middle = mailer(b, member ? null : last, cluster);
             var first = mailer(a, member ? last : middle, member ? cluster : UUID.randomUUID());
             var initiator = mailer(earlier, first, UUID.randomUUID())) {
            final var pending = inspect(initiator, recipients);
            try {
                await(quit, "earlier stage awaiting QUIT");
                assertThat(earlier.commands()).as("command before B's admission").endsWith("QUIT");
                assertThat(middle.operations().isClosing()).isFalse();
                await(middle.closeAsync(), "B closed before admission");
                assertClosingOwners(first, middle, last, false);
                assertThat(initiator.operations().isClosing()).isFalse();
                assertThat(pending).isNotDone();
            } finally {
                resume.countDown();
            }
            final var report = await(pending, "all captured routes");
            assertThat(report.getRoutes()).hasSize(4);
            assertSuccessful(finding(report, earlier));
            assertSuccessful(finding(report, a));
            assertThat(b.connectionCount()).isZero();
            assertThat(finding(report, b).getResult()).isEmpty();
            assertThat(finding(report, b).getFailureDescription()).contains("no longer available");
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isInterrupted()).isFalse();
            checkLastRoute(report, c, member, recipients);
        }
    }

    static void retireBeforeReply() throws Exception {
        final var waiting = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final var closed = new CountDownLatch(1);
        final UUID cluster = UUID.randomUUID();
        try (var a = new RecordingSmtpServer();
             var b = new RecordingSmtpServer((peer, connection) -> {
                 connection.greet(peer, "250 localhost");
                 connection.expect(peer, "MAIL FROM:<orders@example.org>");
                 peer.reply("250 OK");
                 connection.expect(peer, "RCPT TO:<buyer@example.org>");
                 waiting.countDown();
                 await(resume, "member retiring before receipt");
                 peer.reply("250 accepted");
                 connection.expect(peer, "RSET");
                 peer.reply("250 reset");
                 connection.expect(peer, "QUIT");
                 peer.reply("221 bye");
                 peer.expectClosed();
                 closed.countDown();
             });
             var c = new RecordingSmtpServer();
             var last = mailer(c, null, UUID.randomUUID());
             var member = mailer(b, null, cluster);
             var first = mailer(a, last, cluster)) {
            final var pending = inspect(first, true);
            final CompletableFuture<Void> closing;
            final CompletableFuture<Void> drain;
            try {
                await(waiting, "member awaiting recipient reply");
                assertThat(member.operations().isClosing()).isFalse();
                closing = member.closeAsync();
                assertClosingOwners(first, member, last, false);
                assertThat(b.commands()).as("B pending command").endsWith("RCPT TO:<buyer@example.org>");
                assertThat(c.connectionCount()).isZero();
                drain = pendingDrain(member, "RCPT");
                assertThat(closing).isNotDone();
                assertThat(pending).isNotDone();
            } finally {
                resume.countDown();
            }
            final var report = await(pending, "admitted member finishes");
            await(closed, "dedicated connection closed");
            await(drain, "member scope returned");
            await(closing, "member closes");
            assertThat(report.isSuccessful()).isTrue();
            assertSuccessful(finding(report, b));
            checkLastRoute(report, c, true, true);
        }
    }

    static void check(final Owner owner, final boolean recipients, final ExecutionScenario.Replay replay) throws Exception {
        check(owner, owner, recipients, replay);
    }

    static void check(final Owner owner, final Owner expected, final boolean recipients, final ExecutionScenario.Replay replay)
            throws Exception {
        final var quit = new CountDownLatch(1);
        final var resume = new CountDownLatch(1);
        final UUID cluster = UUID.randomUUID();
        final boolean member = owner == Owner.MEMBER;
        // A -> B -> C depends on B. In {A,B} -> C, B is just a member of A's cluster.
        try (var a = new RecordingSmtpServer(); var b = pauseAtQuit(quit, resume); var c = new RecordingSmtpServer();
             var last = mailer(c, null, UUID.randomUUID());
             var middle = mailer(b, member ? null : last, cluster);
             var first = mailer(a, member ? last : middle, member ? cluster : UUID.randomUUID())) {
            final var pending = inspect(first, recipients);
            final CompletableFuture<Void> closing;
            final CompletableFuture<Void> drain;
            try {
                await(quit, "B awaiting QUIT");
                assertThat(first.operations().isClosing() || middle.operations().isClosing()).isFalse();
                closing = (owner == Owner.INITIATOR ? first : middle).closeAsync();
                assertClosingOwners(first, middle, last, expected == Owner.INITIATOR);
                assertThat(b.commands()).as("B pending command").endsWith("QUIT");
                assertThat(c.connectionCount()).as("C before B's reply").isZero();
                drain = pendingDrain(expected == Owner.INITIATOR ? first : middle, "QUIT");
                if (replay != null && expected == Owner.INITIATOR) {
                    replay.observe("during", drain.isDone() ? "closed" : "pending");
                }
                assertThat(closing).isNotDone();
                assertThat(pending).isNotDone();
            } finally {
                resume.countDown();
            }
            final var report = await(pending, "all captured routes");
            await(drain, "selected owner's operations returned");
            await(closing, "closing owner");
            assertThat(finding(report, b).getStage()).as("B's stage").isEqualTo(expected == Owner.MEMBER ? 1 : 2);
            if (replay != null) {
                replay.observe("peer", c.connectionCount() == 0 ? "skipped" : "contacted");
                ProbeHandoffTest.observeExchange(replay, report, report.getRoutes().indexOf(finding(report, b)));
                if (expected == Owner.INITIATOR) {
                    replay.observe("after", closing.isDone() ? "closed" : "pending");
                }
            }
            assertThat(report.getRoutes()).hasSize(3);
            assertSuccessful(finding(report, a));
            assertSuccessful(finding(report, b));
            assertThat(report.isSuccessful()).isEqualTo(expected == Owner.MEMBER);
            assertThat(report.isInterrupted()).isFalse();
            checkLastRoute(report, c, expected == Owner.MEMBER, recipients);
        }
    }

    private static void assertClosingOwners(final MailerImpl first, final MailerImpl middle, final MailerImpl last,
            final boolean closingFirst) {
        assertThat(first.operations().isClosing()).as("A closing").isEqualTo(closingFirst);
        assertThat(middle.operations().isClosing()).as("B closing").isEqualTo(!closingFirst);
        assertThat(last.operations().isClosing()).as("C closing").isFalse();
    }

    /** A public close can still be waiting for cleanup after the logical operation has already escaped. */
    private static CompletableFuture<Void> pendingDrain(final MailerImpl owner, final String command) {
        assertThat(owner.operations().isClosing()).isTrue();
        final var drain = owner.operations().shutdown();
        assertThat(drain).as("selected owner drained before B's %s reply", command).isNotDone();
        return drain;
    }

    private static CompletableFuture<? extends MailRouteReport<?>> inspect(final Mailer first, final boolean recipients) {
        final var probe = first.async().probe().allRoutes();
        final var invoice = MAIL.emailBuilder().startingBlank().from("orders@example.org").to("buyer@example.org").buildEmail();
        return recipients ? probe.recipients(invoice) : probe.connection();
    }

    private static void checkLastRoute(final MailRouteReport<?> report, final RecordingSmtpServer relay,
            final boolean eligible, final boolean recipients) {
        final var next = finding(report, relay);
        if (eligible) {
            assertSuccessful(next);
            assertThat(relay.connectionCount()).isOne();
            if (recipients) {
                assertThat(relay.commands()).contains("RCPT TO:<buyer@example.org>");
            }
        } else {
            assertThat(relay.connectionCount()).isZero();
            assertThat(next.getResult()).isEmpty();
            assertThat(next.getFailureDescription()).contains("no longer available");
        }
    }

    private static MailRouteResult<?> finding(final MailRouteReport<?> report, final RecordingSmtpServer relay) {
        return report.getRoutes().stream().filter(route -> route.getSmtpPort() == relay.port()).findFirst().orElseThrow();
    }

    private static void assertSuccessful(final MailRouteResult<?> finding) {
        final var result = finding.getResult().orElseThrow();
        assertThat(result instanceof SmtpConnectionReport ? ((SmtpConnectionReport) result).isSuccessful()
                : ((SmtpRecipientProbeReport) result).isSuccessful()).isTrue();
    }

    private static RecordingSmtpServer pauseAtQuit(final CountDownLatch quit, final CountDownLatch resume) throws Exception {
        return new RecordingSmtpServer((peer, connection) -> {
            connection.greet(peer, "250 localhost");
            connection.acceptMessages(peer, ignored -> "250 OK", () -> {
                quit.countDown();
                await(resume, "allow the admitted relay to finish");
            });
        });
    }

    private static MailerImpl mailer(final RecordingSmtpServer relay, final Mailer next, final UUID cluster) {
        final var builder = MAIL.mailerBuilder().withSMTPServer("localhost", relay.port())
                .withProperty("mail.smtp.localhost", "probe.example.test")
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).withClusterKey(cluster).build());
        if (next != null) {
            builder.withFailoverMailer(next, FailoverPolicy.builder().build());
        }
        return (MailerImpl) builder.buildMailer();
    }
}
