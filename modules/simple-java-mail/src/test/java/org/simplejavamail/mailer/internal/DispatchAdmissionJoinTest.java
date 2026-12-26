package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Return the last grant before, between or after visits. Only the application executor sees who won. */
@Timeout(20)
@SuppressWarnings("try")
class DispatchAdmissionJoinTest {
    private final ArrayDeque<Runnable> inspections = new ArrayDeque<>();
    private final ArrayDeque<String> offers = new ArrayDeque<>();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private FutureTask<Void> offered;
    private String owner;
    private int visits;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(DispatchAdmissionJoinTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        final String inputs = String.join(" ", scenario.inputs);
        require(List.of("offer hold release next", "offer hold visit release visit next", "offer hold visit visit release next")
                .contains(inputs), scenario.id + " invalid opening schedule");
        require(cycle.equals(inputs.contains("release visit") ? "cycle" : "none") && scenario.variant.equals("correct"),
                scenario.id + " invalid rotation");
        scenario.checkConfiguration(Map.of("listeners", 2, "places", 1),
                Map.of("Limit", 1, "Variant", "fifo", "Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        runSchedule(scenario, false);
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    void runSchedule(final ExecutionScenario scenario, final boolean pooled) throws Exception {
        final var replay = scenario.replay();
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var mailer = mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .buildMailer()) {
            final var ownerMailer = spy((MailerImpl) mailer);
            final var dispatcher = spy(new CapacityDispatcher(ownerMailer));
            if (pooled) {
                // Both inspections see room. Only the admission gate changes between visits.
                doReturn(true).when(ownerMailer).supportsPoolCapacity();
                final var capacity = mock(Mailer.Capacity.class);
                doReturn(true).when(capacity).hasPoolCapacity();
                doReturn(capacity).when(ownerMailer).capacity();
                final var check = mock(CapacityDispatcher.PoolCheck.class);
                doReturn(CapacityDispatcher.PoolAnswer.AVAILABLE).when(check).answer();
                doReturn(check).when(dispatcher).requestPoolCheck();
            }
            try (var pool = mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                    doAnswer(call -> {
                        inspections.addLast(call.getArgument(0));
                        return null;
                    }).when(executor).execute(any(Runnable.class)));
                 dispatcher;
                 var billing = register(dispatcher, "Billing", pooled);
                 var orders = register(dispatcher, "Orders", pooled)) {
                inspections.remove().run();
                replay.observe("first", offers.remove());
                final var running = offered;
                new Thread(running, "first-grant").start();
                try {
                    await(entered, "first grant held");
                    replay.observe("owner", owner);
                    final int releaseAfter = scenario.inputs.indexOf("release") - 2;
                    if (releaseAfter == 0) {
                        returnPlace(dispatcher, running, replay);
                    } else {
                        doAnswer(call -> {
                            final Object result = call.callRealMethod();
                            if (++visits == releaseAfter) {
                                returnPlace(dispatcher, running, replay);
                            }
                            return result;
                        }).when(dispatcher).inspectNext();
                    }
                    // A scan can finish empty and leave the opening to the next pass.
                    inspections.remove().run();
                    if (offers.isEmpty() && !inspections.isEmpty()) {
                        inspections.remove().run();
                    }
                    replay.observe("next", offers.isEmpty() ? "none" : offers.remove());
                    replay.finish();
                } finally {
                    release.countDown();
                    await(running, "grant returned");
                }
            }
        }
    }

    private CapacityRegistration register(final CapacityDispatcher dispatcher, final String name, final boolean pooled) {
        final var builder = dispatcher.builder().withExecutor(task -> {
            offers.addLast(name);
            offered = new FutureTask<>(task, null);
        });
        return pooled ? builder.onAdmissionGrantedWhenPoolHasRoom(grant -> hold(name)).register()
                : builder.onAdmissionGranted(grant -> hold(name)).register();
    }

    private PullResult hold(final String name) {
        owner = name;
        entered.countDown();
        await(release, "return unused grant");
        return PullResult.CONTINUE;
    }

    private void returnPlace(final CapacityDispatcher dispatcher, final FutureTask<Void> running,
                             final ExecutionScenario.Replay replay) throws Exception {
        assertThat(Thread.holdsLock(dispatcher.decisions)).isFalse();
        release.countDown();
        await(running, "return between visits");
        replay.observe("returned", dispatcher.admission.hasCapacity() ? "free" : "busy");
    }
}
