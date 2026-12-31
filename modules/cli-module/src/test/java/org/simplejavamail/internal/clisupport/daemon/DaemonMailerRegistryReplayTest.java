package org.simplejavamail.internal.clisupport.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.internal.clisupport.CliMailerProfile;
import org.simplejavamail.internal.clisupport.MailerProvider.Lease;
import org.simplejavamail.internal.clisupport.daemon.DaemonMailerRegistryShutdownTest.CloseFixture;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.simplejavamail.internal.clisupport.daemon.DaemonMailerRegistryShutdownTest.profile;
import static org.simplejavamail.internal.clisupport.daemon.DaemonScenario.require;

/** Drive the real registry. Only Mailer construction and cleanup are controlled. */
@Timeout(30)
class DaemonMailerRegistryReplayTest {
    private static final Set<String> ORDERS = Set.of(
            "begin shutdown succeed drain", "begin shutdown fail drain",
            "idle interrupt replace shutdown cleanup drain", "idle interrupt replace cleanup shutdown drain",
            "idle hold-peer contend shutdown release drain",
            "idle hold-peer interrupt-capacity shutdown cleanup drain",
            "begin fail-peer shutdown succeed drain");

    static Stream<DaemonScenario> scenarios() throws IOException {
        return DaemonScenario.select(DaemonMailerRegistryReplayTest.class);
    }

    static void validate(final DaemonScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported registry variant");
        require(ORDERS.contains(String.join(" ", scenario.inputs)), scenario.id + " unknown registry schedule");
        scenario.checkConfiguration(Map.of("capacity", 2), Map.of("Fault", "none"), constants);
    }

