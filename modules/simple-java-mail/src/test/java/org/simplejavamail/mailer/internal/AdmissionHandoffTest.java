package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.api.mailer.PullResult.WAIT_FOR_WORK;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Compete against the actual listener before it can return from a withdrawn FIFO request. */
@Timeout(35)
class AdmissionHandoffTest {
    private final ExecutorService callers = Executors.newFixedThreadPool(2);
    private final ConcurrentHashMap<Thread, CountDownLatch> arrivals = new ConcurrentHashMap<>();
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<String> claims = new LinkedBlockingQueue<>();
    private final List<Future<?>> work = new ArrayList<>();
    private final CountDownLatch billingDone = new CountDownLatch(1);
    private final CountDownLatch directDone = new CountDownLatch(1);
    private final AtomicInteger openings = new AtomicInteger();
    private MailSendAdmission gate;
    private MailerImpl mailer;
    private SendReservation incumbent;
    private SendReservation extra;
    private SendReservation newcomer;
    private CapacityRegistration billing;
    private Runnable offered;
    private String winner;
    private boolean withdraw;
    private ExecutionScenario.Replay replay;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(AdmissionHandoffTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(cycle.equals("none") && scenario.variant.equals("correct"), scenario.id + " invalid handoff configuration");
        final boolean spare = scenario.driver == ExecutionDriver.SPARE;
        final int places = spare ? 2 : 1;
        scenario.checkConfiguration(Map.of("places", places), Map.of("Places", places, "Variant", "correct"), constants);
        final var inputs = String.join(" ", scenario.inputs);
        if (spare) {
            require(inputs.equals("fill join release claim offer enter close"), scenario.id + " unsupported spare schedule");
        } else {
            require(List.of("join release first orders", "join withdraw release orders",
                    "join queue-direct release first second orders", "join queue-direct withdraw release first orders")
                    .contains(inputs), scenario.id + " unsupported FIFO schedule");
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @SuppressWarnings("try")
    void replay(final ExecutionScenario scenario) throws Exception {
        replay = scenario.replay();
        final int places = scenario.bound("places");
        gate = new MailSendAdmission(places, 0, MailSendRejectedException::new, this::readClock);
        try (var owner = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder()
                .withTransportModeLoggingOnly(true)
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(places).withQueueCapacity(0).build())
                .buildMailer()) {
            // Install a clock on a real gate without changing the shipped executor. The
            // listener and every competing reservation use this same admission decision.
            mailer = spy((MailerImpl) owner);
            doReturn(gate).when(mailer).requireAdmission();
            try (var dispatcher = new CapacityDispatcher(mailer)) {
                if (places == 1) {
                    contend(dispatcher, scenario.inputs);
                } else {
                    announce(dispatcher, scenario.inputs);
                }
            } finally {
                gate.stop();
                billingDone.countDown();
                directDone.countDown();
                callers.shutdownNow();
                ReplayBarrier.awaitTermination(callers);
            }
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    // Only the FIFO ticket needs the clock here. All places are untimed. The next
    // gate operation cannot pass this caller until it joins the queue and waits.
    private long readClock() {
        final var arrival = arrivals.remove(Thread.currentThread());
        if (arrival != null) {
            arrival.countDown();
        }
        return System.nanoTime();
    }

    private void join(final Runnable action) {
        final var joined = new CountDownLatch(1);
        work.add(callers.submit(() -> {
            arrivals.put(Thread.currentThread(), joined);
            action.run();
        }));
        await(joined, "FIFO arrival");
    }

    @SuppressWarnings("try") // Keep the reservation until the controller releases the winner.
    private void requestDirect() {
        try (var reservation = request().waitUpTo(Duration.ofSeconds(25)).orElseThrow()) {
            claims.add("direct");
            await(directDone, "return direct reservation");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private SendReservationBuilderImpl request() {
        return new SendReservationBuilderImpl(mailer);
    }

    @SuppressWarnings("try") // Both registrations must be live throughout the FIFO race.
    private void contend(final CapacityDispatcher dispatcher, final List<String> inputs) throws Exception {
        try (var registration = dispatcher.builder().withExecutor(tasks::add).onAdmissionGranted(grant -> {
            claims.add("billing");
            await(billingDone, "return Billing's grant");
            return WAIT_FOR_WORK;
        }).register()) {
            billing = registration;
            offered = take(tasks);
            incumbent = request().reserveIfAvailable().orElseThrow();
            try (var orders = dispatcher.builder().withExecutor(tasks::add).onAdmissionGranted(grant -> {
                claims.add("orders");
                return WAIT_FOR_WORK;
            }).register()) {
                for (String input : inputs) {
                    apply(input);
                }
            }
        }
    }

    private void apply(final String input) throws Exception {
        switch (input) {
            case "join":
                join(offered);
                break;
            case "queue-direct":
                join(this::requestDirect);
                break;
            case "withdraw":
                withdraw = true;
                break;
            case "release":
                // Prevent a notified waiter from cleaning up its own stale ticket.
                synchronized (gate) {
                    if (withdraw) {
                        assertThat(billing.closeAsync()).isCompleted();
                    }
                    incumbent.close();
                    newcomer = request().reserveIfAvailable().orElse(null);
                }
                replay.observe("immediate", newcomer == null ? "blocked" : "granted");
                break;
            case "first":
            case "second":
                returnClaim();
                winner = take(claims);
                replay.observe(input, winner);
                assertThat(request().reserveIfAvailable()).isEmpty();
                break;
            case "orders":
                returnClaim();
                if (newcomer != null) {
                    newcomer.close();
                }
                finishWork();
                take(tasks).run();
                replay.observe("successor", take(claims));
                assertThat(tasks).isEmpty();
                assertThat(claims).isEmpty();
                assertThat(gate.availablePlaces()).isOne();
                break;
            default:
                throw new AssertionError(input);
        }
    }

    private void returnClaim() {
        if ("billing".equals(winner)) {
            billingDone.countDown();
        } else if ("direct".equals(winner)) {
            directDone.countDown();
        }
    }

    private void finishWork() throws Exception {
        for (Future<?> task : work) {
            await(task, "claim returned or withdrawn");
        }
    }

    private static <T> T take(final LinkedBlockingQueue<T> queue) throws InterruptedException {
        final T item = queue.poll(8, SECONDS);
        if (item == null) {
            throw ReplayBarrier.timeout("offer or claim");
        }
        return item;
    }

    // Keep inspection synchronous to distinguish a missing opening from a
    // dispatcher that simply has not run yet. Three slots expose excess offers.
    @SuppressWarnings("try") // Hold both probes together until the queue is demonstrably full.
    private void announce(final CapacityDispatcher dispatcher, final List<String> inputs) throws Exception {
        final var options = dispatcher.builder().withParallelism(3).withExecutor(tasks::add).onAdmissionGranted(grant -> {
            claims.add("billing");
            await(billingDone, "return parallel grant");
            return WAIT_FOR_WORK;
        });
        gate.onOpening(openings::incrementAndGet);
        try (var registration = new CapacityRegistrationImpl(DispatchReplay.manualDispatcher(mailer), options, false)) {
            for (String input : inputs) {
                switch (input) {
                    case "fill":
                        incumbent = request().reserveIfAvailable().orElseThrow();
                        replay.observe("initial", offers(registration));
                        offered = take(tasks);
                        extra = request().reserveIfAvailable().orElseThrow();
                        break;
                    case "join":
                        join(offered);
                        break;
                    case "release":
                        synchronized (gate) {
                            incumbent.close();
                            extra.close();
                            replay.observe("before", openings.get() == 0 ? "quiet" : "early");
                        }
                        break;
                    case "claim":
                        take(claims);
                        replay.observe("publication", openings.get() == 1 ? "announced" : "missing");
                        break;
                    case "offer":
                        replay.observe("offers", offers(registration));
                        break;
                    case "enter":
                        work.add(callers.submit(take(tasks)));
                        take(claims);
                        replay.observe("entries", placesHeld());
                        assertThat(request().reserveIfAvailable()).isEmpty();
                        break;
                    case "close":
                        final var closed = registration.closeAsync();
                        assertThat(closed).isNotDone();
                        billingDone.countDown();
                        finishWork();
                        await(closed, "both workers retired");
                        try (var one = request().reserveIfAvailable().orElseThrow();
                             var two = request().reserveIfAvailable().orElseThrow()) {
                            replay.observe("returned", placesHeld());
                            assertThat(request().reserveIfAvailable()).isEmpty();
                        }
                        break;
                    default:
                        throw new AssertionError(input);
                }
            }
        }
    }

    private String placesHeld() {
        return gate.reservedCount() == 2 ? "two" : "missing";
    }

    private String offers(final CapacityRegistrationImpl registration) {
        for (int i = 0; i < 3; i++) {
            final var offer = DispatchReplay.offer(registration, openings.get(), 0);
            gate.publishChanges();
            if (offer == null) {
                break;
            }
            offer.run();
        }
        return tasks.size() == 1 ? "one" : Integer.toString(tasks.size());
    }
}
