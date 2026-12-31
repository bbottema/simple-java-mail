package org.simplejavamail.mailer.internal;

import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import lombok.SneakyThrows;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailRetryDisposition;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.config.AsyncExecutionConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.config.MailSendRetryPolicy;
import org.simplejavamail.api.mailer.config.OAuth2AccessTokenProvider;
import org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter;
import org.simplejavamail.api.mailer.spi.MailTransportProgress;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.MailProviderDiscovery;
import testutil.ConfigLoaderTestHelper;
import testutil.retry.RetryProviderTransport;

import java.io.IOException;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.api.mailer.config.TransportStrategy.OAUTH2_TOKEN_PROVIDER_PROPERTY;

/** A checked exit from a lifecycle hook supplies no new SMTP evidence. Progress alone cannot veto a connection. */
@Timeout(20)
class CheckedLifecycleAdapterTest {
    private final SimpleJavaMail mail = SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig());
    private final RetryProviderTransport.State state = new RetryProviderTransport.State();
    private final LinkedBlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
    private final List<MailSendOutcome> observed = new ArrayList<>();
    private final List<Integer> closesAtPublication = new ArrayList<>();
    private final IOException cleanup = new IOException();
    private int closes, injected;

    static Stream<Arguments> hooks() {
        return Stream.of("abort", "attach", "detach", "token").flatMap(hook -> Stream.of(false, true).flatMap(retry ->
                Stream.of(new ConnectException(), new MessagingException("adapter", new ConnectException()), new Throwable())
                        .map(problem -> Arguments.of(hook, retry, problem))));
    }

    @ParameterizedTest
    @MethodSource("hooks")
    void theProviderExitSettlesOnlyItsOwnSend(final String hook, final boolean retry, final Throwable problem) throws Exception {
        final boolean optional = hook.equals("attach") || hook.equals("detach");
        final boolean alsoFailClose = !optional && problem.getClass() == Throwable.class;
        state.temporaryRefusals = retry ? 1 : 0;
        final Runnable fault = () -> {
            if (state.invocations.get() == state.temporaryRefusals && injected == 0) {
                injected++;
                fail(problem);
            }
        };
        state.duringClose = () -> {
            closes++;
            if (alsoFailClose && closes == (retry ? 2 : 1)) { fail(cleanup); }
        };
        final Session session = RetryProviderTransport.session(state);
        if (hook.equals("token")) {
            session.getProperties().put("mail.retry-test.auth.mechanisms", "XOAUTH2");
            session.getProperties().put(OAUTH2_TOKEN_PROVIDER_PROPERTY, (OAuth2AccessTokenProvider) () -> {
                fault.run();
                return "fixture";
            });
        }
        final var executor = mock(ExecutorService.class);
        doAnswer(call -> tasks.add(call.getArgument(0))).when(executor).execute(any());
        final var fallback = new RetryProviderTransport.State();
        fallback.temporaryRefusals = 0;
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS);
             var providers = mockStatic(MailProviderDiscovery.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            providers.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class))
                    .thenReturn(List.of(adapter(hook, fault)));
            try (var next = mail.mailerBuilder(RetryProviderTransport.session(fallback)).buildMailer()) {
                final var builder = mail.mailerBuilder(session).withFailoverMailer(next, FailoverPolicy.builder().build())
                        .withAsyncExecutionConfig(AsyncExecutionConfig.builder().withExecutorService(executor).build())
                        .withSendHandlers(MailSendHandlers.builder().withProgressObserver(progress -> { }).withResultObserver(outcome -> {
                            observed.add(outcome);
                            closesAtPublication.add(closes);
                        }).build());
                if (retry) {
                    builder.withMailSendRetryPolicy(MailSendRetryPolicy.builder().withMaximumAttempts(3).withRetryDelay(Duration.ofNanos(1))
                            .withMaximumMessageSize(1100).withMemoryLimit(1100).build());
                }
                final var sender = builder.buildMailer();
                try {
                    final var send = sender.async().sendMail(message("invoice"));
                    final var completion = send.getCompletion();
                    final var result = send.getOutcome();
                    if (retry) {
                        runTurn();
                        assertThat(result).isNotDone();
                        assertThat(completion).isNotDone();
                        assertThat(observed).isEmpty();
                        assertThat(closes).isOne();
                    }
                    runTurn();
                    assertThat(injected).isOne();
                    assertThat(closesAtPublication).containsExactly(retry ? 2 : 1);
                    final var outcome = result.get(3, SECONDS);
                    assertThat(observed).singleElement().isSameAs(outcome);
                    assertThat(outcome.getAdmissionRejectionReason()).isNull();
                    if (optional) {
                        assertThat(outcome.isSuccessfulAndFullyAccepted()).isTrue();
                        assertThat(completion.get(3, SECONDS)).isSameAs(outcome.getSubmissionReceipt().orElseThrow());
                    } else {
                        final var failure = outcome.getFailure().orElseThrow();
                        assertThat(completion.handle((v, error) -> error).get(3, SECONDS)).isSameAs(failure);
                        assertThat(failure).isInstanceOf(MailException.class).hasCause(problem);
                        final var operational = (MailException) failure;
                        assertThat(operational.getKind()).isEqualTo(hook.equals("token") ? MailFailureKind.CONFIGURATION : MailFailureKind.CONNECTION);
                        if (alsoFailClose) { assertThat(failure.getSuppressed()).containsExactly(cleanup); }
                        else { assertThat(failure.getSuppressed()).isEmpty(); }
                        if (retry) {
                            final var receipt = outcome.getSubmissionReceipt().orElseThrow();
                            assertThat(operational.getSubmissionReceipt()).containsSame(receipt);
                            assertThat(receipt.getSmtpResponse().orElseThrow().getReturnCode()).isEqualTo(451);
                            assertThat(receipt.getRetryDisposition()).isEqualTo(MailRetryDisposition.SAFE_TO_RETRY_ALL);
                        } else {
                            assertThat(operational.getSubmissionReceipt()).isEmpty();
                            assertThat(outcome.getSubmissionReceipt()).isEmpty();
                        }
                    }
                    final int submissions = (retry ? 1 : 0) + (optional ? 1 : 0);
                    assertThat(state.invocations).hasValue(submissions);
                    if (retry) { assertThat(outcome.getDiagnostics().orElseThrow().getSubmissionHistory()).hasSize(submissions); }

                    // A distinct second body requires more than half of the same replay budget.
                    state.temporaryRefusals = 0;
                    final var another = sender.async().sendMail(message("payment"));
                    runTurn();
                    assertThat(another.getOutcome().get(3, SECONDS).isSuccessfulAndFullyAccepted()).isTrue();
                    assertThat(state.invocations).hasValue(submissions + 1);
                    assertThat(fallback.connections).hasValue(0);
                    assertThat(closesAtPublication).containsExactly(retry ? 2 : 1, retry ? 3 : 2);
                    assertThat(tasks).isEmpty();
                } finally {
                    sender.closeAsync();
                }
                sender.closeAsync().get(3, SECONDS);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"batch,false,false", "opening,false,false", "email,false,false",
            "batch,true,false", "opening,true,false", "email,true,false", "email,true,true"})
    void sharedSetupRetainsItsPrimaryAndDisposalFailures(final String scope, final boolean routed, final boolean declared) throws Exception {
        final Throwable disposal = declared ? new MessagingException("close") : cleanup;
        final var setup = new MessagingException("adapter", new ConnectException());
        state.temporaryRefusals = 0;
        state.duringClose = () -> { closes++; fail(disposal); };
        final Runnable fault = () -> {
            if (++injected == (scope.equals("email") ? 2 : 1)) { fail(setup); }
        };
        final var fallback = new RetryProviderTransport.State();
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS);
             var providers = mockStatic(MailProviderDiscovery.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            providers.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class))
                    .thenReturn(List.of(adapter("abort", fault)));
            try (var next = mail.mailerBuilder(RetryProviderTransport.session(fallback)).buildMailer()) {
                final var builder = mail.mailerBuilder(RetryProviderTransport.session(state))
                        .withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::add).build());
                if (routed) { builder.withFailoverMailer(next, FailoverPolicy.builder().build()); }
                final var sender = builder.buildMailer();
                try {
                    final var email = message("invoice");
                    final var failure = catchThrowable(() -> {
                        if (scope.equals("batch")) { sender.sync().sendMailsInSimpleBatch(List.of(email)); }
                        else { sender.withOpenConnection(open -> open.sendMail(email)); }
                    });
                    assertThat(closes).isOne();
                    assertThat(failure).isInstanceOf(MailException.class).hasCause(setup);
                    if (routed && scope.equals("email")) {
                        // The retained route owns this later close, so its cleanup error is secondary to the email failure.
                        assertThat(failure.getSuppressed()).singleElement().satisfies(secondary -> {
                            assertThat(secondary).isInstanceOf(MailException.class).hasCause(disposal);
                            assertThat(((MailException) secondary).getKind()).isEqualTo(MailFailureKind.CLEANUP);
                        });
                    } else {
                        assertThat(failure.getSuppressed()).containsExactly(disposal);
                    }
                    assertThat(state.invocations).hasValue(0);
                    assertThat(fallback.connections).hasValue(0);
                    if (scope.equals("email")) {
                        assertThat(observed).singleElement().satisfies(outcome -> {
                            assertThat(outcome.getFailure()).containsSame(failure);
                            assertThat(outcome.getSubmissionReceipt()).isEmpty();
                        });
                    } else {
                        assertThat(observed).isEmpty();
                        assertThat(state.connections).hasValue(0);
                    }
                } finally {
                    sender.closeAsync();
                }
                sender.closeAsync().get(3, SECONDS);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"attach", "detach"})
    void reportingCannotPreventFailoverAfterAGenuineConnectFailure(final String hook) throws Exception {
        state.temporaryRefusals = 0;
        state.laterConnectionFailure = new MessagingException("connection failed", new ConnectException());
        final var fallback = new RetryProviderTransport.State();
        fallback.temporaryRefusals = 0;
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS);
             var providers = mockStatic(MailProviderDiscovery.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            providers.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class))
                    .thenReturn(List.of(adapter(hook, () -> { injected++; fail(new IOException()); })));
            try (var next = mail.mailerBuilder(RetryProviderTransport.session(fallback)).buildMailer()) {
                final var sender = mail.mailerBuilder(RetryProviderTransport.session(state))
                        .withFailoverMailer(next, FailoverPolicy.builder().build())
                        .withSendHandlers(MailSendHandlers.builder().withProgressObserver(progress -> { }).build()).buildMailer();
                try {
                    sender.sync().sendMail(message("invoice"));
                    sender.sync().sendMail(message("payment"));
                    assertThat(injected).isEqualTo(3);
                    assertThat(state.connections).hasValue(2);
                    assertThat(state.invocations).hasValue(1);
                    assertThat(fallback.invocations).hasValue(1);
                } finally {
                    sender.closeAsync();
                }
                sender.closeAsync().get(3, SECONDS);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"abort", "attach", "detach", "token"})
    void aProviderErrorStillPropagatesAfterCleanup(final String hook) throws Exception {
        final var error = new AssertionError();
        state.duringClose = () -> closes++;
        final var session = RetryProviderTransport.session(state);
        if (hook.equals("token")) {
            session.getProperties().put("mail.retry-test.auth.mechanisms", "XOAUTH2");
            session.getProperties().put(OAUTH2_TOKEN_PROVIDER_PROPERTY, (OAuth2AccessTokenProvider) () -> { throw error; });
        }
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS);
             var providers = mockStatic(MailProviderDiscovery.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(false);
            providers.when(() -> MailProviderDiscovery.newProviders(MailTransportLifecycleAdapter.class))
                    .thenReturn(List.of(adapter(hook, () -> { throw error; })));
            final var sender = mail.mailerBuilder(session).withSendHandlers(MailSendHandlers.builder()
                    .withProgressObserver(progress -> { }).withResultObserver(observed::add).build()).buildMailer();
            try {
                assertThat(catchThrowable(() -> sender.sync().sendMail(message("invoice")))).isSameAs(error);
                assertThat(closes).isOne();
                assertThat(state.invocations).hasValue(0);
                assertThat(observed).singleElement().satisfies(outcome -> assertThat(outcome.getFailure()).containsSame(error));
            } finally {
                sender.closeAsync();
            }
            sender.closeAsync().get(3, SECONDS);
        }
    }

    private Email message(final String body) {
        return mail.emailBuilder().startingBlank().from("sender@example.test").to("reader@example.test")
                .withPlainText(body.repeat(90)).buildEmail();
    }

    private void runTurn() throws Exception {
        final var task = tasks.poll(3, SECONDS);
        assertThat(task).as("The executor receives the expected turn").isNotNull();
        task.run();
    }

    private MailTransportLifecycleAdapter adapter(final String hook, final Runnable fault) {
        return new MailTransportLifecycleAdapter() {
            @Override public boolean supportsProvider(final Provider provider) { return false; }
            @Override public void configureOwnedSession(final Session session, final String protocol) { throw new AssertionError(); }
            @Override public Optional<Runnable> createAbortAction(final Transport transport) {
                if (hook.equals("abort")) { fault.run(); }
                return Optional.empty();
            }
            @Override public ConnectionProgressRegistration observeConnectionSetup(final Transport transport, final MailTransportProgress progress) {
                if (hook.equals("attach")) { fault.run(); }
                return () -> { if (hook.equals("detach")) { fault.run(); } };
            }
        };
    }

    @SneakyThrows
    private static void fail(final Throwable failure) { throw failure; }
}
