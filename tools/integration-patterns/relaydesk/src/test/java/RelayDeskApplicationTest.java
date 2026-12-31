import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.simplejavamail.examples.support.ExampleHttp;
import org.simplejavamail.examples.support.SqlStore;
import org.simplejavamail.api.mailer.CapacityListenerBuilder;
import org.simplejavamail.api.mailer.CapacityRegistration;
import org.simplejavamail.api.mailer.Mailer;

import java.net.URI;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.*;

class RelayDeskApplicationTest {
    private final SqlStore database = mock(SqlStore.class);
    private final Runnable wake = mock(Runnable.class);
    private final ExampleHttp.Request request = new ExampleHttp.Request("POST", URI.create("/jobs?id=ticket"), new byte[0], Map.of());

    @Test
    void shutdownBeforeStartupCannotRestoreARoute() throws Exception {
        try (var stores = mockConstruction(SqlStore.class);
             var servers = mockConstruction(ExampleHttp.class)) {
            var application = new RelayDeskApplication();
            application.close();
            assertThrows(IllegalStateException.class, application::start);
            verify(stores.constructed().getFirst(), never()).rows(contains("FROM rd_routes"), anyString());
            verify(servers.constructed().getFirst(), never()).start();
        }
    }

    @Test
    void aFailedSecondRouteDrainsTheFirstAndClosesStorageOnce() throws Exception {
        var first = mock(Mailer.class);
        var capacity = mock(Mailer.Capacity.class);
        var builder = mock(CapacityListenerBuilder.class, RETURNS_SELF);
        var listener = mock(CapacityRegistration.class);
        when(first.capacity()).thenReturn(capacity);
        when(capacity.listener()).thenReturn(builder);
        when(builder.registerPaused()).thenReturn(listener);
        when(listener.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        when(first.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
        var failed = new IllegalStateException("Second route unavailable");
        var starts = new AtomicInteger();
        try (var stores = mockConstruction(SqlStore.class, (store, context) ->
                    when(store.rows(contains("FROM rd_routes"), anyString()))
                            .thenReturn(List.of(Map.of("revision", 1, "paused", false))));
             var servers = mockConstruction(ExampleHttp.class);
             var examples = mockStatic(RelayDeskMailExamples.class, call -> {
                 // Only Mailer construction starts a new route. Let the first route's sample check succeed.
                 if (call.getMethod().getReturnType() != Mailer.class) return null;
                 if (starts.incrementAndGet() == 1) return first;
                 throw failed;
             })) {
            var application = new RelayDeskApplication();
            try {
                assertSame(failed, assertThrows(IllegalStateException.class, application::start));
                var order = inOrder(listener, first, stores.constructed().getFirst());
                order.verify(listener).resume();
                order.verify(listener).closeAsync();
                order.verify(first).closeAsync();
                order.verify(stores.constructed().getFirst()).close();
                verify(servers.constructed().getFirst(), never()).start();
            } finally {
                application.close();
            }
            verify(stores.constructed().getFirst()).close();
        }
    }

    @Test
    void aStatusReadKeepsItsOwnRevisionAndRetirementCountDuringReplacement() {
        var active = new RelayDeskApplication.RouteStatus("a", 7, false, 2);
        var paused = active.pause();
        var drained = paused.afterDrain();
        var replacement = drained.activate(8);
        assertEquals(new RelayDeskApplication.RouteStatus("a", 7, false, 2), active);
        assertEquals(new RelayDeskApplication.RouteStatus("a", 7, true, 2), paused);
        assertEquals(new RelayDeskApplication.RouteStatus("a", 7, true, 3), drained);
        assertEquals(new RelayDeskApplication.RouteStatus("a", 8, false, 3), replacement);
    }

    @Test
    void aCallbackAlreadyRunningWhenTheRoutePausesCannotClaimAnotherReply() throws Exception {
        var connection = mock(Connection.class);
        when(database.transaction(any())).thenAnswer(call -> call.<SqlStore.Transaction<?>>getArgument(0).run(connection));
        try (var sql = mockStatic(SqlStore.class)) {
            sql.when(() -> SqlStore.rows(eq(connection), contains("FOR UPDATE"), eq("a")))
                    .thenReturn(List.of(Map.of("paused", true, "revision", 1)),
                            List.of(Map.of("paused", false, "revision", 2)));

            assertTrue(RelayDeskApplication.claimNextReadyJob(database, "a", 1).isEmpty(), "paused route");
            assertTrue(RelayDeskApplication.claimNextReadyJob(database, "a", 1).isEmpty(), "newer revision");
            sql.verify(() -> SqlStore.rows(eq(connection), contains("FOR UPDATE"), eq("a")), times(2));
            sql.verifyNoMoreInteractions();
        }
    }

    @Test
    void onlyAnUnchangedUnpausedDemoRouteCanStartWithTheInitialCredential() {
        when(database.update(startsWith("UPDATE rd_routes SET paused=true"), eq("a"))).thenReturn(1);
        when(database.rows(contains("FROM rd_routes"), eq("a"))).thenReturn(
                List.of(Map.of("revision", 1, "paused", false)),
                List.of(Map.of("revision", 1, "paused", true)),
                List.of(Map.of("revision", 8, "paused", false)));

        assertEquals(new RelayDeskApplication.RouteState(1, false), RelayDeskApplication.restoreRoute(database, "a"));
        assertEquals(new RelayDeskApplication.RouteState(1, true), RelayDeskApplication.restoreRoute(database, "a"));
        assertEquals(new RelayDeskApplication.RouteState(8, true), RelayDeskApplication.restoreRoute(database, "a"));
        verify(database).update(startsWith("UPDATE rd_routes SET paused=true"), eq("a"));
    }

    @Test
    void redeliveringAfterALostCommitAcknowledgementWakesTheOriginalJob() {
        when(database.update(contains("ON CONFLICT DO NOTHING"), eq("ticket"), eq("a"), eq("happy")))
                .thenThrow(new IllegalStateException("Commit succeeded but the connection broke")).thenReturn(0);
        when(database.rows(contains("id=? AND tenant=?"), eq("ticket"), eq("a")))
                .thenReturn(List.of(Map.of("state", "READY")));

        assertThrows(IllegalStateException.class, () -> RelayDeskApplication.enqueue(database, "a", request, wake));
        verifyNoInteractions(wake);
        RelayDeskApplication.enqueue(database, "a", request, wake);
        verify(wake).run();
    }

    @ParameterizedTest
    @ValueSource(strings = {"SENDING", "SUBMITTED", "HELD", "HELD_AFTER_RESTART"})
    void redeliveryLeavesAnExistingAttemptAlone(String state) {
        when(database.rows(contains("id=? AND tenant=?"), eq("ticket"), eq("a")))
                .thenReturn(List.of(Map.of("state", state)));
        RelayDeskApplication.enqueue(database, "a", request, wake);
        verifyNoInteractions(wake);
    }

    @Test
    void aJobFromAnotherTenantCannotWakeThisRoute() {
        assertThrows(ExampleHttp.Rejection.class, () -> RelayDeskApplication.enqueue(database, "b", request, wake));
        verifyNoInteractions(wake);
    }
}
