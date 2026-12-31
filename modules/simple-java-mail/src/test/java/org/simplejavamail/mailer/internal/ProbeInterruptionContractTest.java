package org.simplejavamail.mailer.internal;

import jakarta.mail.Authenticator;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailRouteReport;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.SmtpConnectionPhase;
import org.simplejavamail.api.mailer.SmtpConnectionReport;
import org.simplejavamail.api.mailer.SmtpRecipientProbeReport;
import org.simplejavamail.api.mailer.SmtpRecipientStatus;
import org.simplejavamail.api.mailer.SmtpServerResponse;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import testutil.ConfigLoaderTestHelper;
import testutil.smtp.ScriptedSmtpServer;
import testutil.smtp.SmtpConversation;

import javax.net.SocketFactory;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.ACCEPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.NOT_ATTEMPTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.PERMANENTLY_REJECTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.TEMPORARILY_REJECTED;
import static org.simplejavamail.api.mailer.SmtpRecipientStatus.UNKNOWN;

/** Compare the work done on the wire with both reports, including when socket teardown clears interruption. */
@Timeout(25)
class ProbeInterruptionContractTest {
    private static final String MAIL = "MAIL FROM:<sender@example.org>";
    private static final String FIRST = "RCPT TO:<first@example.org>";
    private static final String MIDDLE = "RCPT TO:<delayed@example.org>";
    private static final String AUDITOR = "RCPT TO:<auditor@example.org>";
    private static final String LAST = "RCPT TO:<last@example.org>";
    private static final SimpleJavaMail FACTORY = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private static final Email SAMPLE = FACTORY.emailBuilder().startingBlank().from("sender@example.org")
            .to("first@example.org").to("last@example.org").buildEmail();

    enum Probe { CONNECTION, RECIPIENTS }
    enum Route { DIRECT, ALL }
    enum Execution { SYNC, ASYNC }
    enum BeforeRead { GREETING, GREETING_FAILURE, LOGIN_ANSWER }

    static final class RelayInspection {
        final MailRouteReport<SmtpRecipientProbeReport> report;
        final boolean peerContacted;

        private RelayInspection(final MailRouteReport<SmtpRecipientProbeReport> report, final boolean peerContacted) {
            this.report = report;
            this.peerContacted = peerContacted;
        }
    }

