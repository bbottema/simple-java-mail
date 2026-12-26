package org.simplejavamail.examples.support;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.FutureTask;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class ExampleHttpTest {
    enum InterruptAt { BEFORE_CLOSE, STOPPING_LISTENER, WAITING_FOR_HANDLER }

    @ParameterizedTest
    @EnumSource(InterruptAt.class)
    void interruptedCloseStillLetsTheRequestFinish(InterruptAt phase) throws Exception {
        var listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var server = mock(HttpServer.class, delegatesTo(listener));
        ExampleHttp http;
        try (var factory = mockStatic(HttpServer.class)) {
            factory.when(() -> HttpServer.create(any(InetSocketAddress.class), anyInt())).thenReturn(server);
            http = new ExampleHttp();
        }
        var workers = (ExecutorService) listener.getExecutor();
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var saved = new CountDownLatch(1);
        http.route("/jobs", request -> {
            entered.countDown();
            finish.await();
            saved.countDown();
            return "saved";
        });
        http.start();

        var close = new FutureTask<>(() -> {
            if (phase == InterruptAt.BEFORE_CLOSE) {
                Thread.currentThread().interrupt();
            }
            http.close();
            return Thread.currentThread().isInterrupted();
        });
        var caller = Thread.ofPlatform().daemon().unstarted(close);
        // Deliver the signal after the owner has started closing, at entry to the real JDK stop.
        doAnswer(call -> {
            if (phase == InterruptAt.STOPPING_LISTENER) {
                caller.interrupt();
            }
            listener.stop(call.getArgument(0));
            return null;
        }).when(server).stop(anyInt());

        try (var socket = new Socket()) {
            socket.connect(listener.getAddress());
            socket.getOutputStream().write("GET /jobs HTTP/1.0\r\n\r\n".getBytes(US_ASCII));
            assertTrue(entered.await(5, SECONDS));
            caller.start();
            awaitDrainOrEarlyReturn(workers, caller);
            if (phase == InterruptAt.WAITING_FOR_HANDLER) {
                caller.interrupt();
                // Wait for the caller to handle the signal before releasing the writer.
                long start = System.nanoTime();
                while (caller.isInterrupted() && caller.isAlive()) {
                    assertTrue(System.nanoTime() - start < SECONDS.toNanos(5));
                    Thread.sleep(1);
                }
            }
        } finally {
            finish.countDown();
            if (caller.getState() == Thread.State.NEW) {
                caller.start();
            }
        }
        assertTrue(close.get(5, SECONDS), "The caller lost its interrupt during " + phase);
        assertTrue(workers.isTerminated());
        assertEquals(0, saved.getCount(), "Shutdown interrupted a live HTTP handler");
        verify(server).stop(1);
    }

    @Test
    void aListenerFailureStillDrainsTheHandlersAndReachesTheCallerIntact() throws Exception {
        var server = mock(HttpServer.class);
        ExampleHttp http;
        try (var factory = mockStatic(HttpServer.class)) {
            factory.when(() -> HttpServer.create(any(InetSocketAddress.class), anyInt())).thenReturn(server);
            http = new ExampleHttp();
        }
        var executor = org.mockito.ArgumentCaptor.forClass(ExecutorService.class);
        verify(server).setExecutor(executor.capture());
        var failed = new IllegalStateException("listener failed");
        var caller = Thread.currentThread();
        doAnswer(call -> {
            caller.interrupt();
            throw failed;
        }).when(server).stop(1);
        try {
            assertSame(failed, assertThrows(IllegalStateException.class, http::close));
            assertTrue(Thread.currentThread().isInterrupted());
            assertTrue(executor.getValue().isTerminated());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void shutdownKeepsTheDatabaseAvailableUntilTheLastHandlerReturns() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExampleHttp http;
        try (var factory = mockStatic(HttpServer.class)) {
            factory.when(() -> HttpServer.create(any(InetSocketAddress.class), anyInt())).thenReturn(server);
            http = new ExampleHttp();
        }
        var workers = (ExecutorService) server.getExecutor();
        var entered = new CountDownLatch(1);
        var finishRequest = new CountDownLatch(1);
        var events = new ConcurrentLinkedQueue<String>();
        http.route("/jobs", request -> {
            entered.countDown();
            finishRequest.await();
            events.add("last database write");
            return "saved";
        });
        http.start();

        var close = new FutureTask<Void>(() -> {
            http.close();
            events.add("database closed");
            return null;
        });
        var shutdown = new Thread(close);
        try (var socket = new Socket()) {
            socket.connect(server.getAddress());
            socket.getOutputStream().write("GET /jobs HTTP/1.0\r\n\r\n".getBytes(US_ASCII));
            assertTrue(entered.await(5, SECONDS));
            shutdown.start();
            // The HTTP exchange can be over while the handler still has a write to finish.
            awaitDrainOrEarlyReturn(workers, shutdown);
        } finally {
            finishRequest.countDown();
            if (shutdown.getState() == Thread.State.NEW) {
                shutdown.start();
            }
            close.get(5, SECONDS);
            assertTrue(workers.awaitTermination(5, SECONDS));
        }
        assertEquals(List.of("last database write", "database closed"), List.copyOf(events));
    }

    private static void awaitDrainOrEarlyReturn(ExecutorService workers, Thread shutdown) throws InterruptedException {
        long start = System.nanoTime();
        while (shutdown.isAlive()) {
            var state = shutdown.getState();
            if (workers.isShutdown() && (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING)) {
                return;
            }
            assertTrue(System.nanoTime() - start < SECONDS.toNanos(5), "HTTP shutdown did not reach the worker drain");
            Thread.sleep(1);
        }
    }

    @Test
    void evidenceFetchClosesItsClientAfterSuccess() throws Exception {
        HttpClient client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn(new byte[]{1, 2, 3});
        when(client.send(any(), any(HttpResponse.BodyHandler.class))).thenReturn(response);

        try (var factory = mockStatic(HttpClient.class)) {
            factory.when(HttpClient::newHttpClient).thenReturn(client);
            assertArrayEquals(new byte[]{1, 2, 3}, ExampleHttp.getBytes("http://fixture.example.test/proof"));
        }

        verify(client).close();
    }

    @Test
    void evidenceFetchClosesItsClientWithoutReplacingTheRequestFailure() throws Exception {
        HttpClient client = mock(HttpClient.class);
        var failure = new IOException("unavailable");
        when(client.send(any(), any(HttpResponse.BodyHandler.class))).thenThrow(failure);

        try (var factory = mockStatic(HttpClient.class)) {
            factory.when(HttpClient::newHttpClient).thenReturn(client);
            assertSame(failure, assertThrows(IOException.class, () -> ExampleHttp.getBytes("http://fixture.example.test/proof")));
        }

        verify(client).close();
    }
}
