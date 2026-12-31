package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.PullResult;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold two generations inside application code, then choose which callback returns first. */
@Timeout(30)
class CallbackOverlapTest {
    private final ExecutorService callbacks = Executors.newFixedThreadPool(2);
    private final Read old = new Read();
    private final Read fresh = new Read();
    private final AtomicInteger entries = new AtomicInteger();
    private volatile Read next;
    private Runnable pending;
    private boolean reject;
    private boolean failCheck;
    private boolean wokeDuringBothReads;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(CallbackOverlapTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        ExecutionScenario.require(scenario.variant.equals("current") && cycle.equals("none"), scenario.id + " unsupported check");
        scenario.checkConfiguration(Map.of("places", 2, "parallelism", 2), Map.of("Limit", 2, "Variant", "current"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        try (var source = new DispatchReplay(2, this::check, this::execute, this::claim)) {
            try {
                for (String input : scenario.inputs) {
                    apply(source, input, replay);
                }
                if (scenario.id.equals("callbacks-two-reads-wake")) {
                    assertThat(wokeDuringBothReads).as("application wake while both reads were waiting").isTrue();
                }
                source.checkHeld(0);
                replay.finish();
            } finally {
                old.release.countDown();
                fresh.release.countDown();
                callbacks.shutdown();
                ReplayBarrier.awaitTermination(callbacks);
            }
        }
        scenario.report();
    }

    private void apply(final DispatchReplay source, final String input, final ExecutionScenario.Replay replay) throws Exception {
        switch (input) {
            case "start":
                old.begin(source);
                replay.observe("first", occupied(source));
                break;
            case "pause":
                source.pause();
                break;
            case "resume":
                source.resume();
                break;
            case "wake":
                final long before = source.wakeGeneration();
                source.wake();
                if (old.reading() && fresh.reading()) {
                    source.checkHeld(2);
                    assertThat(source.wakeGeneration()).as("application wake before either reply").isGreaterThan(before);
                    wokeDuringBothReads = true;
                }
                break;
            case "overlap":
                fresh.begin(source);
                replay.observe("overlap", occupied(source));
                break;
            case "old-empty":
            case "old-throw":
            case "old-continue":
                old.finish(input);
                replay.observe("old-left", occupied(source));
                break;
            case "fresh-empty":
            case "fresh-throw":
            case "fresh-continue":
                fresh.finish(input);
                replay.observe("fresh-left", occupied(source));
                break;
            case "offer":
                pending = source.inspect();
                assertThat(pending).isNotNull();
                break;
            case "reject":
            case "fail-check":
                refuse(input);
                replay.observe("refused", occupied(source));
                break;
            case "probe":
                replay.observe("probe", probe(source));
                break;
            case "opening":
                source.reserve().close();
                replay.observe("opening", probe(source));
                break;
            case "recover":
                source.signal();
                replay.observe("recovery", probe(source));
                break;
            case "restart":
                source.wake();
                replay.observe("restart", probe(source));
                break;
            default:
                throw new AssertionError(input);
        }
    }

    private String occupied(final DispatchReplay source) {
        return Integer.toString(source.held());
    }

    private void refuse(final String input) {
        final int before = entries.get();
        reject = input.equals("reject");
        failCheck = input.equals("fail-check");
        pending.run();
        assertThat(entries.get()).isEqualTo(before);
        reject = false;
        failCheck = false;
        pending = null;
    }

    private boolean check() {
        if (failCheck) {
            throw new IllegalStateException("Pool temporarily unreadable");
        }
        return true;
    }

    private void execute(final Runnable task) {
        if (reject) {
            throw new RejectedExecutionException("No callback worker");
        }
        task.run();
    }

    private PullResult claim(final AdmissionGrant grant) {
        entries.incrementAndGet();
        final Read read = next;
        if (read == null) {
            return PullResult.WAIT_FOR_WORK;
        }
        read.inside.countDown();
        await(read.release, "finish the application read");
        if (read.outcome.endsWith("-throw")) {
            throw new IllegalStateException("Source read failed");
        }
        return read.outcome.endsWith("-empty") ? PullResult.WAIT_FOR_WORK : PullResult.CONTINUE;
    }

    private String probe(final DispatchReplay source) {
        final int before = entries.get();
        final Runnable next = source.inspect();
        if (next != null) {
            next.run();
        }
        source.checkHeld(0);
        assertThat(entries.get()).isEqualTo(before + (next == null ? 0 : 1));
        return entries.get() == before ? "quiet" : "entered";
    }

    private final class Read {
        private final CountDownLatch inside = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private Future<?> done;
        private String outcome;

        void begin(final DispatchReplay source) {
            final var offer = source.inspect();
            assertThat(offer).as("callback offered").isNotNull();
            next = this;
            done = callbacks.submit(offer);
            await(inside, "application read started");
            next = null;
        }

        boolean reading() {
            return inside.getCount() == 0 && release.getCount() == 1;
        }

        void finish(final String result) throws Exception {
            outcome = result;
            release.countDown();
            await(done, "application read returned its grant");
        }
    }
}