    /** The replay compares peer activity independently from what the report says about that route. */
    static RelayInspection inspectRelays(final boolean interruptLastReply) throws Exception {
        final var executor = new ProbeExecutor();
        final var primary = new Relay(interruptLastReply ? Event.LAST_REPLY : Event.HEALTHY, true);
        final var peer = new Relay(Event.HEALTHY, false);
        final MailRouteReport<SmtpRecipientProbeReport> report;
        try (var nextRelay = new ScriptedSmtpServer(US_ASCII, peer::serve);
             var firstRelay = new ScriptedSmtpServer(US_ASCII, primary::serve);
             var next = peer.mailer(nextRelay.port(), executor, null);
             var first = primary.mailer(firstRelay.port(), executor, next)) {
            try {
                report = first.sync().probe().withAuthentication().withEnvelopeSender("sender@example.org")
                        .allRoutes().recipients(List.of(FACTORY.recipientBuilder().to("last@example.org")));
            } finally {
                Thread.interrupted();
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
        assertThat(primary.commands).containsExactly(MAIL, LAST, "RSET", "QUIT");
        assertThat(primary.consumed).isEqualTo(interruptLastReply);
        return new RelayInspection(report, peer.connections.get() > 0);
    }

    private static MailRouteReport<SmtpRecipientProbeReport> inspectWithoutLogin(final Relay primary, final Relay peer,
            final Function<Mailer, MailRouteReport<SmtpRecipientProbeReport>> inspect) throws Exception {
        final var executor = new ProbeExecutor();
        final MailRouteReport<SmtpRecipientProbeReport> report;
        final boolean restored;
        try (var nextRelay = new ScriptedSmtpServer(US_ASCII, peer::serveWithoutLogin);
             var firstRelay = new ScriptedSmtpServer(US_ASCII, primary::serveWithoutLogin);
             var next = peer.mailer(nextRelay.port(), executor, null);
             var first = primary.mailer(firstRelay.port(), executor, next)) {
            try {
                report = inspect.apply(first);
            } finally {
                restored = Thread.interrupted();
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
        assertThat(report.getRoutes()).hasSize(2);
        assertThat(restored).as("inspection thread").isEqualTo(report.isInterrupted());
        return report;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void resetWriteAfterMiddleRefusalPreservesTheReplyAndInterruption(final boolean interrupt) throws Exception {
        final var primary = new Relay(Event.HEALTHY, false);
        primary.refuseMiddle = true;
        primary.interruptOnReplyTo = interrupt ? MIDDLE : null;
        primary.clearOnWrite = "RSET";
        final var peer = new Relay(Event.HEALTHY, false);
        final var sample = List.of(FACTORY.recipientBuilder().to("first@example.org"),
                FACTORY.recipientBuilder().to("delayed@example.org"), FACTORY.recipientBuilder().to("auditor@example.org"));
        final var report = inspectWithoutLogin(primary, peer, first -> first.sync().probe()
                .withEnvelopeSender("sender@example.org").allRoutes().recipients(sample));
        final var result = report.getRoutes().get(0).getResult().orElseThrow();
        final var complete = List.of(MAIL, FIRST, MIDDLE, AUDITOR, "RSET", "QUIT");
        assertThat(primary.consumed).as("consumed while writing RSET").isEqualTo(interrupt);
        assertThat(primary.commands).containsExactlyElementsOf(interrupt ? List.of(MAIL, FIRST, MIDDLE, "RSET", "QUIT") : complete);
        assertThat(result.isInterrupted()).isEqualTo(interrupt);
        assertThat(result.getConnectionReport().isInterrupted()).isFalse();
        assertThat(result.getConnectionReport().getGreeting()).isEqualTo(SmtpConversation.GREETING);
        assertThat(result.getConnectionReport().getBeforeTls()).isPresent();
        assertThat(result.getResetResponse().orElseThrow().getReturnCode()).isEqualTo(250);
        assertThat(result.getRecipientResults()).extracting(answer -> answer.getRcptStatus())
                .containsExactly(ACCEPTED, TEMPORARILY_REJECTED, interrupt ? NOT_ATTEMPTED : ACCEPTED);
        assertThat(result.getRecipientResults()).extracting(answer -> answer.getRcptResponse().map(SmtpServerResponse::getReturnCode).orElse(0))
                .containsExactly(250, 450, interrupt ? 0 : 250);
        assertThat(result.isSuccessful()).isFalse();
        assertThat(report.isSuccessful()).isFalse();
        final var next = report.getRoutes().get(1).getResult();
        assertAll(
                () -> assertThat(report.isInterrupted()).isEqualTo(interrupt),
                () -> assertThat(peer.connections).hasValue(interrupt ? 0 : 1),
                () -> assertThat(peer.sockets).hasValue(interrupt ? 0 : 1),
                () -> assertThat(peer.commands).containsExactlyElementsOf(interrupt ? List.of() : complete));
        if (interrupt) {
            assertThat(result.getFailureDescription()).contains("interrupted");
            assertThat(next).isEmpty();
        } else {
            assertThat(next.orElseThrow().isSuccessful()).isTrue();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void quitWriteAfterEhloCannotRestartTheInspection(final boolean interrupt) throws Exception {
        final var primary = new Relay(Event.HEALTHY, false);
        primary.interruptOnReplyTo = interrupt ? "EHLO" : null;
        primary.clearOnWrite = "QUIT";
        final var peer = new Relay(Event.HEALTHY, false);
        final var report = inspectWithoutLogin(primary, peer, first -> first.sync().probe().allRoutes().recipients(SAMPLE));
        final var result = report.getRoutes().get(0).getResult().orElseThrow();
        assertThat(primary.consumed).as("consumed while writing QUIT").isEqualTo(interrupt);
        assertThat(result.getConnectionReport().getBeforeTls().orElseThrow().supports("X-REPLY")).isTrue();
        assertThat(primary.commands).containsExactlyElementsOf(interrupt ? List.of("QUIT") : List.of(MAIL, FIRST, LAST, "RSET", "QUIT"));
        assertThat(result.getRecipientResults()).extracting(answer -> answer.getRcptStatus())
                .containsExactlyElementsOf(interrupt ? List.of(NOT_ATTEMPTED, NOT_ATTEMPTED) : List.of(ACCEPTED, ACCEPTED));
        assertAll(
                () -> assertThat(result.isSuccessful()).isEqualTo(!interrupt),
                () -> assertThat(report.isSuccessful()).isEqualTo(!interrupt),
                () -> assertThat(report.isInterrupted()).isEqualTo(interrupt),
                () -> assertThat(report.getRoutes().get(1).getResult().isEmpty()).isEqualTo(interrupt),
                () -> assertThat(peer.connections).hasValue(interrupt ? 0 : 1),
                () -> assertThat(peer.commands).containsExactlyElementsOf(interrupt ? List.of() : primary.commands));
    }

    @ParameterizedTest
    @ValueSource(strings = {"greeting", "fallback", "upgrade", "login", "challenge", "healthy"})
    void onlyAnActiveProbeCanBeginAnotherSetupCommand(final String boundary) throws Exception {
        checkSetup(boundary, null);
    }

    @Test
    void theSameWorkerCanStartAFreshProbeAfterAnInterruptedGreeting() throws Exception {
        final var executor = new ProbeExecutor();
        final var stopped = new Relay(Event.HEALTHY, false);
        final var healthy = new Relay(Event.HEALTHY, false);
        stopped.beforeRead = BeforeRead.GREETING;
        try (var a = new ScriptedSmtpServer(1, stopped::servePendingReply);
             var b = new ScriptedSmtpServer(1, healthy::serve);
             var first = stopped.mailer(a.port(), executor, null);
             var second = healthy.mailer(b.port(), executor, null)) {
            final var one = first.async().probe().withAuthentication().connection();
            assertThat(ReplayBarrier.await(one, "interrupted greeting").isSuccessful()).isFalse();
            assertThat(ReplayBarrier.await(executor.interrupted, "interruption on return")).isTrue();
            final var two = second.async().probe().withAuthentication().connection();
            assertThat(ReplayBarrier.await(two, "new check").isSuccessful()).isTrue();
            assertThat(stopped.caller).isNotNull().isSameAs(healthy.caller);
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
    }

    static Stream<Arguments> incomingStops() {
        return Stream.of(Execution.values()).flatMap(execution -> Stream.of(Route.values()).flatMap(route ->
                Stream.of(Probe.values()).flatMap(probe -> Stream.of(BeforeRead.values())
                        .map(read -> Arguments.of(execution, route, probe, read)))));
    }

    /** A socket can return interrupted, then clear the flag inside the next read. Finish that read only. */
    @ParameterizedTest(name = "{0} {1} {2} {3}")
    @MethodSource("incomingStops")
    void stopBeforeReplyCannotBeConsumedByTheRead(final Execution execution, final Route route, final Probe probe,
            final BeforeRead read) throws Exception {
        final var executor = new ProbeExecutor();
        final var first = new Relay(Event.HEALTHY, false);
        final var peer = new Relay(Event.HEALTHY, false);
        first.beforeRead = read;
        final Object result;
        final boolean restored;
        try (var nextRelay = new ScriptedSmtpServer(US_ASCII, peer::serve);
             var firstRelay = new ScriptedSmtpServer(1, first::servePendingReply);
             var next = peer.mailer(nextRelay.port(), executor, null);
             var mailer = first.mailer(firstRelay.port(), executor, next)) {
            try {
                result = execute(mailer, execution, route, probe);
            } finally {
                if (execution == Execution.SYNC) {
                    executor.interrupted.complete(Thread.interrupted());
                }
            }
            restored = ReplayBarrier.await(executor.interrupted, "interrupted worker returned");
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
        assertThat(first.consumed).as("cleared at entry to the pending read").isTrue();
        assertThat(first.commands).as("first forbidden command").containsExactlyElementsOf(
                read == BeforeRead.LOGIN_ANSWER ? List.of("EHLO", "AUTH", "first answer") : List.of());
        assertThat(first.closed).hasValue(1);
        assertThat(restored).isTrue();
        peer.verifyActivity(probe, false);
        final Object destination;
        if (route == Route.ALL) {
            final var report = (MailRouteReport<?>) result;
            assertThat(report.isSuccessful()).isFalse();
            assertThat(report.isInterrupted()).isTrue();
            assertThat(report.getRoutes().get(1).getResult()).isEmpty();
            destination = report.getRoutes().get(0).getResult().orElseThrow();
        } else {
            destination = result;
        }
        final var setup = probe == Probe.CONNECTION ? (SmtpConnectionReport) destination
                : ((SmtpRecipientProbeReport) destination).getConnectionReport();
        assertThat(setup.isSuccessful()).isFalse();
        assertThat(setup.isInterrupted()).as("incomplete setup").isTrue();
        if (read == BeforeRead.GREETING_FAILURE) {
            assertThat(setup.getFailurePhase()).isEqualTo(SmtpConnectionPhase.GREETING);
        } else {
            assertThat(setup.getGreeting()).isNotBlank();
        }
        if (probe == Probe.RECIPIENTS) {
            assertThat(((SmtpRecipientProbeReport) destination).isInterrupted()).isTrue();
            assertThat(((SmtpRecipientProbeReport) destination).getRecipientResults())
                    .extracting(r -> r.getRcptStatus()).containsExactly(NOT_ATTEMPTED, NOT_ATTEMPTED);
        }
    }

    static void checkSetup(final String boundary, final ExecutionScenario.Replay replay) throws Exception {
        final var executor = new ProbeExecutor();
        final var primary = new Relay(Event.HEALTHY, true);
        final var peer = new Relay(Event.HEALTHY, false);
        final var visited = new ArrayList<String>();
        primary.clearBeforeLogin = boundary.equals("login");
        final MailRouteReport<SmtpConnectionReport> report;
        final boolean restored;
        try (var nextRelay = new ScriptedSmtpServer(US_ASCII, peer::serve);
             var firstRelay = new ScriptedSmtpServer(1, smtp -> primary.checkSetup(smtp, boundary, visited));
             var next = peer.mailer(nextRelay.port(), executor, null);
             var first = primary.mailer(firstRelay.port(), executor, next)) {
            if (boundary.equals("upgrade")) {
                first.getSession().getProperties().setProperty("mail.smtp.starttls.enable", "true");
            }
            try {
                report = first.sync().probe().withAuthentication().allRoutes().connection();
            } finally {
                restored = Thread.interrupted();
            }
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
        final boolean healthy = boundary.equals("healthy");
        if (replay != null) {
            replay.observe("command", visited.contains("AUTH") ? "issued" : "skipped");
            replay.observe("next", peer.credentials.get() == 0 ? "skipped" : "requested");
            replay.observe("outcome", report.isInterrupted() ? "interrupted" : "reported");
        }
        final var expected = new ArrayList<String>();
        if (!boundary.equals("greeting")) { expected.add("EHLO"); }
        if (healthy || boundary.equals("challenge")) { expected.add("AUTH"); }
        if (healthy) { expected.add("answer"); }
        final var setup = report.getRoutes().get(0).getResult().orElseThrow();
        assertThat(visited).as("new work on the first relay").isEqualTo(expected);
        assertThat(primary.clearedBeforeLogin).as("provider consumed the flag before AUTH").isEqualTo(primary.clearBeforeLogin);
        assertThat(primary.closed).hasValue(1);
        assertThat(peer.connections).hasValue(healthy ? 1 : 0);
        assertThat(setup.isInterrupted()).isEqualTo(!healthy);
        assertThat(setup.isAuthenticated()).isEqualTo(healthy);
        assertThat(setup.isStartTlsAttempted()).as("a skipped upgrade was never attempted").isFalse();
        assertThat(setup.getAuthenticationMechanism()).isEqualTo(healthy || boundary.equals("challenge") ? "LOGIN" : null);
        assertThat(setup.getGreeting()).isNotBlank();
        assertThat(setup.getFailurePhase()).isNull();
        assertThat(report.isSuccessful()).isEqualTo(healthy);
        assertThat(report.isInterrupted()).isEqualTo(!healthy);
        assertThat(restored).isEqualTo(!healthy);
    }

    enum Event {
        HEALTHY, WORKER_FAILURE, WORKER_EXECUTION_FAILURE, REFUSAL, TIMEOUT,
        TOKEN_RETURN, TOKEN_THROW, AUTH, SENDER, SENDER_REFUSED, FIRST_REPLY, LAST_REPLY,
        LAST_REFUSED, RESET, RESET_REFUSED, QUIT, QUIT_REFUSED, LOST_REPLY, LOST_RESET, LOST_QUIT,
        DESTINATION_RELEASE, INITIATOR_RELEASE;

        boolean credentialsOnly() {
            return this == TOKEN_RETURN || this == TOKEN_THROW || this == WORKER_FAILURE || this == WORKER_EXECUTION_FAILURE;
        }

        boolean interrupts() {
            return this != HEALTHY && this != WORKER_FAILURE && this != WORKER_EXECUTION_FAILURE && this != REFUSAL && this != TIMEOUT;
        }

        boolean envelope() {
            return this == SENDER || this == SENDER_REFUSED || this == FIRST_REPLY || this == LAST_REPLY
                    || this == LAST_REFUSED || this == RESET || this == RESET_REFUSED || this == LOST_RESET
                    || this == LOST_REPLY || this == REFUSAL || this == TIMEOUT;
        }
    }

    static Stream<Arguments> exchanges() {
        final Stream.Builder<Arguments> cases = Stream.builder();
        for (Execution execution : Execution.values()) {
            for (Route route : Route.values()) {
                for (Probe probe : Probe.values()) {
                    for (Event event : Event.values()) {
                        if (probe == Probe.CONNECTION && event.envelope() || route == Route.DIRECT && event == Event.INITIATOR_RELEASE) {
                            continue;
                        }
                        cases.add(Arguments.of(execution, route, probe, event, false));
                        if (!event.credentialsOnly() && event != Event.DESTINATION_RELEASE && event != Event.INITIATOR_RELEASE) {
                            cases.add(Arguments.of(execution, route, probe, event, true));
                        }
                    }
                }
            }
        }
        return cases.build();
    }

    @ParameterizedTest(name = "{0} {1} {2} {3} consume={4}")
    @MethodSource("exchanges")
    void inspect(final Execution execution, final Route route, final Probe probe, final Event event, final boolean consume) throws Exception {
        final var executor = new ProbeExecutor();
        final var primary = new Relay(event == Event.INITIATOR_RELEASE ? Event.HEALTHY : event, consume);
        final var peer = new Relay(event == Event.INITIATOR_RELEASE ? event : Event.HEALTHY, false);
        final Object result;
        final boolean interrupted;
        try (var nextRelay = new ScriptedSmtpServer(US_ASCII, peer::serve);
             var firstRelay = new ScriptedSmtpServer(US_ASCII, primary::serve);
             var next = peer.mailer(nextRelay.port(), executor, null);
             var first = primary.mailer(firstRelay.port(), executor, next)) {
            primary.release = first.operations();
            peer.release = first.operations();
            try {
                result = execute(first, execution, route, probe);
            } finally {
                if (execution == Execution.SYNC) {
                    executor.interrupted.complete(Thread.interrupted());
                }
            }
            interrupted = ReplayBarrier.await(executor.interrupted, "probe thread returned");
        } finally {
            executor.shutdownNow();
            ReplayBarrier.awaitTermination(executor);
        }
        final boolean visit = route == Route.ALL && (!event.interrupts() || event == Event.INITIATOR_RELEASE);
        assertAll(
                () -> primary.verifyActivity(probe, true),
                () -> peer.verifyActivity(probe, visit),
                () -> assertThat(interrupted).as("inspection thread interrupted on return").isEqualTo(event.interrupts()),
                () -> verifyReport(result, route, event, probe, visit));
    }

    private static Object execute(final MailerImpl first, final Execution execution, final Route route, final Probe probe) throws Exception {
        if (execution == Execution.ASYNC) {
            final var request = first.async().probe().withAuthentication();
            final var target = route == Route.ALL ? request.allRoutes() : request;
            return ReplayBarrier.await((CompletableFuture<?>) (probe == Probe.CONNECTION ? target.connection() : target.recipients(SAMPLE)), "async probe");
        }
        final var request = first.sync().probe().withAuthentication();
        final var target = route == Route.ALL ? request.allRoutes() : request;
        return probe == Probe.CONNECTION ? target.connection() : target.recipients(SAMPLE);
    }

    private static final class ProbeExecutor extends ThreadPoolExecutor {
        private final CompletableFuture<Boolean> interrupted = new CompletableFuture<>();

        ProbeExecutor() {
            super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        protected void afterExecute(final Runnable task, final Throwable failure) {
            interrupted.complete(Thread.currentThread().isInterrupted());
        }
    }

    private static void verifyReport(final Object result, final Route route, final Event event, final Probe probe, final boolean visit) {
        if (route == Route.DIRECT) {
            verifyDestination(result, event, probe);
            return;
        }
        final var report = (MailRouteReport<?>) result;
        assertThat(report.getRoutes()).hasSize(2);
        final var peer = report.getRoutes().get(1);
        assertAll(
                () -> assertThat(report.isInterrupted()).as("aggregate interruption").isEqualTo(event.interrupts()),
                () -> assertThat(report.isSuccessful()).as("aggregate success").isEqualTo(event == Event.HEALTHY),
                () -> verifyDestination(report.getRoutes().get(0).getResult().orElseThrow(), event, probe),
                () -> {
                    if (visit) {
                        verifyDestination(peer.getResult().orElseThrow(), Event.HEALTHY, probe);
                    } else {
                        assertThat(peer.getResult()).as("skipped peer").isEmpty();
                        assertThat(peer.getFailureDescription()).contains("interrupted");
                    }
                });
    }

    private static void verifyDestination(final Object result, final Event event, final Probe probe) {
        final boolean successful = event == Event.HEALTHY || event == Event.INITIATOR_RELEASE;
        final boolean interrupted = event.interrupts() && event != Event.INITIATOR_RELEASE;
        final SmtpConnectionReport setup;
        if (probe == Probe.RECIPIENTS) {
            final var report = (SmtpRecipientProbeReport) result;
            verifyEnvelope(report, event);
            assertThat(report.isInterrupted()).as("recipient probe").isEqualTo(interrupted);
            assertThat(report.isSuccessful()).as("recipient probe success").isEqualTo(successful);
            setup = report.getConnectionReport();
        } else {
            setup = (SmtpConnectionReport) result;
            assertThat(setup.isSuccessful()).as("connection probe success").isEqualTo(successful);
        }
        assertThat(setup.isInterrupted()).as("connection probe or unfinished login")
                .isEqualTo(interrupted && (probe == Probe.CONNECTION || event.credentialsOnly()));
        assertThat(setup.isAuthenticated()).isEqualTo(!event.credentialsOnly());
        assertThat(setup.isConnected()).isEqualTo(!event.credentialsOnly());
        if (event == Event.QUIT_REFUSED || event == Event.LOST_QUIT) {
            assertThat(setup.getFailurePhase()).isEqualTo(SmtpConnectionPhase.CLOSE);
        } else if (event.interrupts()) {
            assertThat(setup.getFailurePhase()).isNull();
        }
    }

    private static void verifyEnvelope(final SmtpRecipientProbeReport report, final Event event) {
        final boolean sender = !event.credentialsOnly() && event != Event.AUTH;
        final boolean first = sender && event != Event.SENDER && event != Event.SENDER_REFUSED;
        final boolean last = first && event != Event.FIRST_REPLY;
        final boolean lost = event == Event.LOST_REPLY || event == Event.TIMEOUT;
        final boolean reset = sender && !lost && event != Event.SENDER_REFUSED && event != Event.LOST_RESET;
        assertThat(report.getSenderResponse().map(SmtpServerResponse::getReturnCode).orElse(0))
                .isEqualTo(!sender ? 0 : event == Event.SENDER_REFUSED ? 550 : 250);
        assertThat(report.getResetResponse().map(SmtpServerResponse::getReturnCode).orElse(0))
                .isEqualTo(!reset ? 0 : event == Event.RESET_REFUSED ? 451 : 250);
        final SmtpRecipientStatus finalStatus = !last ? NOT_ATTEMPTED : lost ? UNKNOWN
                : event == Event.LAST_REFUSED || event == Event.REFUSAL ? PERMANENTLY_REJECTED : ACCEPTED;
        final var replies = report.getRecipientResults();
        assertThat(replies).extracting(r -> r.getEnvelopeAddress()).containsExactly("first@example.org", "last@example.org");
        assertThat(replies).extracting(r -> r.getRcptStatus()).containsExactly(first ? ACCEPTED : NOT_ATTEMPTED, finalStatus);
        assertThat(replies.get(0).getRcptResponse().map(SmtpServerResponse::getReturnCode).orElse(0)).isEqualTo(first ? 250 : 0);
        assertThat(replies.get(1).getRcptResponse().map(SmtpServerResponse::getReturnCode).orElse(0))
                .isEqualTo(!last || lost ? 0 : finalStatus == ACCEPTED ? 251 : 550);
    }

    private static final class Relay extends SocketFactory {
        private final Event event;
        private final boolean consume;
        private final AtomicInteger credentials = new AtomicInteger();
        private final AtomicInteger sockets = new AtomicInteger();
        private final AtomicInteger connections = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private final List<String> commands = new ArrayList<>();
        private volatile Thread caller;
        private volatile MailSendOperations release;
        private volatile boolean lost;
        private volatile boolean consumed;
        private boolean clearBeforeLogin;
        private boolean clearedBeforeLogin;
        private boolean refuseMiddle;
        private String interruptOnReplyTo;
        private String clearOnWrite;
        private volatile boolean interruptOnRead;
        private BeforeRead beforeRead;

        private Relay(final Event event, final boolean consume) {
            this.event = event;
            this.consume = consume;
        }

        private MailerImpl mailer(final int port, final ProbeExecutor executor, final Mailer next) {
            final var properties = new Properties() {
                @Override public String getProperty(final String key) {
                    // Angus chooses a mechanism after reading EHLO but before writing AUTH.
                    if (clearBeforeLogin && "mail.smtp.auth.mechanisms".equals(key)) {
                        clearedBeforeLogin |= Thread.interrupted();
                    }
                    return super.getProperty(key);
                }
            };
            properties.setProperty("mail.transport.protocol", "smtp");
            properties.setProperty("mail.smtp.host", "localhost");
            properties.setProperty("mail.smtp.port", Integer.toString(port));
            properties.setProperty("mail.smtp.localhost", "probe.example.test");
            properties.setProperty("mail.smtp.user", "probe");
            properties.setProperty("mail.smtp.timeout", "5000");
            final var session = Session.getInstance(properties, new Authenticator() {
                @Override protected PasswordAuthentication getPasswordAuthentication() { return requestCredentials(); }
            });
            final var transport = new Properties();
            transport.put("mail.smtp.socketFactory", this);
            final var builder = FACTORY.mailerBuilder(session).withProperties(transport)
                    .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                    .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
            if (next != null) {
                builder.withFailoverMailer(next, FailoverPolicy.builder().build());
            }
            return (MailerImpl) builder.buildMailer();
        }

        private PasswordAuthentication requestCredentials() {
            credentials.incrementAndGet();
            caller = Thread.currentThread();
            if (event == Event.WORKER_FAILURE) {
                throw new CompletionException(new InterruptedException("another worker"));
            }
            if (event == Event.WORKER_EXECUTION_FAILURE) {
                throw new IllegalStateException(new ExecutionException(new InterruptedException("another worker")));
            }
            if (event == Event.TOKEN_RETURN || event == Event.TOKEN_THROW) {
                caller.interrupt();
                if (event == Event.TOKEN_THROW) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException stopped) {
                        throw new IllegalStateException("credentials interrupted", stopped);
                    }
                    throw new AssertionError("wait did not consume interruption");
                }
            }
            return new PasswordAuthentication("probe", "synthetic");
        }

        /** Interrupt on the client thread while reading the reply, before it could issue the next command. */
        private void checkSetup(final SmtpConversation peer, final String boundary, final List<String> visited) throws Exception {
            interruptOnRead = boundary.equals("greeting");
            peer.reply(SmtpConversation.GREETING);
            if (!observeCommand(peer, "EHLO", visited)) { return; }
            interruptOnRead = List.of("fallback", "upgrade", "login").contains(boundary);
            if (boundary.equals("fallback")) {
                peer.reply("500 use HELO");
                if (observeCommand(peer, "HELO", visited)) { peer.reply("500 stopped"); }
                return;
            }
            if (boundary.equals("upgrade")) {
                peer.reply("250-localhost\r\n250 STARTTLS");
                if (observeCommand(peer, "STARTTLS", visited)) { peer.reply("454 stopped"); }
                return;
            }
            peer.reply("250-localhost\r\n250 AUTH LOGIN");
            if (!observeCommand(peer, "AUTH", visited)) { return; }
            interruptOnRead = boundary.equals("challenge");
            peer.reply("334 VXNlcm5hbWU6");
            if (peer.readLine() == null) { return; }
            visited.add("answer");
            peer.reply("334 UGFzc3dvcmQ6");
            assertThat(peer.readLine()).isNotBlank();
            peer.reply("235 authenticated");
            peer.quit();
        }

        private boolean observeCommand(final SmtpConversation peer, final String verb, final List<String> visited) throws IOException {
            final String command = peer.readLine();
            if (command == null) { return false; }
            if (command.equals("QUIT")) {
                peer.reply("221 bye");
                return false;
            }
            assertThat(command.split(" ")[0]).isEqualTo(verb);
            visited.add(verb);
            return true;
        }

        private void servePendingReply(final SmtpConversation peer) throws Exception {
            peer.reply(SmtpConversation.GREETING);
            if (!observeCommand(peer, "EHLO", commands)) { return; }
            peer.reply("250-localhost\r\n250 AUTH LOGIN");
            if (!observeCommand(peer, "AUTH", commands)) { return; }
            peer.reply("334 VXNlcm5hbWU6");
            if (peer.readLine() == null) { return; }
            commands.add("first answer");
            peer.reply("334 UGFzc3dvcmQ6");
            final String next = peer.readLine();
            if (next != null && !next.equals("QUIT")) {
                commands.add("second answer");
                peer.reply("235 authenticated");
                serveCommands(peer);
            }
        }

        private void serve(final SmtpConversation peer) throws Exception {
            connections.incrementAndGet();
            peer.greet("250-localhost\r\n250 AUTH LOGIN");
            if (event == Event.AUTH) {
                // Both replies to LOGIN have already been written. The final confirmation is still in flight.
                peer.expect("AUTH LOGIN");
                peer.reply("334 VXNlcm5hbWU6");
                assertThat(peer.readLine()).isNotBlank();
                peer.reply("334 UGFzc3dvcmQ6");
                assertThat(peer.readLine()).isNotBlank();
                interruptOnRead = true;
                peer.reply("235 authenticated");
            } else {
                peer.authenticate();
            }
            serveCommands(peer);
        }

        private void serveWithoutLogin(final SmtpConversation peer) throws Exception {
            connections.incrementAndGet();
            peer.reply(SmtpConversation.GREETING);
            peer.expect("EHLO probe.example.test");
            interruptOnRead = "EHLO".equals(interruptOnReplyTo);
            peer.reply("250-localhost\r\n250 X-REPLY");
            serveCommands(peer);
        }

        private void serveCommands(final SmtpConversation peer) throws Exception {
            String command;
            while ((command = peer.readLine()) != null) {
                commands.add(command);
                if (command.equals("QUIT")) {
                    finish(peer);
                    peer.expectClosed();
                    return;
                }
                reply(peer, command);
            }
        }

        private void reply(final SmtpConversation peer, final String command) {
            switch (command) {
                case MAIL:
                    interruptAt(Event.SENDER, Event.SENDER_REFUSED);
                    peer.reply(event == Event.SENDER_REFUSED ? "550 denied" : "250 sender");
                    break;
                case FIRST:
                    interruptAt(Event.FIRST_REPLY);
                    peer.reply("250 first");
                    break;
                case MIDDLE:
                    interruptOnRead = MIDDLE.equals(interruptOnReplyTo);
                    peer.reply(refuseMiddle ? "450 try again" : "250 accepted");
                    break;
                case AUDITOR:
                    peer.reply("250 accepted");
                    break;
                case LAST:
                    lost = event == Event.LOST_REPLY || event == Event.TIMEOUT;
                    interruptAt(Event.LAST_REPLY, Event.LAST_REFUSED, Event.LOST_REPLY);
                    peer.reply(event == Event.LAST_REFUSED || event == Event.REFUSAL ? "550 refused" : "251 forward");
                    break;
                case "RSET":
                    lost = event == Event.LOST_RESET;
                    interruptAt(Event.RESET, Event.RESET_REFUSED, Event.LOST_RESET);
                    peer.reply(event == Event.RESET_REFUSED ? "451 failed" : "250 reset");
                    break;
                default:
                    throw new AssertionError("unexpected command " + command);
            }
        }

        private void interruptAt(final Event... boundaries) {
            if (List.of(boundaries).contains(event)) {
                caller.interrupt();
            }
        }

        private void finish(final SmtpConversation peer) throws Exception {
            if (event == Event.DESTINATION_RELEASE || event == Event.INITIATOR_RELEASE) {
                synchronized (release) {
                    peer.reply("221 bye");
                    ReplayBarrier.awaitMonitor(caller, release, MailSendOperations.class, "finished");
                    caller.interrupt();
                }
            } else {
                lost = event == Event.LOST_QUIT;
                interruptAt(Event.QUIT, Event.QUIT_REFUSED, Event.LOST_QUIT);
                peer.reply(event == Event.QUIT_REFUSED ? "451 quit failed" : "221 bye");
            }
        }

        @Override public Socket createSocket() {
            sockets.incrementAndGet();
            return new Socket() {
                @Override public void connect(final SocketAddress endpoint, final int timeout) throws IOException {
                    super.connect(endpoint, timeout);
                    if (beforeRead == BeforeRead.GREETING || beforeRead == BeforeRead.GREETING_FAILURE) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override public InputStream getInputStream() throws IOException {
                    return new FilterInputStream(super.getInputStream()) {
                        @Override public int read(final byte[] bytes, final int offset, final int length) throws IOException {
                            if (beforeRead != null && Thread.interrupted()) {
                                consumed = true;
                            }
                            final int count = super.read(bytes, offset, length);
                            if (beforeRead == BeforeRead.GREETING_FAILURE && consumed) {
                                throw new IOException("lost pending greeting");
                            }
                            if (interruptOnRead) {
                                interruptOnRead = false;
                                Thread.currentThread().interrupt();
                            }
                            if (lost) {
                                lost = false;
                                throw new SocketTimeoutException("reply unavailable");
                            }
                            return count;
                        }
                    };
                }

                @Override public OutputStream getOutputStream() throws IOException {
                    if (clearOnWrite == null && beforeRead != BeforeRead.LOGIN_ANSWER) {
                        return super.getOutputStream();
                    }
                    return new FilterOutputStream(super.getOutputStream()) {
                        private int commandsWritten;

                        @Override public void write(final byte[] bytes, final int offset, final int length) throws IOException {
                            if (clearOnWrite != null && new String(bytes, offset, length, US_ASCII).startsWith(clearOnWrite)) {
                                consumed = Thread.interrupted();
                            }
                            out.write(bytes, offset, length);
                            // Count complete command lines without recording authentication payloads.
                            if (beforeRead == BeforeRead.LOGIN_ANSWER) {
                                for (int i = offset; i < offset + length; i++) {
                                    if (bytes[i] == '\n' && ++commandsWritten == 3) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                            }
                        }
                    };
                }

                @Override public synchronized void close() throws IOException {
                    if (!isClosed()) {
                        closed.incrementAndGet();
                    }
                    if (consume) {
                        consumed |= Thread.interrupted();
                    }
                    super.close();
                }
            };
        }

        @Override public Socket createSocket(String host, int port) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress host, int port) { throw new AssertionError(); }
        @Override public Socket createSocket(String host, int port, InetAddress local, int localPort) { throw new AssertionError(); }
        @Override public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) { throw new AssertionError(); }

        private void verifyActivity(final Probe probe, final boolean visited) {
            final int expectedConnections = visited && !event.credentialsOnly() ? 1 : 0;
            final var expected = new ArrayList<String>();
            if (expectedConnections != 0) {
                if (probe == Probe.RECIPIENTS && event != Event.AUTH) {
                    expected.add(MAIL);
                    if (event != Event.SENDER && event != Event.SENDER_REFUSED) {
                        expected.add(FIRST);
                        if (event != Event.FIRST_REPLY) {
                            expected.add(LAST);
                        }
                    }
                    if (event != Event.SENDER_REFUSED && event != Event.LOST_REPLY && event != Event.TIMEOUT) {
                        expected.add("RSET");
                    }
                }
                expected.add("QUIT");
            }
            assertAll(
                    () -> assertThat(credentials).as("credential requests").hasValue(visited ? 1 : 0),
                    () -> assertThat(sockets).as("socket factory calls").hasValue(expectedConnections),
                    () -> assertThat(connections).as("actual connections").hasValue(expectedConnections),
                    () -> assertThat(closed).as("closed sockets").hasValue(expectedConnections),
                    () -> assertThat(commands).as("wire activity").containsExactlyElementsOf(expected),
                    () -> assertThat(consumed).as("socket close consumed interrupt").isEqualTo(consume && event.interrupts()));
        }
    }
}
