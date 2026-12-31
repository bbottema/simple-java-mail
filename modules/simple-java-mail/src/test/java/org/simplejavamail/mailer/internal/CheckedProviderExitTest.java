package org.simplejavamail.mailer.internal;

import jakarta.mail.SendFailedException;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.CustomMailer;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendCleanupException;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSubmissionException;
import org.simplejavamail.api.mailer.MailSubmissionStatus;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/** A provider on the JVM can escape its checked exception declaration. The caller still owns one logical send. */
@Timeout(20)
class CheckedProviderExitTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final RetryProviderTransport.State state = new RetryProviderTransport.State();
    private final IOException problem = new IOException();
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final List<MailSendOutcome> observed = new ArrayList<>();
    private final AtomicInteger closes = new AtomicInteger();
    private final List<Integer> closesAtPublication = new ArrayList<>();

    @ParameterizedTest
    @CsvSource({"lookup,false", "lookup,true", "capture,true", "after451,true",
            "accepted,false", "accepted,true", "refused,false", "refused,true"})
    void theNextEmailCanUseTheWholeReplayBudget(final String stage, final boolean retry) throws Exception {
        final boolean resumed = stage.equals("after451");
        final boolean accepted = stage.equals("accepted");
        final boolean refused = stage.equals("refused");
        final boolean closing = accepted || refused;
        state.temporaryRefusals = resumed || refused ? 1 : 0;
        state.duringClose = () -> {
            closes.incrementAndGet();
            if (closing) { failProvider(); }
        };
        if (stage.equals("capture")) {
            state.duringCapture = this::failProvider;
        } else if (!closing) {
            state.duringAdapterSelection = () -> {
                if (state.invocations.get() == (resumed ? 1 : 0)) { failProvider(); }
            };
        }
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            final var builder = mail.mailerBuilder(RetryProviderTransport.session(state))
                    .withAsyncExecutionConfig(execution()).withSendHandlers(handlers());
            if (retry) {
                // Both bodies exceed half the limit before headers. Each fits on its own.
                builder.withMailSendRetryPolicy(MailSendRetryPolicy.builder()
                        .withMaximumMessageSize(1100).withMemoryLimit(1100)
                        .withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1)).build());
            }
            final var sender = builder.buildMailer();
            try {
                final var first = sender.async().sendMail(email("first", "invoice"));
                if (resumed) { runTurn(); }
                runTurn();
                assertThat(first.getCompletion()).isCompletedExceptionally();
                final Throwable failure = first.getCompletion().handle((v, error) -> error).join();
                final var outcome = first.getOutcome().get(3, SECONDS);
                assertThat(observed).singleElement().isSameAs(outcome);
                assertThat(outcome.getFailure()).containsSame(failure);
                assertThat(failure).isInstanceOf(MailException.class);
                assertThat(((MailException) failure).getSubmissionReceipt().orElse(null))
                        .isSameAs(outcome.getSubmissionReceipt().orElse(null));
                if (refused) {
                    assertThat(failure).isInstanceOf(MailSubmissionException.class).hasCauseInstanceOf(SendFailedException.class);
                    assertThat(failure.getSuppressed()).containsExactly(problem);
                } else {
                    assertThat(failure).hasCause(problem);
                    if (accepted) { assertThat(failure).isInstanceOf(MailSendCleanupException.class); }
                }
                if (accepted) {
                    assertThat(outcome.getSubmissionReceipt().orElseThrow().getStatus()).isEqualTo(MailSubmissionStatus.ACCEPTED);
                } else if (resumed || refused) {
                    assertThat(outcome.getSubmissionReceipt().orElseThrow().getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
                } else {
                    assertThat(outcome.getSubmissionReceipt()).isEmpty();
                }
                final int calls = resumed || closing ? 1 : 0;
                assertThat(state.invocations).hasValue(calls);
                if (retry) { assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(calls); }
                assertThat(closes).hasValue(resumed ? 2 : 1);
                assertThat(closesAtPublication).containsExactly(resumed ? 2 : 1);
                assertThat(tasks).isEmpty();

                state.temporaryRefusals = 0;
                state.duringClose = closes::incrementAndGet;
                state.duringCapture = null;
                state.duringAdapterSelection = null;
                final var second = sender.async().sendMail(email("second", "payment"));
                runTurn();
                final var result = second.getOutcome().get(3, SECONDS);
                assertThat(result.isSuccessfulAndFullyAccepted()).isTrue();
                assertThat(second.getCompletion().get(3, SECONDS).getEmailId()).isEqualTo("<second@example.test>");
                assertThat(observed).containsExactly(outcome, result);
                assertThat(state.invocations).hasValue(calls + 1);
                assertThat(closes).hasValue(resumed ? 3 : 2);
                assertThat(closesAtPublication).containsExactly(resumed ? 2 : 1, resumed ? 3 : 2);
                assertThat(tasks).isEmpty();
            } finally {
                sender.closeAsync();
            }
            checkDrain(sender);
        }
    }

    @ParameterizedTest
    @CsvSource({"batch,false", "pinned,false", "batch,true", "pinned,true"})
    void sharedDisposalCannotChangePublishedReceipts(final String scope, final boolean routed) throws Exception {
        state.temporaryRefusals = 0;
        state.duringClose = () -> {
            closes.incrementAndGet();
            failProvider();
        };
        final var other = new RetryProviderTransport.State();
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            try (var next = mail.mailerBuilder(RetryProviderTransport.session(other)).buildMailer()) {
                final var builder = mail.mailerBuilder(RetryProviderTransport.session(state)).withSendHandlers(handlers());
                if (routed) { builder.withFailoverMailer(next, FailoverPolicy.builder().build()); }
                final var sender = builder.buildMailer();
                try {
                    final var message = email("shared", "invoice");
                    final var failure = catchThrowable(() -> {
                        if (scope.equals("batch")) { sender.sync().sendMailsInSimpleBatch(List.of(message)); }
                        else { sender.withOpenConnection(open -> open.sendMail(message)); }
                    });
                    assertThat(failure).isInstanceOf(MailException.class).hasCause(problem);
                    assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.CLEANUP);
                    assertThat(((MailException) failure).getSubmissionReceipt()).isEmpty();
                    assertThat(observed).singleElement().satisfies(outcome -> assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue());
                    assertThat(state.invocations).hasValue(1);
                    assertThat(other.connections).hasValue(0);
                    assertThat(closesAtPublication).containsExactly(0);
                    assertThat(closes).hasValue(1);
                } finally {
                    sender.closeAsync();
                }
                checkDrain(sender);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void discoveryPreservesUncheckedFailuresAndErrors(final boolean error) throws Exception {
        final var programmingFailure = new IllegalStateException();
        final var fatal = new AssertionError();
        final Throwable unexpected = error ? fatal : programmingFailure;
        state.duringAdapterSelection = () -> {
            if (error) { throw fatal; }
            throw programmingFailure;
        };
        state.duringClose = closes::incrementAndGet;
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            final var sender = mail.mailerBuilder(RetryProviderTransport.session(state)).withSendHandlers(handlers())
                    .withAsyncExecutionConfig(execution()).buildMailer();
            try {
                final var send = sender.async().sendMail(email("unchecked", "invoice"));
                assertThat(catchThrowable(this::runTurn)).isSameAs(error ? unexpected : null);
                assertThat(send.getCompletion().handle((v, failure) -> failure).get(3, SECONDS)).isSameAs(unexpected);
                assertThat(observed).singleElement().isSameAs(send.getOutcome().get(3, SECONDS));
                assertThat(observed.get(0).getFailure()).containsSame(unexpected);
                assertThat(observed.get(0).getSubmissionReceipt()).isEmpty();
                assertThat(closesAtPublication).containsExactly(1);
                assertThat(state.invocations).hasValue(0);
            } finally {
                sender.closeAsync();
            }
            checkDrain(sender);
        }
    }

    @Test
    void anEnteredCustomMailerStillOwesAnOutcome() throws Exception {
        final var custom = mock(CustomMailer.class);
        doAnswer(call -> { throw problem; }).when(custom).sendMessage(any(), any(), any(), any());
        final var sender = mail.mailerBuilder().withCustomMailer(custom).withSendHandlers(handlers())
                .withAsyncExecutionConfig(execution()).buildMailer();
        try {
            final var send = sender.async().sendMail(email("custom", "invoice"));
            runTurn();
            final var outcome = send.getOutcome().get(3, SECONDS);
            assertThat(observed).singleElement().isSameAs(outcome);
            final var failure = outcome.getFailure().orElseThrow();
            assertThat(failure).isInstanceOf(MailException.class).hasCause(problem);
            assertThat(((MailException) failure).getKind()).isEqualTo(MailFailureKind.SUBMISSION);
            assertThat(outcome.getSubmissionReceipt()).isEmpty();
            assertThat(send.getCompletion().handle((v, error) -> error).get(3, SECONDS)).isSameAs(failure);
        } finally {
            sender.closeAsync();
        }
        checkDrain(sender);
    }

    private AsyncExecutionConfig execution() {
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any());
        return AsyncExecutionConfig.builder().withExecutorService(executor).build();
    }

    private MailSendHandlers handlers() {
        return MailSendHandlers.builder().withResultObserver(outcome -> {
            closesAtPublication.add(closes.get());
            observed.add(outcome);
        }).build();
    }

    private Email email(final String id, final String body) {
        return mail.emailBuilder().startingBlank().fixingMessageId("<" + id + "@example.test>").from("a@example.test")
                .to(id + "@example.test").withPlainText(body.repeat(90)).buildEmail();
    }

    private void runTurn() throws Exception {
        final var task = tasks.poll(5, SECONDS);
        assertThat(task).as("The borrowed executor must receive this turn").isNotNull();
        task.run();
    }

    private static void checkDrain(final Mailer sender) throws Exception {
        assertThat(((MailerImpl) sender).operations().shutdown()).isDone();
        sender.closeAsync().get(3, SECONDS);
    }

    @SneakyThrows
    private void failProvider() {
        throw problem;
    }
}
