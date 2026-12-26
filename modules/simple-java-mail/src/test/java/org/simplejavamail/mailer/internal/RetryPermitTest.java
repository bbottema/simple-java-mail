package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.MailFailureKind;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Count usable permits by reserving them, including while a withdrawn retry waits for reporting. */
@Timeout(25)
class RetryPermitTest {
    private final CountDownLatch startDispatcher = new CountDownLatch(1);
    private final CountDownLatch dispatched = new CountDownLatch(1);
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final MailSendOperation<?> operation = mock(MailSendOperation.class);
    private final AtomicReference<Runnable> alarm = new AtomicReference<>();
    private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> schedule(final Runnable action, final long delay, final TimeUnit unit) {
            alarm.set(action);
            return super.schedule(action, delay, unit);
        }
    };
    private final MailSendRetryCoordinator coordinator = new MailSendRetryCoordinator(2, timers, task -> new Thread(() -> {
        try {
            await(startDispatcher, "start dispatcher");
            task.run();
        } finally {
            stopped.countDown();
        }
    }));

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(RetryPermitTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " unsupported permit mode");
        require(String.join(" ", scenario.inputs).matches("fill fire (dispatch )?withdraw report replace repeat finish"),
                scenario.id + " invalid ticket schedule");
        scenario.checkConfiguration(Map.of("tickets", 3, "permits", 2), Map.of("Capacity", 2, "Variant", "correct"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @SuppressWarnings("try") // Close at the scheduled checkpoint, and also on an assertion failure.
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        doAnswer(call -> {
            call.getArgument(0, Runnable.class).run();
            return null;
        }).when(operation).withinParticipants(any(Runnable.class));
        doAnswer(call -> {
            dispatched.countDown();
            return null;
        }).when(operation).resume(any());

        try (var first = reserve(); var second = reserve()) {
            replay.observe("initial", room());
            first.activate();
            alarm.get().run();
            if (scenario.inputs.contains("dispatch")) {
                startDispatcher.countDown();
                await(dispatched, "retry handed to operation");
            }
            first.withdraw();
            // The dispatcher may now run, but cannot take the withdrawn ticket.
            startDispatcher.countDown();
            replay.observe("waiting", room());
            first.close();
            replay.observe("released", room());
            try (var third = reserve()) {
                first.close();
                alarm.get().run();
                replay.observe("replacement", room());
            }
            second.close();
            replay.observe("drained", room());
            try (var barrier = reserve()) {
                barrier.activate();
                alarm.get().run();
                await(dispatched, "dispatcher ran after withdrawal");
            }
            if (!scenario.inputs.contains("dispatch")) {
                verify(operation, never()).resume(first);
            }
            replay.finish();
        } finally {
            startDispatcher.countDown();
            coordinator.close();
            timers.shutdownNow();
            await(stopped, "dispatcher shutdown");
            ReplayBarrier.awaitTermination(timers);
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private MailSendRetryCoordinator.Ticket reserve() {
        return coordinator.reserve(operation, Duration.ofHours(1));
    }

    private String room() {
        final var probes = new ArrayList<MailSendRetryCoordinator.Ticket>();
        try {
            while (probes.size() < 3) {
                probes.add(reserve());
            }
            return "extra";
        } catch (MailerException full) {
            assertThat(full.getKind()).isEqualTo(MailFailureKind.CAPACITY);
            return new String[]{"full", "one", "two"}[probes.size()];
        } finally {
            probes.forEach(MailSendRetryCoordinator.Ticket::close);
        }
    }
}
