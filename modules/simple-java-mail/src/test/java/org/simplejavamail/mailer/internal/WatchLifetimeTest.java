package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Change real cluster membership while the old watch still has a snapshot in flight. */
@Timeout(25)
class WatchLifetimeTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final CountDownLatch reading = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger oldSignals = new AtomicInteger();
    private final AtomicInteger newSignals = new AtomicInteger();
    private final IllegalStateException failure = new IllegalStateException("Fallback temporarily unreadable");
    private Future<Boolean> previous;
    private PoolCapacityWatch replacement;
    private Mailer peer;
    private int holdAt;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(WatchLifetimeTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported registration");
        scenario.checkConfiguration(Map.of("watches", 2), Map.of("Variant", "correct"), constants);
        require(List.of(
                "inspect retire respond", "refresh retire replace respond join", "inspect join respond retire",
                "refresh join respond retire", "switch failure join recover retire", "switch failure recover retire")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported schedule");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        play(scenario.inputs, replay);
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    @SuppressWarnings("try")
    private void play(final List<String> inputs, final ExecutionScenario.Replay replay) throws Exception {
        final var inspector = Executors.newSingleThreadExecutor();
        final boolean switching = inputs.contains("switch");
        final var policy = FailoverPolicy.builder().withPrimaryRecheckInterval(Duration.ofHours(1)).build();
        try (var fallback = ObservedPool.build(() -> { throw failure; }, () ->
                     mail.mailerBuilder().withSMTPServer("localhost", 1).withConnectionPoolConfig(pool()).buildMailer());
             var primary = ObservedPool.build(this::inspect, () ->
                     mail.mailerBuilder().withSMTPServer("localhost", 1).withConnectionPoolConfig(pool())
                             .withFailoverMailer(fallback, policy).buildMailer());
             var watch = new PoolCapacityWatch(primary, oldSignals::incrementAndGet)) {
            try {
                for (String step : inputs) {
                    switch (step) {
                        case "inspect":
                        case "refresh":
                            holdAt = step.equals("inspect") ? 1 : 2;
                            previous = inspector.submit(watch::refreshAndCheckCapacity);
                            await(reading, "blocked membership read");
                            break;
                        case "respond":
                            release.countDown();
                            replay.observe("old", await(previous, "first inspection returned") ? "available" : "discarded");
                            break;
                        case "join":
                            replay.observe("opening", addPeer(switching ? fallback : primary));
                            break;
                        case "retire":
                            watch.close();
                            final int before = oldSignals.get();
                            primary.definition().recovery.signalCapacityChange();
                            replay.observe("detached", before == oldSignals.get() ? "quiet" : "signalled");
                            break;
                        case "replace":
                            replacement = new PoolCapacityWatch(primary, newSignals::incrementAndGet);
                            replay.observe("replacement", replacement.refreshAndCheckCapacity() ? "available" : "blocked");
                            break;
                        case "switch":
                            assertThat(watch.refreshAndCheckCapacity()).isTrue();
                            primary.connectionObserver().connectionStarting().failed(new ConnectException());
                            break;
                        case "failure":
                            assertThatThrownBy(watch::refreshAndCheckCapacity).isSameAs(failure);
                            break;
                        case "recover":
                            final int starts = oldSignals.get();
                            primary.connectionObserver().connectionStarting().connected();
                            replay.observe("recovery", starts < oldSignals.get() ? "owner" : "quiet");
                            assertThat(watch.refreshAndCheckCapacity()).isTrue();
                            break;
                        default:
                            throw new AssertionError(step);
                    }
                }
            } finally {
                release.countDown();
                if (replacement != null) {
                    replacement.close();
                }
                if (peer != null) {
                    peer.close();
                }
            }
        } finally {
            inspector.shutdown();
            ReplayBarrier.awaitTermination(inspector);
        }
    }

    private void inspect() {
        if (reads.incrementAndGet() == holdAt) {
            reading.countDown();
            await(release, "return old membership snapshot");
        }
    }

    private String addPeer(final MailerImpl stage) {
        final int old = oldSignals.get();
        final int fresh = newSignals.get();
        final var config = pool().toBuilder().withClusterKey(stage.getOperationalConfig().getClusterKey()).build();
        peer = mail.mailerBuilder().withSMTPServer("localhost", 1).withConnectionPoolConfig(config).buildMailer();
        if (old < oldSignals.get()) {
            return fresh < newSignals.get() ? "both" : "owner";
        }
        return fresh < newSignals.get() ? "replacement" : "quiet";
    }

    private static ConnectionPoolConfig pool() {
        return ConnectionPoolConfig.builder().withCoreSize(0).withMaxSize(1).build();
    }
}
