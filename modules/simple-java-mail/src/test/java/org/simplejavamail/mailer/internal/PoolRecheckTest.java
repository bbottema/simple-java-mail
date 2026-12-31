package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservation;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold the final pool check open while a queue wake, a pool change and grant expiry compete. */
@Timeout(30)
class PoolRecheckTest {
    private final CountDownLatch checking = new CountDownLatch(1);
    private final CountDownLatch answer = new CountDownLatch(1);
    private final AtomicInteger entries = new AtomicInteger();
    private Future<?> initial;
    private SendReservation successor;
    private String response;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(PoolRecheckTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        ExecutionScenario.require(scenario.variant.equals("current") && cycle.equals("none"), scenario.id + " unsupported check");
        scenario.checkConfiguration(Map.of("places", 1), Map.of("Variant", "current"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var callback = Executors.newSingleThreadExecutor();
        try (var source = new DispatchReplay(1, this::readPool, Runnable::run, grant -> {
            entries.incrementAndGet();
            return PullResult.WAIT_FOR_WORK;
        })) {
            try {
                for (String input : scenario.inputs) {
                    switch (input) {
                        case "inspect":
                            final var task = source.inspect();
                            assertThat(task).as("initial pooled grant").isNotNull();
                            initial = callback.submit(task);
                            await(checking, "grant held during final pool check");
                            source.checkHeld(1);
                            replay.observe("final-check", "checking");
                            break;
                        case "wake":
                            final long before = source.wakeGeneration();
                            source.wake();
                            assertThat(answer.getCount()).isOne();
                            assertThat(source.wakeGeneration()).as("application wake before the pool reply").isGreaterThan(before);
                            break;
                        case "signal":
                            source.signal();
                            assertThat(source.inspect()).isNull();
                            break;
                        case "expire":
                            source.expire();
                            successor = source.reserve();
                            replay.observe("successor", "reserved");
                            break;
                        case "room":
                        case "failure":
                        case "full":
                            response = input;
                            answer.countDown();
                            await(initial, "final pool answer processed");
                            source.checkHeld(successor == null ? 0 : 1);
                            replay.observe("reply", entries.get() == 0 ? "skipped" : "entered");
                            break;
                        case "shared-full":
                        case "shared-failure":
                            // Both upstream outcomes reach a registration as UNAVAILABLE.
                            // The shared dispatcher itself is covered in CapacityDispatchTest.
                            checking.countDown();
                            source.sharedUnavailable();
                            replay.observe("reply", entries.get() == 0 ? "skipped" : "entered");
                            break;
                        case "release":
                            assertThat(source.inspect()).isNull();
                            successor.close();
                            replay.observe("released", nextRead(source));
                            break;
                        case "opening":
                            source.reserve().close();
                            replay.observe("opening", nextRead(source));
                            break;
                        case "recover":
                            source.signal();
                            replay.observe("recovery", nextRead(source));
                            break;
                        case "restart":
                            source.wake();
                            replay.observe("restart", nextRead(source));
                            break;
                        default:
                            throw new AssertionError(input);
                    }
                }
                source.checkHeld(0);
                replay.finish();
            } finally {
                answer.countDown();
                if (successor != null) {
                    successor.close();
                }
            }
        } finally {
            callback.shutdownNow();
            ReplayBarrier.awaitTermination(callback);
        }
        scenario.report();
    }

    private boolean readPool() {
        if (checking.getCount() > 0) {
            checking.countDown();
            await(answer, "return controlled pool response");
            if ("failure".equals(response)) {
                throw new IllegalStateException("Pool temporarily unreadable");
            }
            return "room".equals(response);
        }
        return true;
    }

    // One completed inspection settles absence. No timed poll can prove that a task will never arrive.
    private String nextRead(final DispatchReplay source) {
        final int before = entries.get();
        final Runnable next = source.inspect();
        if (next != null) {
            next.run();
        }
        source.checkHeld(0);
        assertThat(entries.get()).isEqualTo(before + (next == null ? 0 : 1));
        return entries.get() == before ? "quiet" : "entered";
    }
}
