package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ReplayBarrier.await;

/** Two observers on A. The second must leave a worker available even when it closes a different borrower. */
@Timeout(40)
class SharedCloseTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final CountDownLatch inside = new CountDownLatch(2);
    private final Caller first = new Caller();
    private final Caller second = new Caller();

    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(SharedCloseTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        final boolean same = scenario.variant.equals("same");
        require(cycle.equals("none") && List.of("same", "siblings", "draining").contains(scenario.variant),
                scenario.id + " unknown borrower arrangement");
        require(String.join(" ", scenario.inputs).equals(same
                ? "same first second run-b check" : "siblings first second run-b run-c check"), scenario.id + " unknown order");
        scenario.checkConfiguration(Map.of("workers", 2, "queue", 2, "targets", same ? 1 : 2),
                Map.of("Mode", scenario.variant, "Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        final var replay = scenario.replay();
        final var execution = AsyncExecutionConfig.builder().withThreadPoolSize(2).withQueueCapacity(2).build();
        final var handlers = MailSendHandlers.builder().withResultObserver(this::observe).build();
        try (var a = mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(execution)
                     .withSendHandlers(handlers).buildMailer();
             var b = borrower(a);
             var c = scenario.variant.equals("same") ? null : borrower(a)) {
            first.target = b;
            second.target = c == null ? b : c;
            try {
                final var left = a.async().sendMail(email("first"));
                final var right = a.async().sendMail(email("second"));
                await(inside, "both workers inside result observers");
                final var queued = b.async().sendMail(email("b"));
                final var sibling = c == null ? null : c.async().sendMail(email("c"));
                assertThat(a.getAsyncQueueSnapshot().orElseThrow().getQueuedCount()).isEqualTo(scenario.bound("targets"));
                if (scenario.variant.equals("draining")) {
                    assertThat(b.closeAsync()).isNotDone();
                    assertThat(second.target.closeAsync()).isNotDone();
                }

                first.enter.countDown();
                ReplayBarrier.awaitState(first::decidedOrWaiting,
                        "first observer in blocking close");
                replay.observe("first", first.result.getNow("waiting"));
                second.enter.countDown();
                ReplayBarrier.awaitState(second::decidedOrWaiting,
                        "second close decision");
                replay.observe("second", second.result.getNow("waiting"));
                assertThat(first.result).isNotDone();
                assertThat(queued.getCompletion()).isNotDone();
                assertThat(((MailerImpl) second.target).operations().isClosing()).isEqualTo(c == null || scenario.variant.equals("draining"));
                second.leave.countDown();
                assertThat(await(first.result, "first close completed after pickup")).isEqualTo("closed");
                first.leave.countDown();
                await(left.getCompletion(), "first worker returned");
                await(right.getCompletion(), "second worker returned");
                await(queued.getCompletion(), "B's send");
                if (sibling != null) {
                    await(sibling.getCompletion(), "C's send");
                }
                replay.observe("result", b.closeAsync().isDone() ? "finished" : "outstanding");
            } finally {
                second.release();
                first.release();
            }
        }
        replay.finish();
        System.out.println("SJM-REPLAY " + scenario.id);
    }

    private void observe(final MailSendOutcome result) {
        final Caller caller = "<first@example.org>".equals(result.getInitialMessageId()) ? first : second;
        inside.countDown();
        await(caller.enter, "observer may call close");
        caller.thread.set(Thread.currentThread());
        try {
            caller.target.close();
            caller.result.complete(caller.target.closeAsync().isDone() ? "closed" : "early");
        } catch (IllegalStateException refusal) {
            caller.result.complete(refusal.getMessage().contains("leave no worker") ? "refused" : refusal.getMessage());
        } catch (Exception failure) {
            caller.result.completeExceptionally(failure);
        } finally {
            await(caller.leave, "observer may give back its worker");
        }
    }

    private Mailer borrower(final Mailer a) {
        return mail.mailerBuilder().withTransportModeLoggingOnly(true).withAsyncExecutionConfig(
                AsyncExecutionConfig.builder().withExecutorService(a.getOperationalConfig().getExecutorService()).build()).buildMailer();
    }

    private Email email(final String id) {
        return mail.emailBuilder().startingBlank().fixingMessageId("<" + id + "@example.org>")
                .from("sender@example.org").to("user@example.org").withPlainText(id).buildEmail();
    }

    private static final class Caller {
        private Mailer target;
        private final CountDownLatch enter = new CountDownLatch(1);
        private final CountDownLatch leave = new CountDownLatch(1);
        private final AtomicReference<Thread> thread = new AtomicReference<>();
        private final CompletableFuture<String> result = new CompletableFuture<>();

        private boolean decidedOrWaiting() {
            final Thread current = thread.get();
            return result.isDone() || current != null && ReplayBarrier.waitingInClose(current);
        }

        private void release() {
            enter.countDown();
            leave.countDown();
            final Thread current = thread.get();
            if (current != null && !result.isDone()) {
                current.interrupt();
            }
        }
    }
}
