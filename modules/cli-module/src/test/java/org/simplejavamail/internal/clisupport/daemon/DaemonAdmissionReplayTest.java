package org.simplejavamail.internal.clisupport.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.PendingReply;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.privateField;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.value;

/** Replay the real authenticated handoff, including the ledger and channel cleanup. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(45)
class DaemonAdmissionReplayTest {
    private static final Set<String> ORDERS = Set.of(
            "original duplicate disconnect stop finish replies", "original queue-reply overflow stop finish replies",
            "original other stop finish replies", "original change other stop finish replies",
            "original reject stop finish replies", "original duplicate lost stop drain replies",
            "original prepare stop late finish replies",
            "original hold-duplicate finish evict revisit expire stop replies",
            "original hold-duplicate finish pressure inspect expire resume stop replies");

    @TempDir Path root;

    static Stream<DaemonScenario> scenarios() throws IOException {
        return DaemonScenario.select(DaemonAdmissionReplayTest.class);
    }

    static void validate(final DaemonScenario scenario, final String cycle, final JsonNode constants) {
        DaemonScenario.require("none".equals(cycle) && "correct".equals(scenario.variant), "unsafe admission variant");
        DaemonScenario.require(ORDERS.contains(String.join(" ", scenario.inputs)), scenario.id + " unknown admission schedule");
        final boolean spare = scenario.inputs.contains("change");
        final int slots = spare ? 3 : 2;
        final int workers = spare ? 2 : 1;
        scenario.checkConfiguration(Map.of("replies", slots, "workers", workers, "waiting", 1),
                Map.of("Slots", slots, "Workers", workers, "Fault", "none"), constants);
    }

    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final AtomicLong clock = new AtomicLong(1);
    private final RequestLedger ledger = new RequestLedger(clock::get);
    private final AtomicInteger executions = new AtomicInteger();
    private final CountDownLatch command = new CountDownLatch(1);
    private final CountDownLatch barrier = new CountDownLatch(1);
    private final CountDownLatch lost = new CountDownLatch(1);
    private final AssertionError abruptExit = new AssertionError("command ended without a result");
    private volatile boolean exitWithoutResult;

    private CliExecutionResult execute(final DaemonRequest request) {
        executions.incrementAndGet();
        await(command);
        if (exitWithoutResult) {
            Thread.currentThread().setUncaughtExceptionHandler((thread, failure) -> {
                if (failure == abruptExit) { lost.countDown(); }
            });
            throw abruptExit;
        }
        return CliExecutionResult.success(request.arguments().get(0), "");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final DaemonScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try (var daemon = new DaemonServerFixture(root, this::execute, this::releaseAll, ledger)) {
            final int slots = scenario.bound("replies");
            final int workers = scenario.bound("workers");
            final var capacity = privateField(daemon.server, "replyCapacity", Semaphore.class);
            final var replies = privateField(daemon.server, "executionReplies", ThreadPoolExecutor.class);
            final var applications = privateField(daemon.server, "applications", ThreadPoolExecutor.class);
            // Bound the available places before any EXECUTE frame. The process tests retain production sizing.
            assertThat(capacity.tryAcquire(capacity.availablePermits() - slots)).isTrue();
            final boolean queued = scenario.inputs.contains("queue-reply") || scenario.inputs.contains("hold-duplicate");
            limit(replies, queued ? 1 : slots);
            limit(applications, workers);

            PendingReply original = null, duplicate = null, other = null;
            CompletableFuture<CliExecutionResult> result = null;
            for (String input : scenario.inputs) {
                switch (input) {
                    case "original" -> {
                        original = daemon.execute(first, "invoice");
                        daemon.awaitStatus(status -> value(status, "activeRequests") == 1 && executions.get() == 1);
                        result = retained(daemon, first, "invoice");
                        replay.observe("application", applications.getActiveCount() == 1 ? "running" : "idle");
                    }
                    case "duplicate" -> {
                        duplicate = daemon.execute(first, "invoice");
                        daemon.awaitStatus(status -> value(status, "activeReplies") == 2);
                        assertThat(retained(daemon, first, "invoice")).isSameAs(result);
                        replay.observe("shared", outcome(result.getNow(null)));
                    }
                    case "disconnect" -> {
                        original.close();
                        original = null;
                        replay.observe("client", capacity.availablePermits() == 0 ? "held" : "released");
                    }
                    case "queue-reply" -> {
                        other = daemon.execute(second, "other");
                        daemon.awaitStatus(status -> value(status, "queuedReplies") == 1);
                        replay.observe("other", replies.getQueue().size() == 1 ? "queued" : "missing");
                    }
                    case "overflow" -> {
                        final var overflow = daemon.execute(first, "invoice").await();
                        assertThat(overflow.category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                        replay.observe("capacity", overflow.stderr().contains("capacity is full") ? "full" : "other");
                        replay.observe("control", daemon.status().contains("state=READY") ? "ready" : "blocked");
                    }
                    case "change" -> {
                        final var changed = daemon.execute(first, "altered").await();
                        assertThat(changed.category()).isEqualTo(CliExitCode.DAEMON_REFUSED);
                        replay.observe("content", changed.stderr().contains("different content") ? "changed" : "other");
                    }
                    case "other" -> {
                        other = daemon.execute(second, "other");
                        daemon.awaitStatus(status -> value(status, "queuedRequests") == 1 || executions.get() == 2);
                        replay.observe("other", applications.getQueue().isEmpty() ? "running" : "waiting");
                    }
                    case "reject" -> {
                        replies.shutdown(); // Force AbortPolicy after the server's READY check.
                        final var rejected = daemon.execute(first, "invoice").await();
                        replay.observe("duplicateRejection", rejected.category() == CliExitCode.DAEMON_BUSY ? "rejected" : "other");
                        assertThat(daemon.execute(second, "other").await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                        replay.observe("newRejection", outcome(retained(daemon, second, "other").getNow(null)));
                        replay.observe("retained", outcome(result.getNow(null)));
                        assertThat(capacity.availablePermits()).isEqualTo(slots - 1);
                    }
                    case "prepare" -> {
                        duplicate = daemon.prepare(daemon.request(first, "invoice"));
                        other = daemon.prepare(daemon.request(second, "other"));
                        daemon.awaitAcceptedChannels(List.of(duplicate, other));
                    }
                    case "late" -> {
                        replay.observe("lateDuplicate", sendLate(daemon, duplicate, first, "invoice"));
                        replay.observe("lateOriginal", sendLate(daemon, other, second, "other"));
                        assertThat(ledger.pruneExpiredEntriesAndCount()).isOne();
                        assertThat(capacity.availablePermits()).isEqualTo(slots - 1);
                        duplicate = other = null;
                    }
                    case "lost" -> {
                        exitWithoutResult = true;
                        command.countDown();
                        await(lost);
                        // Keep the drain fence distinct from the successful STOP response.
                        applications.execute(() -> await(barrier));
                        replay.observe("worker", outcome(result.getNow(null)));
                    }
                    case "drain" -> {
                        barrier.countDown();
                        replay.observe("afterDrain", outcome(result.get(10, TimeUnit.SECONDS)));
                    }
                    case "hold-duplicate" -> {
                        // Pause the only reply worker between the original and the duplicate.
                        replies.execute(() -> await(barrier));
                        duplicate = daemon.execute(first, "invoice");
                        daemon.awaitStatus(status -> value(status, "queuedReplies") == 2);
                        replay.observe("captured", replies.getQueue().size() == 2 ? "queued" : "missing");
                    }
                    case "pressure" -> discardOriginalOutput(daemon);
                    case "inspect" -> replay.observe("later", outcome(retained(daemon, first, "invoice").getNow(null)));
                    case "evict", "resume" -> {
                        if (input.equals("evict")) { discardOriginalOutput(daemon); }
                        barrier.countDown();
                        replay.observe("earlier", reply(duplicate, "invoice"));
                        if (input.equals("resume")) {
                            // The old reply task may only read its captured future. It cannot register a new command.
                            assertThat(ledger.pruneExpiredEntriesAndCount()).isZero();
                        }
                        duplicate = null;
                    }
                    case "revisit" -> replay.observe("later", reply(daemon.execute(first, "invoice"), "invoice"));
                    case "expire" -> replay.observe("retention", expire());
                    case "stop" -> {
                        assertThat(daemon.stop().category()).isEqualTo(CliExitCode.SUCCESS);
                        replay.observe("atStop", outcome(result.getNow(null)));
                    }
                    case "finish" -> command.countDown();
                    case "replies" -> {
                        if (original != null) { replay.observe("originalReply", reply(original, "invoice")); }
                        if (other != null) { replay.observe("otherReply", reply(other, "other")); }
                        if (duplicate != null) { replay.observe("duplicateReply", reply(duplicate, "invoice")); }
                        assertThat(daemon.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
                        assertThat(executions.get()).isBetween(1, 2);
                        replay.observe("commands", executions.get() == 1 ? "one" : "two");
                        assertThat(privateField(daemon.server, "openConnections", Set.class)).isEmpty();
                        assertThat(privateField(daemon.server, "replyOwners", Set.class)).isEmpty();
                        replay.observe("owners", capacity.availablePermits() == slots ? "free" : "held");
                    }
                    default -> throw new AssertionError(input);
                }
            }
        }
        replay.finish();
        scenario.report();
    }

    private static String sendLate(final DaemonServerFixture daemon, final PendingReply channel,
            final UUID id, final String argument) throws IOException {
        daemon.writePrepared(channel, daemon.request(id, argument));
        final var result = channel.await();
        assertThat(result.category()).isEqualTo(CliExitCode.DAEMON_BUSY);
        return result.stderr().contains("shutting down") ? "stopped" : "other";
    }

    private void discardOriginalOutput(final DaemonServerFixture daemon) throws Exception {
        daemon.awaitStatus(status -> value(status, "activeRequests") == 0 && value(status, "queuedReplies") == 1);
        final int budget = 8 * 1024 * 1024;
        ledger.register(daemon.request(second, "pressure")).result()
                .complete(CliExecutionResult.success("x".repeat(budget), ""));
        assertThat(ledger.retainedResultBytes()).isEqualTo(budget);
    }

    private String expire() {
        clock.addAndGet(Duration.ofMinutes(5).toNanos());
        assertThat(ledger.pruneExpiredEntriesAndCount()).isEqualTo(2);
        clock.incrementAndGet();
        final int remaining = ledger.pruneExpiredEntriesAndCount();
        assertThat(ledger.retainedResultBytes()).isZero();
        return remaining == 0 ? "expired" : "retained";
    }

    private CompletableFuture<CliExecutionResult> retained(final DaemonServerFixture daemon, final UUID id, final String value) {
        final var registration = ledger.register(daemon.request(id, value));
        assertThat(registration.newlyRegistered()).isFalse();
        return registration.result();
    }

    private static String reply(final PendingReply pending, final String expected) throws IOException {
        final var response = pending.await();
        if (response.category() == CliExitCode.SUCCESS) { assertThat(response.stdout()).isEqualTo(expected); }
        return outcome(response.executionResult());
    }

    private static String outcome(final CliExecutionResult result) {
        if (result == null) { return "pending"; }
        return switch (result.category()) {
            case SUCCESS -> "success";
            case DAEMON_AMBIGUOUS -> "ambiguous";
            case DAEMON_BUSY -> "refused";
            default -> throw new AssertionError(result.category());
        };
    }

    private static void limit(final ThreadPoolExecutor executor, final int workers) {
        executor.setCorePoolSize(workers);
        executor.setMaximumPoolSize(workers);
    }

    private void releaseAll() {
        command.countDown();
        barrier.countDown();
    }

    private static void await(final CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) { throw new AssertionError("Daemon test barrier timed out"); }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }
}
