package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold a callback at each boundary where pause, a sibling or closure can withdraw its permission. */
@Timeout(30)
class ListenerPublicationTest {
    private final CountDownLatch blocked = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private final AtomicInteger entries = new AtomicInteger();
    private final ArrayDeque<Runnable> tasks = new ArrayDeque<>();
    private final ExecutorService caller = Executors.newSingleThreadExecutor();
    private final ScheduledThreadPoolExecutor alarms = new ScheduledThreadPoolExecutor(1) {
        @Override
        public ScheduledFuture<?> schedule(final Runnable task, final long delay, final TimeUnit unit) {
            hold();
            return super.schedule(task, delay, unit);
        }
    };
    private MailSendAdmission admission;
    private MailerImpl mailer;
    private Future<?> running;
    private SendReservation successor;
    private boolean blockInCallback;
    private boolean blockInLookup;
    private boolean waiting;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ListenerPublicationTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("current") && cycle.equals("none"), scenario.id + " unsupported registration");
        final int places = scenario.inputs.contains("sibling") ? 2 : 1;
        scenario.checkConfiguration(Map.of("places", places), Map.of("Limit", places, "Variant", "current"), constants);
        require(List.of(
                "schedule pause resume probe run-old probe", "schedule close run-old probe",
                "schedule sibling empty wake run-sibling probe", "schedule sibling pause resume run-old run-sibling probe",
                "schedule recheck pause resume answer probe", "schedule recheck close answer probe",
                "schedule install pause resume answer probe", "schedule install close answer probe",
                "schedule fifo pause resume answer probe", "schedule fifo close answer probe",
                "schedule hold close exit probe", "schedule hold pause resume exit probe")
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
        final int places = inputs.contains("sibling") ? 2 : 1;
        admission = new MailSendAdmission(places, 0, MailSendRejectedException::new, this::clock);
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var owner = mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(places).withQueueCapacity(0).build())
                .buildMailer()) {
            mailer = spy((MailerImpl) owner);
            doReturn(admission).when(mailer).requireAdmission();
            final var operations = spy(mailer.operations());
            alarms.setRemoveOnCancelPolicy(true);
            doReturn(alarms).when(operations).timers();
            doReturn(operations).when(mailer).operations();
            final var dispatcher = DispatchReplay.manualDispatcher(mailer);
            final var options = owner.capacity().listener().withExecutor(tasks::add).withParallelism(places);
            if (inputs.contains("install")) {
                options.withGrantExpiry(Duration.ofHours(1));
            }
            if (inputs.contains("recheck")) {
                installPool(dispatcher);
                options.onAdmissionGrantedWhenPoolHasRoom(grant -> read());
            } else {
                options.onAdmissionGranted(grant -> read());
            }
            try (var registration = new CapacityRegistrationImpl(dispatcher, options, false)) {
                for (String step : inputs) {
                    apply(registration, step, replay);
                }
            } finally {
                release.countDown();
                if (successor != null) {
                    successor.close();
                }
                admission.stop();
                caller.shutdownNow();
                alarms.shutdownNow();
                ReplayBarrier.awaitTermination(caller);
                ReplayBarrier.awaitTermination(alarms);
            }
        }
    }

    private void installPool(final CapacityDispatcher dispatcher) {
        final var lookup = mock(CapacityDispatcher.PoolCheck.class);
        when(lookup.answer()).thenReturn(CapacityDispatcher.PoolAnswer.AVAILABLE);
        doReturn(lookup).when(dispatcher).requestPoolCheck();
        final var view = mock(Mailer.Capacity.class);
        doReturn(view).when(mailer).capacity();
        doReturn(true).when(mailer).supportsPoolCapacity();
        when(view.hasPoolCapacity()).thenAnswer(call -> {
            if (blockInLookup) {
                hold();
            }
            return true;
        });
    }

    private void apply(final CapacityRegistrationImpl registration, final String step,
                       final ExecutionScenario.Replay replay) throws Exception {
        switch (step) {
            case "schedule":
            case "sibling":
                DispatchReplay.offer(registration, 0, 0).run();
                break;
            case "pause":
                registration.pause();
                break;
            case "resume":
                registration.resume();
                break;
            case "close":
                replay.observe("retirement", registration.closeAsync().isDone() ? "closed" : "pending");
                break;
            case "wake":
                registration.wakeUp();
                break;
            case "empty":
            case "run-old":
            case "run-sibling":
                final int before = entries.get();
                tasks.remove().run();
                replay.observe(step.equals("run-sibling") ? "sibling" : "old", entrySince(before));
                break;
            case "hold":
            case "fifo":
            case "install":
            case "recheck":
                start(step);
                break;
            case "answer":
                // A successor must keep the place even when an old lookup or timer finally returns.
                if (successor == null) {
                    successor = reserve();
                }
                release.countDown();
                await(running, "old task retired");
                replay.observe("answered", entrySince(0));
                assertThat(request().reserveIfAvailable()).isEmpty();
                assertThat(alarms.getQueue()).isEmpty();
                successor.close();
                break;
            case "exit":
                release.countDown();
                await(running, "entered callback returned");
                replay.observe("returned", entries.get() == 1 ? "once" : "unexpected");
                break;
            case "probe":
                final var offer = DispatchReplay.offer(registration, 0, 0);
                replay.observe("probe", offer == null ? "quiet" : "offered");
                if (offer != null) {
                    final int initial = entries.get();
                    offer.run();
                    tasks.remove().run();
                    assertThat(entries.get()).isEqualTo(initial + 1);
                }
                break;
            default:
                throw new AssertionError(step);
        }
    }

    private void start(final String step) {
        waiting = step.equals("fifo");
        if (waiting) {
            successor = reserve();
        }
        blockInCallback = step.equals("hold");
        blockInLookup = step.equals("recheck");
        running = caller.submit(tasks.remove());
        await(blocked, step);
        assertThat(request().reserveIfAvailable()).isEmpty();
    }

    private long clock() {
        if (waiting) {
            blocked.countDown();
        }
        return System.nanoTime();
    }

    private void hold() {
        blocked.countDown();
        await(release, "continue offer");
    }

    private PullResult read() {
        entries.incrementAndGet();
        if (blockInCallback) {
            hold();
        }
        return WAIT_FOR_WORK;
    }

    private String entrySince(final int previous) {
        return entries.get() == previous ? "quiet" : "entered";
    }

    private SendReservationBuilderImpl request() {
        return new SendReservationBuilderImpl(mailer);
    }

    private SendReservation reserve() {
        return request().reserveIfAvailable().orElseThrow();
    }
}
