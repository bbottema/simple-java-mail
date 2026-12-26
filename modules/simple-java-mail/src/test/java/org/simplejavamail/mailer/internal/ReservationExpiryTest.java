package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.AdmissionGrant;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSendRejectedException;
import org.simplejavamail.api.mailer.MailSubmission;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.PullResult;
import org.simplejavamail.api.mailer.SendReservation;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.ConnectionConfig;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Hold schedule() open and let the clock, the owner and another caller act independently. */
@Timeout(30)
class ReservationExpiryTest {
    private static final Duration LIFETIME = Duration.ofHours(1);

    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final Email email = mail.emailBuilder().startingBlank().fixingMessageId("<expiry@example.test>")
            .from("billing@example.org")
            .to("customer@example.org").withPlainText("invoice").buildEmail();
    private final AtomicLong clock = new AtomicLong();
    private final PausedAlarm alarm = new PausedAlarm();
    private final CompletableFuture<Boolean> entered = new CompletableFuture<>();
    private final CompletableFuture<Boolean> spend = new CompletableFuture<>();
    private final CompletableFuture<MailSubmission> submission = new CompletableFuture<>();
    private final CountDownLatch leave = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);
    private final CompletableFuture<MailSendOutcome> observed = new CompletableFuture<>();
    private MailerImpl mailer;
    private MailSendAdmission admission;
    private SendReservation reservation;
    private SendReservation successor;
    private Future<?> callback;
    private Future<SendReservation> direct;
    private CapacityRegistrationImpl registration;

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(ReservationExpiryTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        final boolean callback = scenario.variant.equals("callback");
        require((callback || scenario.variant.equals("direct")) && cycle.equals("none"), scenario.id + " invalid expiry mode");
        scenario.checkConfiguration(Map.of("places", 1), Map.of("Places", 1, "Variant", "correct", "Callback", callback), constants);
        require(scenario.inputs.get(0).equals("request") && scenario.inputs.contains("install"),
                scenario.id + " needs a timed request and a scheduler response");
        require(callback ? !scenario.inputs.contains("return")
                : !scenario.inputs.contains("retire") && !scenario.inputs.contains("exit"), scenario.id + " wrong grant owner");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    @SuppressWarnings("try")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var caller = Executors.newSingleThreadExecutor();
        final var handlers = MailSendHandlers.builder().withResultObserver(outcome -> {
            observed.complete(outcome);
            if (outcome.isSuccessful()) {
                await(finish, "let the sending worker leave");
            }
        }).build();
        try (var owner = mail.mailerBuilder().withTransportModeLoggingOnly(true)
                .withConnectionConfig(ConnectionConfig.builder().withSmtpClientHostname("probe.example.test").build())
                .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withThreadPoolSize(1).withQueueCapacity(0).build())
                .withSendHandlers(handlers)
                .buildMailer()) {
            prepare(owner, scenario.inputs.contains("finish"));
            if (scenario.variant.equals("callback")) {
                final var options = owner.capacity().listener().withGrantExpiry(LIFETIME)
                        .withExecutor(Runnable::run).onAdmissionGranted(this::accept);
                registration = new CapacityRegistrationImpl(DispatchReplay.manualDispatcher(mailer), options, false);
            }
            try {
                for (String input : scenario.inputs) {
                    apply(input, caller, replay);
                }
                replay.finish();
                assertThat(alarm.detached()).isTrue();
                assertThat(admission.reservedCount()).isZero();
                if (registration != null) {
                    await(registration.closeAsync(), "callback no longer owns a place");
                }
            } finally {
                alarm.install();
                spend.complete(false);
                leave.countDown();
                finish.countDown();
                if (successor != null) {
                    successor.close();
                }
                if (registration != null) {
                    registration.close();
                }
                if (reservation != null) {
                    reservation.close();
                }
            }
        } finally {
            caller.shutdownNow();
            alarm.shutdownNow();
            ReplayBarrier.awaitTermination(caller);
            ReplayBarrier.awaitTermination(alarm);
        }
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void apply(final String input, final ExecutorService caller, final ExecutionScenario.Replay replay) throws Exception {
        switch (input) {
            case "request":
                startRequest(caller);
                replay.observe("installing", room());
                break;
            case "install":
                alarm.install();
                replay.observe("installation", install());
                break;
            case "elapse":
                clock.set(LIFETIME.toNanos());
                break;
            case "claim":
                successor = request().reserveIfAvailable().orElseThrow();
                replay.observe("successor", room());
                break;
            case "fire":
                alarm.fire();
                replay.observe("alarm", room());
                break;
            case "release":
                successor.close();
                replay.observe("released", room());
                break;
            case "consume":
                replay.observe("transfer", consume());
                break;
            case "return":
                reservation.close();
                replay.observe("returned", room());
                break;
            case "finish":
                finishSend();
                replay.observe("finished", room());
                break;
            case "retire":
                replay.observe("registration", registration.closeAsync().isDone() ? "closed" : "closing");
                break;
            case "shutdown":
                admission.beginDraining();
                replay.observe("shutdown", room());
                break;
            case "exit":
                spend.complete(false);
                leave.countDown();
                await(callback, "unused or transferred grant returned");
                replay.observe("exit", room());
                break;
            default:
                throw new AssertionError(input);
        }
    }

    @SuppressWarnings("try") // Hold the only place while testing a second caller.
    private void finishSend() throws Exception {
        finish.countDown();
        final var send = await(submission, "transfer");
        await(send.getCompletion(), "finish successful transfer");
        assertThat(await(send.getOutcome(), "outcome")).isSameAs(observed.join());
        try (var place = request().waitUpTo(Duration.ofSeconds(5)).orElseThrow()) {
            assertThat(request().reserveIfAvailable()).isEmpty();
        }
    }

    private void startRequest(final ExecutorService caller) {
        if (registration == null) {
            direct = caller.submit(() -> request().withExpiry(LIFETIME).reserveIfAvailable().orElseThrow());
        } else {
            final var offer = DispatchReplay.offer(registration, 0, 0);
            assertThat(offer).isNotNull();
            callback = caller.submit(() -> {
                offer.run();
                entered.complete(false);
            });
        }
        await(alarm.installing, "reserved before scheduling");
    }

    private void prepare(final Mailer owner, final boolean successful) {
        mailer = spy((MailerImpl) owner);
        final var controlled = spy(mailer.operations());
        doReturn(alarm).when(controlled).timers();
        doReturn(controlled).when(mailer).operations();
        // Successful sends use the executor's own gate through worker exit. When expiry
        // competes with use, only the injected admission clock advances.
        admission = successful ? mailer.requireAdmission() : new MailSendAdmission(1, 0, MailSendRejectedException::new, clock::get);
        doReturn(admission).when(mailer).requireAdmission();
    }

    private SendReservationBuilderImpl request() {
        return new SendReservationBuilderImpl(mailer);
    }

    private PullResult accept(final AdmissionGrant grant) {
        entered.complete(true);
        if (spend.join()) {
            submission.complete(grant.sendMail(email));
        }
        await(leave, "return from callback");
        return PullResult.WAIT_FOR_WORK;
    }

    private String install() throws Exception {
        if (direct != null) {
            reservation = await(direct, "direct reservation");
            return "returned";
        }
        if (await(entered, "callback entry or withdrawal")) {
            return "entered";
        }
        await(callback, "withdrawn callback returned");
        return "skipped";
    }

    private String consume() throws Exception {
        if (reservation != null) {
            submission.complete(reservation.sendMail(email));
            assertThatThrownBy(() -> reservation.sendMail(email)).isInstanceOf(IllegalStateException.class);
        } else {
            spend.complete(true);
        }
        final var send = await(submission, "grant transfer");
        final var result = await(observed, "result observer");
        if (result.isSuccessful()) {
            return "sent";
        }
        final var failure = result.getFailure().orElseThrow();
        assertThat(failure).isInstanceOf(MailSendRejectedException.class);
        assertThat(await(send.getOutcome(), "rejected transfer")).isSameAs(result);
        final Throwable caller = await(send.getCompletion().handle((v, cause) -> cause), "caller failure");
        assertThat(caller).isSameAs(failure);
        assertThat(result.getSubmissionReceipt()).isEmpty();
        assertThat(result.getAdmissionRejectionReason()).isEqualTo(((MailSendRejectedException) failure).getReason());
        return result.getAdmissionRejectionReason().name();
    }

    private String room() {
        try {
            final var probe = request().reserveIfAvailable();
            probe.ifPresent(SendReservation::close);
            return probe.isPresent() ? "free" : "busy";
        } catch (MailSendRejectedException closed) {
            return closed.getReason().name();
        }
    }
}
