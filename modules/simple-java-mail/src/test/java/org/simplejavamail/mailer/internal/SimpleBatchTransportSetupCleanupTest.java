package org.simplejavamail.mailer.internal;

import jakarta.mail.Address;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Provider;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.MailException;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.email.Email;
import org.simplejavamail.api.internal.batchsupport.PoolConnectionObserver;
import org.simplejavamail.api.internal.batchsupport.SelectedPoolTransport;
import org.simplejavamail.api.mailer.MailFailureKind;
import org.simplejavamail.api.mailer.MailSendHandlers;
import org.simplejavamail.api.mailer.MailSendOutcome;
import org.simplejavamail.api.mailer.MailSend;
import org.simplejavamail.api.mailer.MailSendCancelledException;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerFromSessionBuilder;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.api.mailer.config.FailoverPolicy;
import org.simplejavamail.api.mailer.spi.MailTransportLifecycleAdapter;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.util.concurrent.MailSendControl;
import org.simplejavamail.mailer.internal.util.AcquiredMailTransport;
import testutil.ConfigLoaderTestHelper;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.ServiceConfigurationError;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

@Timeout(30)
public class SimpleBatchTransportSetupCleanupTest {
    private static final String STATE = SimpleBatchTransportSetupCleanupTest.class.getName() + ".state";
    private static final String LIFECYCLE_SERVICE = "META-INF/services/" + MailTransportLifecycleAdapter.class.getName();
    private static final RuntimeException CONSTRUCTOR_FAILURE = new IllegalStateException("adapter constructor unavailable");

    @TempDir Path temporary;

    @ParameterizedTest
    @EnumSource(SetupFailure.class)
    void closesAcquiredTransportWhenLifecycleSetupFails(final SetupFailure setup) throws Exception {
        final State state = new State();
        state.setupFailure = setup == SetupFailure.ACTION_ERROR ? new AssertionError("abort setup unavailable")
                : new IllegalStateException("abort setup unavailable");
        final Class<? extends MailTransportLifecycleAdapter> adapter = setup == SetupFailure.CONSTRUCTOR
                ? ConstructorFailureAdapter.class : AbortAdapter.class;

        final Throwable failure;
        try (ServiceScope ignored = new ServiceScope(adapter);
             Mailer mailer = mailer(state)) {
            failure = catchThrowable(() -> mailer.sync().sendMailsInSimpleBatch(List.of(email())));
        }

        if (setup == SetupFailure.CONSTRUCTOR) {
            assertThat(failure).isInstanceOf(ServiceConfigurationError.class).hasCause(CONSTRUCTOR_FAILURE);
        } else {
            assertThat(failure).isSameAs(state.setupFailure);
        }
        assertSetupClosedWithoutSending(state);
    }