    private final CliMailerProfile original = profile("original");
    private final CliMailerProfile peer = profile("peer");
    private final CliMailerProfile incoming = profile("contender");
    private final CloseFixture first = new CloseFixture();
    private final CloseFixture second = new CloseFixture();
    private final CloseFixture third = new CloseFixture();
    private final IllegalStateException failure = new IllegalStateException("factory failed");
    private final ExecutionException peerFailure = new ExecutionException(new IOException("peer close failed"));
    private final CompletableFuture<Void> cleanup = new CompletableFuture<>();
    private final CountDownLatch releaseFactory = new CountDownLatch(1);
    private final CountDownLatch releasePeer = new CountDownLatch(1);
    private final CountDownLatch releaseClose = new CountDownLatch(1);
    private final ExecutorService commands = Executors.newFixedThreadPool(2);
    private final DaemonMailerRegistry registry = new DaemonMailerRegistry(2, Duration.ofHours(1));
    private CompletableFuture<Void> shutdown;
    private Future<Lease> factory;
    private Future<Lease> failingPeer;
    private Future<Lease> contender;
    private Lease held;

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final DaemonScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try {
            for (String input : scenario.inputs) {
                switch (input) {
                    case "begin" -> {
                        factory = begin(original, releaseFactory, () -> {
                            if (scenario.inputs.contains("fail")) throw failure;
                            return first.mailer;
                        });
                        replay.observe("pending", lookup(original));
                    }
                    case "idle" -> registry.acquire(original, () -> first.mailer).close();
                    case "interrupt" -> {
                        interruptSweep();
                        replay.observe("removed", lookup(original));
                    }
                    case "replace" -> {
                        held = registry.acquire(original, () -> second.mailer);
                        replay.observe("replacement", lookup(original));
                    }
                    case "cleanup" -> {
                        cleanup.complete(null);
                        replay.observe("afterCleanup", lookup(original));
                    }
                    case "hold-peer" -> {
                        factory = begin(peer, releaseFactory, () -> second.mailer);
                        replay.observe("pending", lookup(peer));
                    }
                    case "fail-peer" -> {
                        second.closeAction = () -> { throw peerFailure; };
                        failingPeer = begin(peer, releasePeer, () -> second.mailer);
                    }
                    case "contend" -> {
                        startEviction();
                        replay.observe("removed", lookup(original));
                        releaseFactory.countDown();
                        held = factory.get(5, SECONDS);
                        replay.observe("peer", lookup(peer));
                    }
                    case "interrupt-capacity" -> {
                        interruptCapacity();
                        replay.observe("removed", lookup(original));
                        replay.observe("peer", lookup(peer));
                        replay.observe("contender", lookup(incoming));
                    }
                    case "shutdown" -> replay.observe("shutdown", freeze());
                    case "succeed", "fail" -> {
                        releaseFactory.countDown();
                        replay.observe("factory", refusal(factory));
                    }
                    case "release" -> {
                        releaseClose.countDown();
                        replay.observe("contender", refusal(contender));
                    }
                    case "drain" -> {
                        replay.observe("drain", drain());
                        replay.observe("closes", closes());
                    }
                    default -> throw new AssertionError(input);
                }
            }
        } finally {
            releaseFactory.countDown();
            releasePeer.countDown();
            releaseClose.countDown();
            cleanup.complete(null);
            if (held != null) held.close();
            commands.shutdownNow();
            registry.closeAfterExecutorDrainAsync().handle((done, error) -> null).get(5, SECONDS);
            assertThat(commands.awaitTermination(5, SECONDS)).isTrue();
        }
        replay.finish();
        scenario.report();
    }

    private Future<Lease> begin(final CliMailerProfile profile, final CountDownLatch release, final Supplier<Mailer> supply)
            throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        final Future<Lease> attempt = commands.submit(() -> registry.acquire(profile, () -> {
            entered.countDown();
            try {
                if (!release.await(10, SECONDS)) throw new AssertionError("Factory held too long");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            return supply.get();
        }));
        assertThat(entered.await(5, SECONDS)).isTrue();
        return attempt;
    }

    private void startEviction() throws Exception {
        final CountDownLatch entered = new CountDownLatch(1);
        first.closeAction = () -> {
            entered.countDown();
            if (!releaseClose.await(10, SECONDS)) throw new AssertionError("Close held too long");
            return null;
        };
        contender = commands.submit(() -> registry.acquire(incoming, () -> {
            throw new AssertionError("Contender constructed after shutdown");
        }));
        assertThat(entered.await(5, SECONDS)).isTrue();
        assertThat(registry.entryCount()).isOne();
        assertThat(permits()).isOne();
    }

    private void interruptClose() {
        first.closeAction = () -> { throw new InterruptedException("interrupted wait"); };
        first.cleanup = cleanup;
    }

    private void interruptSweep() throws Exception {
        interruptClose();
        final Future<Boolean> interrupted = commands.submit(() -> {
            DaemonMailerRegistryTest.setLastUsed(registry, original, System.nanoTime() - Duration.ofHours(2).toNanos());
            DaemonMailerRegistryTest.runIdleSweep(registry);
            return Thread.currentThread().isInterrupted();
        });
        assertThat(interrupted.get(5, SECONDS)).isTrue();
        assertThat(first.asyncCalls).hasValue(1);
        assertThat(registry.closeFailureCount()).isOne();
        assertThat(permits()).isEqualTo(2);
    }

    private void interruptCapacity() throws Exception {
        interruptClose();
        // The replacement can enter its factory before detached cleanup.
        // Release the already registered peer first while both slots are taken.
        final CountDownLatch registered = new CountDownLatch(1);
        final CompletableFuture<Mailer> supply = new CompletableFuture<>();
        final Future<Mailer> acquired = commands.submit(() -> {
            try (Lease lease = registry.acquire(incoming, () -> {
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                registered.countDown();
                return supply.join();
            })) {
                return lease.mailer();
            }
        });
        try {
            assertThat(registered.await(5, SECONDS)).isTrue();
            assertThat(permits()).isZero();
            releaseFactory.countDown();
            held = factory.get(5, SECONDS);
        } finally {
            supply.complete(third.mailer);
        }
        assertThat(acquired.get(5, SECONDS)).isSameAs(third.mailer);
        assertThat(first.asyncCalls).hasValue(1);
        assertThat(registry.closeFailureCount()).isOne();
        assertThat(cleanup).isNotDone();
    }

    private String lookup(final CliMailerProfile profile) {
        try (Lease found = registry.tryAcquireExisting(profile).orElse(null)) {
            if (found == null) return "miss";
            final CloseFixture expected = profile.equals(incoming) ? third : second;
            assertThat(found.mailer()).isSameAs(expected.mailer);
            assertThat(held.mailer()).isSameAs(second.mailer);
            assertThat(expected.closeCalls).hasValue(0);
            return "ready";
        } catch (DaemonOverloadedException closed) {
            return "closed";
        }
    }

    private String freeze() throws Exception {
        // Wait for all other entries' own close futures while A remains pending.
        final var peers = new ArrayList<CompletableFuture<?>>();
        for (var entry : ((Map<?, ?>) field(registry, "entries")).entrySet()) {
            if (held == null && original.equals(entry.getKey())) continue;
            peers.add((CompletableFuture<?>) field(entry.getValue(), "closed"));
        }
        shutdown = registry.closeAfterExecutorDrainAsync();
        assertThat(registry.closeAfterExecutorDrainAsync()).isSameAs(shutdown);
        assertThat(registry.entryCount()).isZero();
        if (failingPeer != null) {
            releasePeer.countDown();
            assertThat(refusal(failingPeer)).isEqualTo("refused");
        }
        for (var closed : peers) {
            if (failingPeer == null) closed.get(5, SECONDS);
            else assertThat(assertThrows(ExecutionException.class, () -> closed.get(5, SECONDS)).getCause()).isSameAs(peerFailure);
        }
        if (cleanup.isDone()) shutdown.get(5, SECONDS);
        return shutdown.isDone() ? "done" : "waiting";
    }

    private String refusal(final Future<Lease> attempt) {
        final Throwable cause = assertThrows(ExecutionException.class, () -> attempt.get(5, SECONDS)).getCause();
        if (cause == failure) return "failed";
        assertThat(cause).isInstanceOf(DaemonOverloadedException.class).hasMessageContaining("shutting down");
        return "refused";
    }

    private String drain() throws Exception {
        try {
            shutdown.get(5, SECONDS);
            return "clean";
        } catch (ExecutionException failed) {
            if (failed.getCause() == peerFailure) return "failed";
            assertThat(failed.getCause()).isInstanceOf(InterruptedException.class);
            return "interrupted";
        }
    }

    private String closes() throws Exception {
        assertThat(permits()).isEqualTo(2);
        assertThat(first.closeCalls.get()).isBetween(0, 1);
        assertThat(second.closeCalls.get()).isBetween(0, 1);
        if (third.closeCalls.get() > 0) {
            assertThat(first.closeCalls).hasValue(1);
            assertThat(second.closeCalls).hasValue(1);
            assertThat(third.closeCalls).hasValue(1);
            return "three";
        }
        if (second.closeCalls.get() == 1) return first.closeCalls.get() == 1 ? "both" : "second";
        return first.closeCalls.get() == 1 ? "first" : "none";
    }

    private int permits() throws Exception {
        return ((Semaphore) field(registry, "capacity")).availablePermits();
    }

    private static Object field(final Object target, final String name) throws Exception {
        final Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
