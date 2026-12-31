package org.simplejavamail.internal.clisupport.daemon;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.clisupport.CliExecutionResult;
import org.simplejavamail.internal.clisupport.CliExitCode;
import org.simplejavamail.internal.clisupport.CliMailerProfile;
import org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.PendingReply;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.simplejavamail.internal.clisupport.daemon.DaemonScenario.require;
import static org.simplejavamail.internal.clisupport.daemon.DaemonServerFixture.value;

/** Observe watchdog authority with a manual clock and the cleanup barrier with real daemon connections. */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
@Timeout(45)
class DaemonShutdownReplayTest {
    private static final String STOP = "saturate stop respond replies held release";
    private static final String REPEAT = "authenticate grace repeat deadline watchdog";
    @TempDir Path root;

    static Stream<DaemonScenario> scenarios() throws IOException {
        return DaemonScenario.select(DaemonShutdownReplayTest.class);
    }

    static void validate(final DaemonScenario scenario, final String cycle, final JsonNode constants) {
        final String order = String.join(" ", scenario.inputs);
        final boolean supported = switch (scenario.variant) {
            case "standalone" -> Set.of(REPEAT, "jvm " + REPEAT, "authenticate jvm grace repeat deadline watchdog").contains(order);
            case "embedded" -> Set.of(REPEAT, STOP, "saturate stop grace replies held release").contains(order);
            default -> false;
        };
        require(supported && cycle.equals("none"), scenario.id + " unsupported shutdown schedule");
        scenario.checkConfiguration(Map.of("grace", 1, "deadline", 2), Map.of("Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final DaemonScenario scenario) throws Exception {
        if (scenario.inputs.get(0).equals("saturate")) { stopDuringCleanup(scenario); }
        else { checkDeadline(scenario); }
        scenario.report();
    }

    private static void checkDeadline(final DaemonScenario scenario) {
        final var replay = scenario.replay();
        final AtomicLong clock = new AtomicLong();
        final List<Runnable> watchdogs = new ArrayList<>();
        final AtomicInteger terminations = new AtomicInteger();
        final DaemonShutdown shutdown = DaemonShutdown.observing(DaemonShutdown.APPLICATION_GRACE,
                DaemonShutdown.TOTAL_TIMEOUT, clock::get, scenario.variant.equals("standalone") ? watchdogs::add : null,
                terminations::incrementAndGet);
        for (String input : scenario.inputs) {
            switch (input) {
                case "authenticate" -> shutdown.beginAuthenticatedStop();
                case "jvm" -> shutdown.enterJvmShutdown();
                case "grace" -> clock.set(SECONDS.toNanos(30));
                case "repeat" -> {
                    shutdown.beginAuthenticatedStop();
                    replay.observe("grace", shutdown.applicationRemainingNanos() == 0 ? "expired" : "open");
                    replay.observe("remaining", shutdown.remainingNanos() == SECONDS.toNanos(30) ? "one" : "reset");
                }
                case "deadline" -> {
                    clock.set(SECONDS.toNanos(60));
                    replay.observe("deadline", shutdown.remainingNanos() == 0 ? "expired" : "open");
                }
                case "watchdog" -> {
                    assertThat(terminations).hasValue(0);
                    assertThat(watchdogs).hasSizeLessThanOrEqualTo(1);
                    // A reset budget would park forever against our stationary test clock.
                    assertThat(shutdown.remainingNanos()).isZero();
                    watchdogs.forEach(Runnable::run);
                    assertThat(terminations).hasValue(watchdogs.size());
                    replay.observe("termination", terminations.get() == 1 ? "halt" : "none");
                }
                default -> throw new AssertionError(input);
            }
        }
        replay.finish();
    }

    private void stopDuringCleanup(final DaemonScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var cleanup = new CompletableFuture<Void>();
        final boolean overrun = scenario.inputs.contains("grace");
        final AtomicLong clock = new AtomicLong();
        // The first stop reads zero. By the time the controller can drain, application grace has expired.
        final DaemonShutdown shutdown = overrun ? DaemonShutdown.observing(DaemonShutdown.APPLICATION_GRACE,
                DaemonShutdown.TOTAL_TIMEOUT, () -> clock.getAndSet(SECONDS.toNanos(30)), null, null)
                : DaemonShutdown.embedded();
        final CountDownLatch retiring = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1);
        final var response = new CompletableFuture<CliExecutionResult>();
        final AtomicInteger commands = new AtomicInteger();
        final DaemonMailerRegistry registry = new DaemonMailerRegistry(1, Duration.ZERO);
        try (registry; DaemonServerFixture daemon = new DaemonServerFixture(root, request -> {
            commands.incrementAndGet();
            entered.countDown();
            return response.join();
        }, () -> {
            response.complete(CliExecutionResult.success("released", ""));
            cleanup.complete(null);
        }, shutdown, registry)) {
            holdEvictedClose(registry, cleanup, retiring);
            final UUID id = UUID.randomUUID();
            try (PendingReply original = daemon.execute(id, "send")) {
                assertThat(entered.await(5, SECONDS)).isTrue();
            }
            // The original still owns one worker. The queue cannot admit B until one observer returns.
            final List<PendingReply> observers = new ArrayList<>();
            for (int i = 1; i < 8; i++) { observers.add(daemon.execute(id, "send")); }
            daemon.awaitStatus(status -> value(status, "activeReplies") == 8);
            final UUID otherId = UUID.randomUUID();
            final List<PendingReply> queued = new ArrayList<>();
            for (int i = 0; i < 32; i++) { queued.add(daemon.execute(otherId, "other")); }
            daemon.awaitStatus(status -> value(status, "queuedReplies") == 32);
            replay.observe("control", daemon.stop().category() == CliExitCode.SUCCESS ? "success" : "busy");
            if (!overrun) { response.complete(CliExecutionResult.success("sent", "")); }
            replay.observe("accepted", result(observers));
            replay.observe("queued", result(queued));
            replay.observe("commands", commands.get() == 1 ? "one" : "many");

            assertThat(retiring.await(5, SECONDS)).isTrue();
            final var closed = registry.closeAfterExecutorDrainAsync();
            assertThat(closed).isNotDone();
            final var store = new DaemonStateStore(DaemonPaths.forInstance(daemon.discovery.instance()));
            try (var competing = store.tryLock()) {
                replay.observe("lock", competing == null ? "held" : "free");
            }
            cleanup.complete(null);
            if (overrun) {
                assertThatThrownBy(() -> closed.get(5, SECONDS)).isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(InterruptedException.class);
                try (var competing = store.tryLock()) {
                    replay.observe("command", competing == null ? "held" : "free");
                }
                response.complete(CliExecutionResult.success("sent", ""));
            }
            assertThat(daemon.awaitStopped()).isEqualTo(CliExitCode.SUCCESS.code());
            assertThat(store.read()).isNull();
            try (var competing = store.tryLock()) {
                replay.observe("instance", competing == null ? "held" : "released");
            }
        }
        replay.finish();
    }

    private static String result(final List<PendingReply> replies) throws IOException {
        final CliExitCode first = replies.get(0).await().category();
        for (int i = 1; i < replies.size(); i++) {
            assertThat(replies.get(i).await().category()).isEqualTo(first);
        }
        return switch (first) {
            case SUCCESS -> "success";
            case DAEMON_BUSY -> "refused";
            case DAEMON_AMBIGUOUS -> "ambiguous";
            default -> throw new AssertionError(first);
        };
    }

    private static void holdEvictedClose(final DaemonMailerRegistry registry, final CompletableFuture<Void> cleanup,
            final CountDownLatch retiring) throws Exception {
        final Mailer old = mock(Mailer.class);
        doThrow(new InterruptedException("interrupted close observation")).when(old).close();
        when(old.closeAsync()).thenReturn(cleanup);
        try (var lease = registry.acquire(profile("old"), () -> old)) { }
        final Mailer replacement = mock(Mailer.class);
        doAnswer(call -> { retiring.countDown(); return null; }).when(replacement).close();
        // Eviction reasserts the interrupt on its caller. Isolate that thread from the replay controller.
        final FutureTask<Void> eviction = new FutureTask<>(() -> {
            try (var lease = registry.acquire(profile("new"), () -> replacement)) { }
            return null;
        });
        new Thread(eviction, "daemon-test-eviction").start();
        eviction.get(5, SECONDS);
        assertThat(registry.closeFailureCount()).isOne();
    }

    private static CliMailerProfile profile(final String host) {
        final Properties properties = new Properties();
        properties.setProperty(ConfigLoader.Property.SMTP_HOST.key(), host + ".example.test");
        return CliMailerProfile.create(ConfigLoader.builder().withProperties(properties).load(), List.of(), new byte[32]);
    }
}
