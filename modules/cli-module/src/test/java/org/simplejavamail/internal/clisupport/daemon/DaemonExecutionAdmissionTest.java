package org.simplejavamail.internal.clisupport.daemon;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.PendingReply;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.privateField;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.value;

/** Authenticated server admission stays separate from reply observers and retained application results. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DaemonExecutionAdmissionTest {
    @TempDir Path stateRoot;

    @Test
    void duplicateAndChangedPayloadKeepOneExecutionAfterTheOriginalClientDisconnects() throws Exception {
        final AtomicInteger executions = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.incrementAndGet();
            awaitRelease(release);
            return CliExecutionResult.success("original result", "");
        }, release::countDown, new RequestLedger(() -> Long.MIN_VALUE))) {
            final UUID id = UUID.randomUUID();
            final PendingReply original = fixture.execute(id, "original");
            fixture.awaitStatus(status -> value(status, "activeRequests") == 1);
            try (PendingReply duplicate = fixture.execute(id, "original");
                 PendingReply changed = fixture.execute(id, "changed")) {
                final DaemonResponse refused = changed.await();
                assertThat(refused.category()).isEqualTo(CliExitCode.DAEMON_REFUSED);
                assertThat(refused.stderr()).contains("different content");
                fixture.awaitStatus(status -> value(status, "activeReplies") == 2);
                assertThat(executions).hasValue(1);

                original.close();
                release.countDown();

                final DaemonResponse observed = duplicate.await();
                assertThat(observed.category()).isEqualTo(CliExitCode.SUCCESS);
                assertThat(observed.stdout()).isEqualTo("original result");
            }
            fixture.awaitStatus(status -> value(status, "activeRequests") == 0);
            try (PendingReply replay = fixture.execute(id, "original")) {
                assertThat(replay.await().stdout()).isEqualTo("original result");
            }
            assertThat(executions).hasValue(1);
        }
    }

    @Test
    void unexpectedReplyEnqueueRejectionRetiresOnlyNewOwnersAndReturnsEveryReservation() throws Exception {
        final AtomicInteger executions = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.incrementAndGet();
            awaitRelease(release);
            return CliExecutionResult.success("accepted original", "");
        }, release::countDown)) {
            final UUID id = UUID.randomUUID();
            try (PendingReply original = fixture.execute(id, "original")) {
                fixture.awaitStatus(status -> value(status, "activeRequests") == 1 && value(status, "activeReplies") == 1);
                final Semaphore capacity = privateField(fixture.server, "replyCapacity", Semaphore.class);
                final RequestLedger retained = privateField(fixture.server, "ledger", RequestLedger.class);
                final RequestLedger.Registration accepted = retained.register(fixture.request(id, "original"));
                assertThat(accepted.newlyRegistered()).isFalse();
                assertThat(capacity.availablePermits()).isEqualTo(39);

                // Inject a shutdown race after READY, leaving normal admission open while the reply executor rejects enqueue.
                privateField(fixture.server, "executionReplies", ThreadPoolExecutor.class).shutdown();
                for (int index = 0; index < 8; index++) {
                    final UUID newId = UUID.randomUUID();
                    final String newArgument = "rejected-new-" + index;
                    try (PendingReply duplicate = fixture.execute(id, "original");
                         PendingReply fresh = fixture.execute(newId, newArgument)) {
                        assertThat(duplicate.await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                        assertThat(fresh.await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                    }
                    final RequestLedger.Registration refused = retained.register(fixture.request(newId, newArgument));
                    assertThat(refused.newlyRegistered()).isFalse();
                    assertThat(refused.result().isDone()).isTrue();
                    assertThat(refused.result().getNow(null).category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                    assertThat(accepted.result().isDone()).isFalse();
                    assertThat(executions).hasValue(1);
                    assertThat(capacity.availablePermits()).isEqualTo(39);
                }

                release.countDown();
                final DaemonResponse originalResult = original.await();
                assertThat(originalResult.category()).isEqualTo(CliExitCode.SUCCESS);
                assertThat(originalResult.stdout()).isEqualTo("accepted original");
                fixture.awaitStatus(status -> value(status, "activeReplies") == 0);
                assertThat(capacity.availablePermits()).isEqualTo(40);
                assertThat(executions).hasValue(1);
            }
        }
    }

    @Test
    void aFifthCommandCanQueueWhileAllFourApplicationWorkersAreBusy() throws Exception {
        final var release = new CountDownLatch(1);
        final var executions = new AtomicInteger();
        try (var fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.incrementAndGet();
            awaitRelease(release);
            return CliExecutionResult.success(request.arguments().get(0), "");
        }, release::countDown)) {
            final List<PendingReply> active = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                active.add(fixture.execute(UUID.randomUUID(), "active-" + i));
            }
            fixture.awaitStatus(status -> value(status, "activeRequests") == 4 && executions.get() == 4);
            try (var fifth = fixture.execute(UUID.randomUUID(), "fifth")) {
                // A busy refusal completes the fifth result. Observe that decision too, without waiting for a timeout.
                fixture.awaitStatus(status -> value(status, "queuedRequests") == 1 || value(status, "retainedResultBytes") > 0);
                final int queued = value(fixture.status(), "queuedRequests");
                assertThat(executions).hasValue(4);
                release.countDown();
                final var reply = fifth.await();
                assertThat(reply.category()).isEqualTo(CliExitCode.SUCCESS);
                assertThat(reply.stdout()).isEqualTo("fifth");
                assertThat(queued).isOne();
            }
            for (PendingReply reply : active) {
                assertThat(reply.await().category()).isEqualTo(CliExitCode.SUCCESS);
            }
            assertThat(executions).hasValue(5);
        }
    }

    @Test
    void stopRefusesQueuedNewOwnersWithoutPoisoningQueuedOrCapacityRefusedDuplicates() throws Exception {
        final AtomicInteger executions = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.incrementAndGet();
            awaitRelease(release);
            return CliExecutionResult.success(request.arguments().get(0), "");
        }, release::countDown)) {
            final List<PendingReply> accepted = new ArrayList<>();
            final UUID originalId = UUID.randomUUID();
            accepted.add(fixture.execute(originalId, "original"));
            for (int index = 1; index < 8; index++) {
                accepted.add(fixture.execute(UUID.randomUUID(), "accepted-" + index));
            }
            fixture.awaitStatus(status -> value(status, "activeReplies") == 8
                    && value(status, "activeRequests") == 4 && value(status, "queuedRequests") == 4);

            final PendingReply queuedDuplicate = fixture.execute(originalId, "original");
            final List<PendingReply> unadmitted = new ArrayList<>();
            for (int index = 0; index < 31; index++) {
                unadmitted.add(fixture.execute(UUID.randomUUID(), "unadmitted-" + index));
            }
            fixture.awaitStatus(status -> value(status, "activeReplies") == 8
                    && value(status, "queuedReplies") == 32 && value(status, "recentRequests") == 39);

            try (PendingReply capacityDuplicate = fixture.execute(originalId, "original");
                 PendingReply capacityNew = fixture.execute(UUID.randomUUID(), "overflow")) {
                assertThat(capacityDuplicate.await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
                assertThat(capacityNew.await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
            }
            assertThat(value(fixture.status(), "recentRequests")).isEqualTo(39);
            assertThat(executions).hasValue(4);

            assertThat(fixture.stop().category()).isEqualTo(CliExitCode.SUCCESS);
            assertThat(release.getCount()).isEqualTo(1);
            release.countDown();

            for (PendingReply reply : accepted) {
                assertThat(reply.await().category()).isEqualTo(CliExitCode.SUCCESS);
            }
            final DaemonResponse duplicateResult = queuedDuplicate.await();
            assertThat(duplicateResult.category()).isEqualTo(CliExitCode.SUCCESS);
            assertThat(duplicateResult.stdout()).isEqualTo("original");
            for (PendingReply reply : unadmitted) {
                assertThat(reply.await().category()).isEqualTo(CliExitCode.DAEMON_BUSY);
            }
            assertThat(executions).hasValue(8);
            assertThat(fixture.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
        }
    }

    @Test
    void simultaneousStopAndAuthenticatedHandoffsKeepOneTerminalResultPerIdentity() throws Exception {
        final Map<UUID, AtomicInteger> executions = new ConcurrentHashMap<>();
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.computeIfAbsent(request.requestId(), ignored -> new AtomicInteger()).incrementAndGet();
            return CliExecutionResult.success(request.requestId().toString(), "");
        }, () -> { })) {
            final List<DaemonRequest> requests = new ArrayList<>();
            requests.add(new DaemonRequest(DaemonOperation.STOP, fixture.discovery.sessionId(), UUID.randomUUID(),
                    Instant.now(), fixture.workingDirectory, List.of()));
            final List<UUID> identities = new ArrayList<>();
            for (int index = 0; index < 8; index++) { identities.add(UUID.randomUUID()); }
            for (int index = 0; index < 16; index++) {
                requests.add(fixture.request(identities.get(index % 8), "racing-" + (index % 8)));
            }
            final List<PendingReply> replies = new ArrayList<>();
            for (DaemonRequest request : requests) { replies.add(fixture.prepare(request)); }
            fixture.awaitAcceptedChannels(replies);

            final ExecutorService writers = Executors.newFixedThreadPool(requests.size());
            final CountDownLatch ready = new CountDownLatch(requests.size());
            final CountDownLatch start = new CountDownLatch(1);
            try {
                final List<Future<?>> written = new ArrayList<>();
                for (int index = 0; index < requests.size(); index++) {
                    final int selected = index;
                    written.add(writers.submit(() -> {
                        ready.countDown();
                        if (!start.await(5, TimeUnit.SECONDS)) { throw new IllegalStateException("Frame writers were not released"); }
                        fixture.writePrepared(replies.get(selected), requests.get(selected));
                        return null;
                    }));
                }
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                final Object gate = privateField(fixture.server, "admissionGate", Object.class);
                synchronized (gate) {
                    start.countDown();
                    for (Future<?> frame : written) { frame.get(5, TimeUnit.SECONDS); }
                    awaitAdmissionContenders(gate);
                }
                assertThat(replies.get(0).await().category()).isEqualTo(CliExitCode.SUCCESS);
                final Set<UUID> successful = new HashSet<>();
                for (int index = 1; index < replies.size(); index++) {
                    final DaemonResponse result = replies.get(index).await();
                    assertThat(result.category()).isIn(CliExitCode.SUCCESS, CliExitCode.DAEMON_BUSY);
                    if (result.category() == CliExitCode.SUCCESS) {
                        successful.add(requests.get(index).requestId());
                        assertThat(result.stdout()).isEqualTo(requests.get(index).requestId().toString());
                    }
                }
                assertThat(fixture.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
                assertThat(executions.keySet()).containsExactlyInAnyOrderElementsOf(successful);
                assertThat(executions.values()).allSatisfy(count -> assertThat(count).hasValue(1));
                assertThat(privateField(fixture.server, "replyCapacity", Semaphore.class).availablePermits()).isEqualTo(40);
                assertThat(privateField(fixture.server, "openConnections", Set.class)).isEmpty();
            } finally {
                start.countDown();
                writers.shutdownNow();
                assertThat(writers.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void queuedDuplicateRetainsItsCapturedResultAcrossLedgerOutputPressure() throws Exception {
        final String output = "result-" + "x".repeat(199_993);
        final AtomicInteger originalExecutions = new AtomicInteger();
        final CountDownLatch release = new CountDownLatch(1);
        final RequestLedger ledger = new RequestLedger();
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            final String command = request.arguments().get(0);
            if (command.equals("original")) { originalExecutions.incrementAndGet(); }
            if (command.startsWith("held-")) { awaitRelease(release); }
            return CliExecutionResult.success(output, "");
        }, release::countDown, ledger)) {
            final UUID id = UUID.randomUUID();
            try (PendingReply original = fixture.execute(id, "original")) {
                assertThat(original.await().stdout()).hasSize(200_000);
            }
            // 41 results fit under the ledger's 8 MiB limit; one further large completion replaces the oldest output with a tombstone.
            for (int index = 0; index < 40; index++) {
                try (PendingReply prelude = fixture.execute(UUID.randomUUID(), "prelude-" + index)) {
                    assertThat(prelude.await().category()).isEqualTo(CliExitCode.SUCCESS);
                }
            }

            final List<PendingReply> held = new ArrayList<>();
            for (int index = 0; index < 8; index++) {
                held.add(fixture.execute(UUID.randomUUID(), "held-" + index));
            }
            fixture.awaitStatus(status -> value(status, "activeReplies") == 8
                    && value(status, "activeRequests") == 4 && value(status, "queuedRequests") == 4);
            try (PendingReply queuedDuplicate = fixture.execute(id, "original")) {
                fixture.awaitStatus(status -> value(status, "queuedReplies") == 1);
                release.countDown();
                for (PendingReply reply : held) {
                    assertThat(reply.await().category()).isEqualTo(CliExitCode.SUCCESS);
                }
                final DaemonResponse captured = queuedDuplicate.await();
                assertThat(captured.category()).isEqualTo(CliExitCode.SUCCESS);
                assertThat(captured.stdout()).hasSize(200_000);
            }
            try (PendingReply laterObserver = fixture.execute(id, "original")) {
                final DaemonResponse retiredOutput = laterObserver.await();
                assertThat(retiredOutput.category()).isEqualTo(CliExitCode.DAEMON_AMBIGUOUS);
                assertThat(retiredOutput.stderr()).contains("not executed again");
            }
            assertThat(originalExecutions).hasValue(1);
            assertThat(ledger.pruneExpiredEntriesAndCount()).isEqualTo(49);
            assertThat(ledger.retainedResultBytes()).isLessThanOrEqualTo(8L * 1024 * 1024);
        }
    }

    @Test
    void shutdownFencesAnIncompleteResultEvenWhenTheApplicationExecutorTerminates() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            entered.countDown();
            throw new AssertionError("fixture application failure before a result is returned");
        }, () -> { })) {
            try (PendingReply original = fixture.execute(UUID.randomUUID(), "fails-without-result")) {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                fixture.awaitStatus(status -> value(status, "activeRequests") == 0
                        && value(status, "activeReplies") == 1);
                assertThat(fixture.stop().category()).isEqualTo(CliExitCode.SUCCESS);

                final DaemonResponse result = original.await();
                assertThat(result.category()).isEqualTo(CliExitCode.DAEMON_AMBIGUOUS);
                assertThat(result.stderr()).contains("outcome is unknown");
            }
            assertThat(fixture.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
        }
    }

    @Test
    void futureFreshAuthenticatedFrameCannotExecuteAgainAfterAgedLedgerPressure() throws Exception {
        final AtomicLong nanoTime = new AtomicLong(1);
        final AtomicInteger originalExecutions = new AtomicInteger();
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            if (request.arguments().equals(List.of("original"))) { originalExecutions.incrementAndGet(); }
            return CliExecutionResult.success(request.arguments().get(0), "");
        }, () -> { }, new RequestLedger(nanoTime::get))) {
            final DaemonRequest original = new DaemonRequest(DaemonOperation.EXECUTE, fixture.discovery.sessionId(), UUID.randomUUID(),
                    Instant.now().plusSeconds(90), fixture.workingDirectory, List.of("original"));
            try (PendingReply first = fixture.open(original, fixture.discovery.authenticationSecret())) {
                assertThat(first.await().stdout()).isEqualTo("original");
            }
            for (int i = 0; i < 511; i++) {
                try (PendingReply filler = fixture.execute(UUID.randomUUID(), "filler-" + i)) {
                    assertThat(filler.await().category()).isEqualTo(CliExitCode.SUCCESS);
                }
            }
            assertThat(value(fixture.status(), "recentRequests")).isEqualTo(512);

            // Advance only the ledger's elapsed-time source. The exact authenticated frame is still fresh on the real protocol clock.
            nanoTime.addAndGet(Duration.ofSeconds(121).toNanos());
            final DaemonResponse capacityResult;
            try (PendingReply overflow = fixture.execute(UUID.randomUUID(), "overflow")) {
                capacityResult = overflow.await();
            }
            try (PendingReply replay = fixture.open(original, fixture.discovery.authenticationSecret())) {
                assertThat(replay.await().stdout()).isEqualTo("original");
            }

            assertThat(originalExecutions).as("the same authenticated send frame executes only once").hasValue(1);
            assertThat(capacityResult.category()).isEqualTo(CliExitCode.DAEMON_BUSY);
            assertThat(capacityResult.stderr()).contains("ledger is full");
        }
    }

    @Test
    void failedAuthenticationSessionAndFreshnessNeverReachApplicationAdmission() throws Exception {
        final AtomicInteger executions = new AtomicInteger();
        try (DaemonServerFixture fixture = new DaemonServerFixture(stateRoot, request -> {
            executions.incrementAndGet();
            return CliExecutionResult.success("valid", "");
        }, () -> { })) {
            final DaemonRequest ordinary = fixture.request(UUID.randomUUID(), "invalid-auth");
            try (PendingReply invalidMac = fixture.open(ordinary, new byte[32])) {
                assertThatThrownBy(invalidMac::await).isInstanceOf(IOException.class);
            }
            final DaemonRequest wrongSession = new DaemonRequest(DaemonOperation.EXECUTE, UUID.randomUUID(), UUID.randomUUID(),
                    Instant.now(), fixture.workingDirectory, List.of("invalid-session"));
            try (PendingReply invalidSession = fixture.open(wrongSession, fixture.discovery.authenticationSecret())) {
                assertThatThrownBy(invalidSession::await).isInstanceOf(IOException.class);
            }
            final DaemonRequest stale = new DaemonRequest(DaemonOperation.EXECUTE, fixture.discovery.sessionId(), UUID.randomUUID(),
                    Instant.now().minus(DaemonProtocol.FRESHNESS).minusSeconds(1), fixture.workingDirectory, List.of("stale"));
            try (PendingReply invalidFreshness = fixture.open(stale, fixture.discovery.authenticationSecret())) {
                assertThatThrownBy(invalidFreshness::await).isInstanceOf(IOException.class);
            }
            assertThat(executions).hasValue(0);
            assertThat(value(fixture.status(), "recentRequests")).isZero();
            try (PendingReply valid = fixture.execute(UUID.randomUUID(), "valid")) {
                assertThat(valid.await().category()).isEqualTo(CliExitCode.SUCCESS);
            }
            assertThat(executions).hasValue(1);
        }
    }

    private static void awaitAdmissionContenders(final Object gate) throws InterruptedException {
        final int identity = System.identityHashCode(gate);
        final long limit = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < limit) {
            boolean stop = false;
            boolean execute = false;
            for (ThreadInfo thread : ManagementFactory.getThreadMXBean().dumpAllThreads(false, false)) {
                if (thread.getThreadState() != Thread.State.BLOCKED || thread.getLockInfo() == null
                        || thread.getLockInfo().getIdentityHashCode() != identity) { continue; }
                for (StackTraceElement frame : thread.getStackTrace()) {
                    if (frame.getClassName().equals(DaemonServer.class.getName())) {
                        stop |= frame.getMethodName().equals("requestStop");
                        execute |= frame.getMethodName().equals("transferExecutionRequest");
                    }
                }
            }
            if (stop && execute) { return; }
            Thread.sleep(5);
        }
        throw new AssertionError("STOP and EXECUTE did not both reach the held admission gate");
    }

    private static void awaitRelease(final CountDownLatch release) {
        try {
            if (!release.await(30, TimeUnit.SECONDS)) { throw new IllegalStateException("The test did not release application work"); }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Application fixture was interrupted", interrupted);
        }
    }
}
