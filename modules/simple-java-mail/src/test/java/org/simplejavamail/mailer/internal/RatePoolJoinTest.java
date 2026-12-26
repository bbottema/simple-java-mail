package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.internal.batchsupport.SendingAllowance;
import org.simplejavamail.api.mailer.config.SendingRateLimit;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.ratelimit.MailSendRateLimiter;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** A peer can use the preparation turn during a pool wait. The original sender must respect that grant. */
@Timeout(20)
class RatePoolJoinTest {
    private static final SendingAllowance.PoolWait FULL = new SendingAllowance.PoolWait() {
        @Override public long precedenceNanos() { return 0; }
        @Override public boolean tryRejoin() { return true; }
        @Override public void rateGranted() { }
    };

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RatePoolJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid turn");
        scenario.checkConfiguration(Map.of("places", 1, "turns", 1), Map.of("Fault", "none"), constants);
        require(List.of("miss peer return finish send", "miss peer return finish lose send",
                        "miss peer return delay continue send")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " invalid turn order");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        if (scenario.inputs.contains("delay")) {
            new SharedPoolTurn().run(SharedPoolTurn.Change.NONE, replay);
            replay.finish();
            System.out.println("SJM-REPLAY " + scenario.id);
            return;
        }
        final var limiter = new MailSendRateLimiter(new SendingRateLimit(3, Duration.ofMinutes(1)), null, true);
        final var worker = Executors.newSingleThreadExecutor();
        final var timers = mock(ScheduledExecutorService.class);
        try (var control = spy(new MailSendControl(null, timers)); var peerControl = new MailSendControl(null, timers);
             var sender = limiter.reserve(1, control)) {
            sender.yieldForPool(FULL);
            try (var peer = limiter.reserve(1, peerControl)) {
                replay.observe("preparing", "peer");
                final var waiting = new CountDownLatch(1);
                // Observe the stop check inside the limiter without changing cancellation behavior.
                doAnswer(call -> {
                    waiting.countDown();
                    return call.callRealMethod();
                }).when(control).isStopRequested();
                final var resumed = worker.submit(() -> sender.resumeAfterPool(control, () -> { }));
                await(waiting, "sender returned to the rate queue");
                replay.observe("after-return", resumed.isDone() ? "sender" : "peer");
                peer.commit(peerControl);
                resumed.get(5, SECONDS);
                replay.observe("resumed", "sender");
            }
            if (scenario.inputs.contains("lose")) {
                sender.yieldForPool(FULL);
                sender.resumeAfterPool(control, () -> { });
                replay.observe("again", "sender");
            }
            sender.commit(control);
            try (var next = limiter.reserve(1, peerControl)) {
                next.commit(peerControl);
                replay.observe("released", "free");
            }
        } finally {
            worker.shutdownNow();
            assertThat(worker.awaitTermination(5, SECONDS)).isTrue();
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }
}
