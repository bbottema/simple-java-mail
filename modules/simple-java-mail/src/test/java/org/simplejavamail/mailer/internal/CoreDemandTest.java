package org.simplejavamail.mailer.internal;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.mail.Session;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.simplejavamail.api.SimpleJavaMail;
import org.simplejavamail.api.internal.batchsupport.PoolCallbackScope;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.api.mailer.MailerFromSessionBuilder;
import org.simplejavamail.api.mailer.config.ConnectionPoolConfig;
import org.simplejavamail.config.ConfigLoader;
import org.simplejavamail.internal.moduleloader.ModuleLoader;
import org.simplejavamail.internal.modules.BatchModule;

import java.io.IOException;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.simplejavamail.api.mailer.config.TransportStrategy.SMTP_TLS;
import static org.simplejavamail.mailer.internal.ExecutionScenario.require;
import static org.simplejavamail.mailer.internal.ServerPublicKeyPinConfigurationTest.CURRENT;
import static org.simplejavamail.mailer.internal.ServerPublicKeyPinConfigurationTest.LOCK;

/** Hold either real replenishment callback inside an application-owned Session while its Mailer closes. */
@Timeout(30)
class CoreDemandTest {
    static Stream<ExecutionScenario> scenarios() throws IOException {
        return ExecutionScenario.select(CoreDemandTest.class);
    }

    static void validate(final ExecutionScenario scenario, final String cycle, final JsonNode constants) {
        require(scenario.variant.equals("correct") && cycle.equals("none"), scenario.id + " invalid permission mode");
        String position = Map.of("core-demand-close", "first", "core-demand-final", "last").get(scenario.id);
        require(String.join(" ", scenario.inputs).equals(position + " close return reuse"), scenario.id + " wrong permission point");
        scenario.checkConfiguration(Map.of("core", 1), Map.of("Fault", "none"), constants);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void replay(final ExecutionScenario scenario) throws Exception {
        var replay = scenario.replay();
        var checks = new PermissionChecks(scenario.inputs.contains("first") ? 1 : 2);
        checks.putAll(SMTP_TLS.generateProperties());
        checks.setProperty("mail.smtp.host", "localhost");
        var session = Session.getInstance(checks);
        var mail = SimpleJavaMail.withConfig(ConfigLoader.builder().withMap(Map.of(LOCK, CURRENT)).load());
        var builder = mail.mailerBuilder(session);
        var shutdownRequested = new CompletableFuture<Future<Void>>();
        var owner = registerOwner(builder, session, shutdownRequested);
        checks.owner.complete(owner);
        try {
            assertThat(checks.inside.await(5, SECONDS)).isTrue();
            // The one-place pool has no borrowers. Only the worker's own reservation can occupy it.
            replay.observe("callback", owner.capacity().hasPoolCapacity() ? "available" : "reserved");
            assertThat(checks.join.get()).isInstanceOf(IllegalStateException.class);
            assertThat(checks.inspect.get()).isInstanceOf(IllegalStateException.class);

            // closeAsync starts cleanup on another thread. Wait for the pool to receive Close before allowing Answer.
            var drain = owner.closeAsync();
            var poolShutdown = shutdownRequested.get(5, SECONDS);
            assertThat(poolShutdown).isNotDone();
            assertThat(drain).isNotDone();
            assertThat(checks.ownerAtReturn).isNotDone();
            replay.observe("session", MailerImpl.selectedOwnerOrNull(session) == owner ? "retained" : "reusable");

            checks.resume.countDown();
            assertThat(checks.ownerAtReturn.get(5, SECONDS)).isSameAs(owner);
            drain.get(10, SECONDS);
            assertThat(poolShutdown).isDone();
            try (Mailer next = builder.withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(0).build()).buildMailer()) {
                replay.observe("session", next.getSession() == session ? "reusable" : "retained");
            }
        } finally {
            checks.resume.countDown();
            owner.closeAsync().get(10, SECONDS);
        }
        replay.finish();
        scenario.report();
    }

    private static Mailer registerOwner(MailerFromSessionBuilder<?> builder, Session session,
            CompletableFuture<Future<Void>> shutdownRequested) {
        var real = ModuleLoader.loadBatchModule();
        var batch = mock(BatchModule.class, delegatesTo(real));
        doAnswer(call -> {
            var shutdown = real.shutdownConnectionPools(session);
            shutdownRequested.complete(shutdown);
            return shutdown;
        }).when(batch).shutdownConnectionPools(same(session));
        try (var modules = mockStatic(ModuleLoader.class, CALLS_REAL_METHODS)) {
            modules.when(ModuleLoader::loadBatchModule).thenReturn(batch);
            return builder.withConnectionPoolConfig(ConnectionPoolConfig.builder().withCoreSize(1).withMaxSize(1).build()).buildMailer();
        }
    }

    private static final class PermissionChecks extends Properties {
        private static final long serialVersionUID = 1L;
        private final AtomicInteger remaining;
        private final CountDownLatch inside = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final CompletableFuture<Mailer> owner = new CompletableFuture<>();
        private final CompletableFuture<Mailer> ownerAtReturn = new CompletableFuture<>();
        private final AtomicReference<Throwable> join = new AtomicReference<>();
        private final AtomicReference<Throwable> inspect = new AtomicReference<>();

        private PermissionChecks(int number) {
            remaining = new AtomicInteger(number);
        }

        @Override public String getProperty(String name) {
            if ("mail.transport.protocol".equals(name) && PoolCallbackScope.isActive() && remaining.decrementAndGet() == 0) {
                try {
                    // The worker can reach the callback before buildMailer returns.
                    var mailer = owner.get(5, SECONDS);
                    join.set(catchThrowable(mailer::close));
                    inspect.set(catchThrowable(mailer.sync().probe()::connection));
                    inside.countDown();
                    if (!resume.await(10, SECONDS)) { throw new AssertionError("Owner never started shutdown"); }
                    ownerAtReturn.complete(MailerImpl.selectedOwnerOrNull(mailer.getSession()));
                    return "changed"; // Decline the pending allocation. No socket is needed for this replay.
                } catch (ExecutionException | TimeoutException | InterruptedException stopped) {
                    throw new AssertionError(stopped);
                }
            }
            return super.getProperty(name);
        }
    }
}