    @ParameterizedTest
    @EnumSource(CloseFailure.class)
    void retainsSetupFailureWhenClosingAlsoFails(final CloseFailure cleanup) throws Exception {
        final State state = new State();
        state.setupFailure = new IllegalStateException("abort setup unavailable");
        switch (cleanup) {
            case CHECKED: state.closeFailure = new MessagingException("close unavailable"); break;
            case RUNTIME: state.closeFailure = new IllegalStateException("close unavailable"); break;
            case ERROR: state.closeFailure = new AssertionError("close unavailable"); break;
            case SAME: state.closeFailure = state.setupFailure; break;
            default: throw new AssertionError(cleanup);
        }

        final Throwable failure;
        try (ServiceScope ignored = new ServiceScope(AbortAdapter.class);
             Mailer mailer = mailer(state)) {
            failure = catchThrowable(() -> mailer.sync().sendMailsInSimpleBatch(List.of(email())));
        }

        assertThat(failure).isSameAs(state.setupFailure);
        if (cleanup == CloseFailure.SAME) {
            assertThat(failure.getSuppressed()).isEmpty();
        } else {
            assertThat(failure.getSuppressed()).containsExactly(state.closeFailure);
        }
        assertSetupClosedWithoutSending(state);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulBatchStillClosesItsDedicatedTransport(final boolean async) throws Exception {
        final State state = new State();
        try (ServiceScope ignored = new ServiceScope(AbortAdapter.class);
             Mailer mailer = mailer(state)) {
            if (async) {
                mailer.async().sendMailsInSimpleBatch(List.of(email())).getCompletion().get(10, SECONDS);
            } else {
                mailer.sync().sendMailsInSimpleBatch(List.of(email()));
            }
        }
        assertThat(state.acquired.get()).isEqualTo(1);
        assertThat(state.connected.get()).isEqualTo(1);
        assertThat(state.sent.get()).isEqualTo(1);
        assertThat(state.closed.get()).isEqualTo(1);
        assertThat(state.aborted.get()).isZero();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aBatchKeepsOneAbortForTheRetainedConnection(final boolean pooled) throws Exception {
        final State state = new State();
        final CountDownLatch submitted = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        state.duringSend = () -> {
            if (state.sent.get() == 2) {
                submitted.countDown();
                ReplayBarrier.await(finish, "let the interrupted submission finish");
            }
        };
        try (var services = new ServiceScope(AbortAdapter.class);
             var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            try (var fallback = mailer(new State());
                 var sender = builder(state).withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
                final var send = sender.async().sendMailsInSimpleBatch(List.of(email(), email(), email()));
                try {
                    ReplayBarrier.await(submitted, "second email on the same connection");
                    send.requestCancellation();
                    assertThat(state.aborted).as("abort invocations during one stop").hasValue(1);
                } finally {
                    finish.countDown();
                }
                assertThat(send.getCompletion().handle((v, failure) -> failure).get(8, SECONDS))
                        .isInstanceOf(MailSendCancelledException.class);
            }
        }
        assertThat(state.sent).hasValue(2);
        assertThat(state.connected).hasValue(1);
        assertThat(state.closed).hasValue(1);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPinnedCallbackBindsEachEmailAfterOpeningEnds(final boolean pooled) throws Exception {
        final State state = new State();
        try (var services = new ServiceScope(AbortAdapter.class);
             var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::batchModuleAvailable).thenReturn(pooled);
            try (var fallback = mailer(new State());
                 var sender = builder(state).withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
                sender.withOpenConnection(open -> {
                    final int opening = state.abortActions.get();
                    open.sendMail(email());
                    // A pooled send binds the email to the existing lease capability. Direct sends discover their own.
                    assertThat(state.abortActions).hasValue(pooled ? opening : opening + 1);
                    open.sendMail(email());
                    assertThat(state.abortActions).hasValue(pooled ? opening : opening + 2);
                });
            }
        }
        assertThat(state.aborted).hasValue(0);
        assertThat(state.sent).hasValue(2);
    }

    @Test
    void disposalDuringPickupStillReportsCancellationAndMakesRoomForAnotherSend() throws Exception {
        final State state = new State();
        try (var services = new ServiceScope(AbortAdapter.class);
             var sender = (MailerImpl) mailer(state);
             var control = new MailSendControl(null, mock(ScheduledExecutorService.class))) {
            final var selection = sender.poolModule().selectTransport(sender.getOperationalConfig().getClusterKey(),
                    sender.getSession(), true, control);
            final var paused = mock(SelectedPoolTransport.class);
            when(paused.startBorrowing(any())).thenAnswer(call -> selection.startBorrowing(call.getArgument(0)));
            when(paused.acquireTransport(any(), any(), any())).thenAnswer(call -> {
                final var lease = selection.acquireTransport(control, call.getArgument(1), call.getArgument(2));
                control.requestCancellation();
                ReplayBarrier.await(state.closeEntered, "pool disposal overtook pickup");
                return lease;
            });
            final Throwable failure = catchThrowable(() -> AcquiredMailTransport.acquire(sender.getSession(), paused, control,
                    PoolConnectionObserver.NONE, MailSendDiagnosticsRecorder.unobserved()));
            assertThat(failure).isInstanceOf(MailSendCancelledException.class);
            assertThat(state.aborted).hasValue(1);
            assertThat(state.closed).hasValue(1);
            assertThat(state.sent).hasValue(0);
            sender.sync().sendMail(email());
            assertThat(state.connected).hasValue(2);
            assertThat(state.sent).hasValue(1);
        }
        assertThat(state.closed).hasValue(2);
    }

    @Test
    void anAbortOnTheCancellationThreadProtectsThePoolOnlyUntilItReturns() throws Exception {
        final State state = new State();
        final CountDownLatch submitted = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        final AtomicReference<Throwable> refusal = new AtomicReference<>();
        final AtomicReference<Thread> caller = new AtomicReference<>();
        try (var services = new ServiceScope(AbortAdapter.class);
             var other = mailer(new State());
             var sender = mailer(state)) {
            state.duringSend = () -> {
                submitted.countDown();
                ReplayBarrier.await(finish, "let the aborted send leave the provider");
            };
            state.duringAbort = () -> {
                caller.set(Thread.currentThread());
                refusal.set(catchThrowable(other::close));
            };
            final var send = sender.async().sendMail(email());
            try {
                ReplayBarrier.await(submitted, "provider submission");
                send.requestCancellation();
                assertThat(caller.get()).isSameAs(Thread.currentThread());
                assertThat(refusal.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("closeAsync()");
                assertThat(other.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
                other.close();
            } finally {
                finish.countDown();
            }
            // This provider returns normally after abort. Its acceptance still wins the race.
            final var receipt = send.getCompletion().get(8, SECONDS);
            assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
            assertThat(send.getOutcome().get(8, SECONDS).getSubmissionReceipt()).containsSame(receipt);
        }
        assertThat(state.aborted).hasValue(1);
        assertThat(state.closed).hasValue(1);
    }

    @Test
    void failedSharedDisposalCannotRevokeAnAcceptedEmail() throws Exception {
        final State state = new State();
        final MessagingException disposal = new MessagingException("cleanup failed");
        final AtomicReference<MailSendOutcome> observed = new AtomicReference<>();
        try (var services = new ServiceScope(AbortAdapter.class);
             var fallback = mailer(new State());
             var sender = builder(state).withMailSendTimeout(java.time.Duration.ofSeconds(2))
                     .withSendHandlers(MailSendHandlers.builder().withResultObserver(observed::set).build())
                     .withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
            state.duringSend = () -> {
                state.closeFailure = disposal;
                ReplayBarrier.await(state.releaseClose, "deadline aborted the connection after submission");
            };
            final Throwable cleanup = catchThrowable(() -> sender.withOpenConnection(open -> {
                final var receipt = open.sendMail(email());
                assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
                assertThat(observed.get().getSubmissionReceipt()).containsSame(receipt);
            }));
            state.closeFailure = null;
            assertThat(cleanup).isInstanceOf(MailException.class).hasRootCause(disposal);
            assertThat(((MailException) cleanup).getKind()).isEqualTo(MailFailureKind.CLEANUP);
            assertThat(((MailException) cleanup).getSubmissionReceipt()).isEmpty();
            assertThat(observed.get().getFailure()).isEmpty();
            assertThat(state.sent).hasValue(1);
            assertThat(state.aborted).hasValue(1);
            // Provider discovery also closes disconnected transports. Only count the one that submitted.
            assertThat(state.submittedConnectionCloses).hasValue(1);
        }
    }

    @Test
    void aPinnedPooledSendProtectsItsOwnAbortAfterTheOpeningControlRetires() throws Exception {
        final State state = new State();
        final AtomicReference<Throwable> refusal = new AtomicReference<>();
        try (var services = new ServiceScope(AbortAdapter.class);
             var other = mailer(new State());
             var fallback = mailer(new State());
             var sender = builder(state).withMailSendTimeout(java.time.Duration.ofSeconds(2))
                     .withFailoverMailer(fallback, FailoverPolicy.builder().build()).buildMailer()) {
            state.duringAbort = () -> refusal.set(catchThrowable(other::close));
            state.duringSend = () -> ReplayBarrier.await(state.releaseClose, "pinned email's deadline requested abort");
            sender.withOpenConnection(open -> {
                final var receipt = open.sendMail(email());
                assertThat(receipt.isFullyAcceptedForSubmission()).isTrue();
                assertThat(refusal.get()).isInstanceOf(IllegalStateException.class).hasMessageContaining("closeAsync()");
                assertThat(other.getAsyncQueueSnapshot().orElseThrow().isShutdown()).isFalse();
                assertThat(catchThrowable(() -> open.sendMail(email()))).isInstanceOf(MailerException.class)
                        .hasMessageContaining("aborted").hasMessageContaining("withOpenConnection");
            });
            assertThat(state.sent).hasValue(1);
            assertThat(state.connected).hasValue(1);
            state.duringSend = () -> { };
            sender.sync().sendMail(email());
            assertThat(state.connected).hasValue(2);
        }
        assertThat(state.aborted).hasValue(1);
        assertThat(state.sent).hasValue(2);
    }

    @Test
    void keepsAbortRegisteredWhileTransportCloseIsRunning() throws Exception {
        final State state = new State();
        state.blockClose = true;
        try (ServiceScope ignored = new ServiceScope(AbortAdapter.class);
             Mailer mailer = mailer(state)) {
            final MailSend<Void> batch = mailer.async().sendMailsInSimpleBatch(List.of(email()));
            try {
                assertThat(state.closeEntered.await(10, SECONDS)).isTrue();
                batch.requestCancellation();
                assertThat(state.aborted.get()).isEqualTo(1);
                final Throwable completion = batch.getCompletion().handle((value, failure) -> failure).get(10, SECONDS);
                if (completion != null) assertThat(completion).isInstanceOf(MailSendCancelledException.class);
            } finally {
                state.releaseClose.countDown();
            }
        }
        assertThat(state.connected.get()).isEqualTo(1);
        assertThat(state.sent.get()).isEqualTo(1);
        assertThat(state.closed.get()).isEqualTo(1);
    }

    private static void assertSetupClosedWithoutSending(final State state) {
        assertThat(state.acquired.get()).isEqualTo(1);
        assertThat(state.closed.get()).isEqualTo(1);
        assertThat(state.connected.get()).isZero();
        assertThat(state.sent.get()).isZero();
        assertThat(state.aborted.get()).isZero();
    }

    private static Mailer mailer(final State state) throws Exception {
        return builder(state).buildMailer();
    }

    private static MailerFromSessionBuilder<?> builder(final State state) throws Exception {
        final Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "cleanup");
        properties.setProperty("mail.host", "localhost");
        properties.put(STATE, state);
        final Session session = Session.getInstance(properties);
        session.setProvider(new Provider(Provider.Type.TRANSPORT, "cleanup", ProbeTransport.class.getName(), "test", null));
        return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).mailerBuilder(session)
                .withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build());
    }

    private static Email email() {
        return SimpleJavaMail.withConfig(ConfigLoaderTestHelper.emptyConfig()).emailBuilder().startingBlank()
                .from("sender@example.org").to("recipient@example.org").withSubject("batch cleanup").withPlainText("body").buildEmail();
    }

    private final class ServiceScope implements AutoCloseable {
        private final ClassLoader previous = Thread.currentThread().getContextClassLoader();
        private final URLClassLoader loader;

        private ServiceScope(final Class<? extends MailTransportLifecycleAdapter> adapter) throws IOException {
            final Path service = temporary.resolve(LIFECYCLE_SERVICE);
            Files.createDirectories(service.getParent());
            Files.writeString(service, adapter.getName());
            final URL serviceUrl = service.toUri().toURL();
            loader = new URLClassLoader(new URL[0], previous) {
                @Override public Enumeration<URL> getResources(final String name) throws IOException {
                    return name.equals(LIFECYCLE_SERVICE) ? Collections.enumeration(List.of(serviceUrl)) : super.getResources(name);
                }
            };
            Thread.currentThread().setContextClassLoader(loader);
        }

        @Override public void close() throws IOException {
            Thread.currentThread().setContextClassLoader(previous);
            loader.close();
        }
    }

    public static class AbortAdapter implements MailTransportLifecycleAdapter {
        @Override public boolean supportsProvider(final Provider provider) { return false; }
        @Override public void configureOwnedSession(final Session session, final String protocol) { throw new AssertionError("supplied Session"); }
        @Override public Optional<Runnable> createAbortAction(final Transport transport) {
            if (!(transport instanceof ProbeTransport)) return Optional.empty();
            final State state = ((ProbeTransport) transport).state;
            rethrow(state.setupFailure);
            state.abortActions.incrementAndGet();
            return Optional.of(() -> {
                state.aborted.incrementAndGet();
                state.duringAbort.run();
                state.releaseClose.countDown();
            });
        }
    }

    public static final class ConstructorFailureAdapter extends AbortAdapter {
        public ConstructorFailureAdapter() { throw CONSTRUCTOR_FAILURE; }
    }

    public static final class ProbeTransport extends Transport {
        private final State state;
        private volatile boolean submitted;
        public ProbeTransport(final Session session, final URLName urlName) {
            super(session, urlName);
            state = (State) session.getProperties().get(STATE);
            state.acquired.incrementAndGet();
        }

        @Override public void connect() {
            state.connected.incrementAndGet();
            setConnected(true);
        }

        @Override public void sendMessage(final Message message, final Address[] addresses) {
            submitted = true;
            state.sent.incrementAndGet();
            state.duringSend.run();
        }

        @Override public void close() throws MessagingException {
            if (submitted) {
                state.submittedConnectionCloses.incrementAndGet();
            }
            state.closed.incrementAndGet();
            state.closeEntered.countDown();
            if (state.blockClose) {
                try {
                    if (!state.releaseClose.await(10, SECONDS)) throw new MessagingException("abort did not release close");
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new MessagingException("close interrupted", failure);
                }
            }
            if (state.closeFailure instanceof MessagingException) throw (MessagingException) state.closeFailure;
            rethrow(state.closeFailure);
            setConnected(false);
        }
    }

    private static void rethrow(final Throwable failure) {
        if (failure instanceof RuntimeException) throw (RuntimeException) failure;
        if (failure instanceof Error) throw (Error) failure;
    }

    private enum SetupFailure { CONSTRUCTOR, ACTION_ERROR }
    private enum CloseFailure { CHECKED, RUNTIME, ERROR, SAME }

    private static final class State {
        private final AtomicInteger acquired = new AtomicInteger();
        private final AtomicInteger connected = new AtomicInteger();
        private final AtomicInteger sent = new AtomicInteger();
        private final AtomicInteger closed = new AtomicInteger();
        private final AtomicInteger submittedConnectionCloses = new AtomicInteger();
        private final AtomicInteger aborted = new AtomicInteger();
        private final AtomicInteger abortActions = new AtomicInteger();
        private Runnable duringSend = () -> { };
        private Runnable duringAbort = () -> { };
        private final CountDownLatch closeEntered = new CountDownLatch(1);
        private final CountDownLatch releaseClose = new CountDownLatch(1);
        private Throwable setupFailure;
        private Throwable closeFailure;
        private boolean blockClose;
    }
}
