package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.mailer.CapacityRegistration;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;

/** A worker can finish its last empty read just as an outbox signals new work. */
@Timeout(15)
class InspectionHandoffTest {
    private final ArrayDeque<Runnable> workers = new ArrayDeque<>();
    private final ArrayDeque<String> callbacks = new ArrayDeque<>();
    private Runnable afterLastRead;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(InspectionHandoffTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " unsupported inspection");
        scenario.checkConfiguration(Map.of("listeners", 2), Map.of("Variant", "correct"), constants);
        require(List.of("request during offer settle", "request twice offer settle",
                "request empty wake offer settle", "request again wake offer settle")
                .contains(String.join(" ", scenario.inputs)), scenario.id + " unsupported schedule");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
        try (var owner = mail.mailerBuilder().withTransportModeLoggingOnly(true).buildMailer()) {
            final var mailer = spy((MailerImpl) owner);
            final var gate = spy(mailer.requireAdmission());
            doReturn(gate).when(mailer).requireAdmission();
            doAnswer(call -> {
                call.callRealMethod();
                // Publication follows the last registration read, before the worker gives up the cursor.
                if (afterLastRead != null) {
                    assertThat(Thread.holdsLock(gate)).isFalse();
                    final Runnable signal = afterLastRead;
                    afterLastRead = null;
                    signal.run();
                }
                return null;
            }).when(gate).publishChanges();

            // Capture scheduled work without changing any dispatcher, registration or handler state.
            try (var pool = mockConstruction(ThreadPoolExecutor.class, (executor, context) ->
                    doAnswer(call -> {
                        workers.addLast(call.getArgument(0));
                        return null;
                    }).when(executor).execute(any(Runnable.class)));
                 var dispatcher = new CapacityDispatcher(mailer);
                 var billing = dispatcher.builder().onAsyncCapacity(() -> callbacks.addLast("billing")).register();
                 var orders = dispatcher.builder().onAsyncCapacity(() -> callbacks.addLast("orders")).register()) {
                assertThat(pool.constructed()).hasSize(1);
                // Drain both initial notifications and the final empty pass. Billing is next again.
                inspect();
                inspect();
                inspect();
                assertThat(callbacks).containsExactly("billing", "orders");
                callbacks.clear();
                assertThat(workers).isEmpty();
                for (String input : scenario.inputs) {
                    step(input, dispatcher, billing, replay);
                }
                assertThat(callbacks).isEmpty();
                assertThat(afterLastRead).isNull();
            }
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void step(final String input, final CapacityDispatcher dispatcher, final CapacityRegistration billing,
                      final ExecutionScenario.Replay replay) {
        switch (input) {
            case "request":
            case "again":
                dispatcher.requestInspection();
                replay.observe(input.equals("request") ? "scheduled" : "coalesced", pending());
                break;
            case "empty":
            case "settle":
                inspect();
                replay.observe(input.equals("empty") ? "empty" : "settled", pending());
                break;
            case "wake":
                billing.wakeUp();
                replay.observe("pending", pending());
                break;
            case "during":
            case "twice":
                afterLastRead = () -> {
                    billing.wakeUp();
                    if (input.equals("twice")) {
                        billing.wakeUp();
                    }
                };
                inspect();
                replay.observe("pending", pending());
                break;
            case "offer":
                inspect();
                replay.observe("callback", callbacks.isEmpty() ? "none" : callbacks.removeFirst());
                break;
            default:
                throw new AssertionError(input);
        }
    }

    private void inspect() {
        assertThat(workers).as("one inspection owns the cursor").hasSize(1);
        workers.removeFirst().run();
    }

    private String pending() {
        if (workers.isEmpty()) {
            return "idle";
        }
        return workers.size() == 1 ? "one" : "duplicate";
    }
}
