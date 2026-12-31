package org.simplejavamail.batch;

import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.URLName;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.mailer.MailFailureKind;
import testutil.execution.PickupExecutor;

import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Timeout(25)
class BatchPickupContractTest {
    static Stream<Arguments> handoffs() {
        return Stream.of(false, true).flatMap(sticky ->
                PickupExecutor.schedules().map(executor -> Arguments.of(sticky, executor)));
    }

    @ParameterizedTest(name = "sticky={0} {1}")
    @MethodSource("handoffs")
    void theExecutingCallbackOwnsTheLeaseUntilItReturns(final boolean sticky, final PickupExecutor executor) throws Exception {
        final Session session = session();
        final var pool = BatchTransportExecutor.<String>builder().withCorePoolSize(0).withMaxPoolSize(1)
                .withExecutorService(executor).build();
        try {
            pool.registerSession("cluster", session);
            final BatchTransportOperation<Session, RuntimeException> callback = (selected, transport) -> {
                executor.effect();
                return selected;
            };
            final var result = submit(sticky, executor, pool, session, callback);
            executor.checkAtReturn();
            if (result != null && !executor.pickedUp()) {
                assertThat(result).isCompletedExceptionally();
                final Throwable failure = catchThrowable(result::join).getCause();
                assertThat(failure).isInstanceOf(BatchTransportException.class).hasCause(executor.problem());
                assertThat(((BatchTransportException) failure).getKind()).isEqualTo(MailFailureKind.CAPACITY);
            }
            if (executor.inProgress()) {
                if (result != null) {
                    assertThat(result).isNotDone();
                }
                assertThat(pool.shutdown()).isNotDone();
            }
            executor.drainCopies();
            if (result != null && executor.pickedUp()) {
                assertThat(result.get(8, SECONDS)).isSameAs(session);
            }
            pool.shutdown().get(8, SECONDS);
            assertThat(executor.isShutdown()).isFalse();
        } finally {
            executor.close();
            pool.shutdownNow().get(8, SECONDS);
        }
    }

    private static CompletableFuture<Session> submit(final boolean sticky, final PickupExecutor executor,
            final BatchTransportExecutor<String> pool, final Session session,
            final BatchTransportOperation<Session, RuntimeException> callback) {
        try {
            final var result = sticky ? pool.submit("cluster", session, callback) : pool.submit("cluster", callback);
            assertThat(executor.problem()).isNotInstanceOf(Error.class);
            return result;
        } catch (Error error) {
            assertThat(error).isSameAs(executor.problem());
            return null;
        }
    }

    private static Session session() throws Exception {
        final var session = mock(Session.class);
        final var preflight = mock(Transport.class);
        final var transport = mock(Transport.class);
        final var address = new URLName("smtp", "localhost", 25, null, null, null);
        when(session.getProperties()).thenReturn(new Properties());
        when(preflight.getURLName()).thenReturn(address);
        when(transport.getURLName()).thenReturn(address);
        when(transport.isConnected()).thenReturn(true);
        when(session.getTransport()).thenReturn(preflight, transport);
        return session;
    }
}
