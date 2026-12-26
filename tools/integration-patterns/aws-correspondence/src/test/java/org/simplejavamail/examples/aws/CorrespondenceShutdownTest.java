package org.simplejavamail.examples.aws;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.simplejavamail.api.mailer.Mailer;
import org.simplejavamail.examples.support.ExampleHttp;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class CorrespondenceShutdownTest {
    @Test
    void interruptionAtLocalListenerStopReachesThePollerWaitAndPermitsRetry() throws Exception {
        try (var fixture = new ActiveWorker()) {
            var listener = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            var server = mock(HttpServer.class, delegatesTo(listener));
            ExampleHttp http;
            try (var factory = mockStatic(HttpServer.class)) {
                factory.when(() -> HttpServer.create(any(InetSocketAddress.class), anyInt())).thenReturn(server);
                http = new ExampleHttp();
            }
            http.start();
            fixture.install("http", http);
            var caller = Thread.currentThread();
            doAnswer(call -> {
                caller.interrupt();
                listener.stop(call.getArgument(0));
                return null;
            }).when(server).stop(anyInt());
            // A lost signal would wait for 30 seconds. Fail immediately in that case.
            doAnswer(call -> Thread.currentThread().isInterrupted() && fixture.executor.awaitTermination(30, SECONDS))
                    .when(fixture.workers).awaitTermination(30, SECONDS);
            try {
                var failure = assertThrows(IllegalStateException.class, fixture.application::close);
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertTrue(Thread.currentThread().isInterrupted());
                verifyNoInteractions(fixture.mailer, fixture.queues, fixture.database, fixture.objects);
            } finally {
                Thread.interrupted();
            }
            doAnswer(delegatesTo(fixture.executor)).when(fixture.workers).awaitTermination(30, SECONDS);
            fixture.finishWork();
            fixture.application.close();
            verify(server).stop(1);
            verify(fixture.mailer).close();
            verify(fixture.queues).close();
            verify(fixture.database).close();
            verify(fixture.objects).close();
        }
    }

    @Test
    void aPollerFinishingDuringHttpShutdownDoesNotHideTheInterruption() throws Exception {
        try (var fixture = new ActiveWorker()) {
            doAnswer(call -> {
                fixture.finishWork();
                assertTrue(fixture.executor.awaitTermination(5, SECONDS));
                Thread.currentThread().interrupt();
                return null;
            }).when(fixture.http).close();
            try {
                var failure = assertThrows(IllegalStateException.class, fixture.application::close);
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertTrue(Thread.currentThread().isInterrupted());
                verifyNoInteractions(fixture.mailer, fixture.queues, fixture.database, fixture.objects);
            } finally {
                Thread.interrupted();
            }
            fixture.application.close();
            verify(fixture.mailer).close();
            verify(fixture.objects).close();
        }
    }

    @Test
    void interruptedWaitKeepsClientsOpenUntilTheWorkerFinishesAndCloseIsRetried() throws Exception {
        try (var fixture = new ActiveWorker()) {
            try {
                Thread.currentThread().interrupt();
                var failure = assertThrows(IllegalStateException.class, fixture.application::close);
                assertInstanceOf(InterruptedException.class, failure.getCause());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            fixture.verifyRetry();
        }
    }

    @Test
    void timeoutKeepsClientsOpenForTheFinalAcknowledgement() throws Exception {
        try (var fixture = new ActiveWorker()) {
            // Exercise the timeout branch while the real consumer is busy, without waiting thirty seconds.
            doReturn(false).when(fixture.workers).awaitTermination(30, SECONDS);
            assertThrows(IllegalStateException.class, fixture.application::close);
            verify(fixture.workers).awaitTermination(30, SECONDS);
            assertFalse(Thread.currentThread().isInterrupted());
            doAnswer(delegatesTo(fixture.executor)).when(fixture.workers).awaitTermination(30, SECONDS);
            fixture.verifyRetry();
        }
    }

    @Test
    void cloudShutdownWithNoLocalServerWaitsForWorkBeforeReleasingItsClients() throws Exception {
        try (var fixture = new ActiveWorker()) {
            fixture.install("http", null);
            doAnswer(call -> {
                assertTrue(fixture.executor.isTerminated(), "The consumer still owns its clients");
                return null;
            }).when(fixture.mailer).close();
            fixture.finishWork();
            fixture.application.close();
            verifyNoInteractions(fixture.http);
            verify(fixture.mailer).close();
            verify(fixture.queues).close();
            verify(fixture.database).close();
            verify(fixture.objects).close();
        }
    }

    @Test
    void finalCleanupStillAttemptsEveryIndependentClientAndKeepsBothFailures() throws Exception {
        try (var fixture = new ActiveWorker()) {
            fixture.finishWork();
            var first = new IllegalStateException("Mailer cleanup failed");
            var second = new IllegalStateException("Queue cleanup failed");
            doThrow(first).when(fixture.mailer).close();
            doThrow(second).when(fixture.queues).close();

            var failure = assertThrows(IllegalStateException.class, fixture.application::close);
            assertSame(first, failure.getCause());
            assertArrayEquals(new Throwable[]{second}, first.getSuppressed());
            verify(fixture.database).close();
            verify(fixture.objects).close();
        }
    }

    /** Exercise the real close path without constructing AWS clients or contacting a relay. */
    private static final class ActiveWorker implements AutoCloseable {
        final CorrespondenceWorker application = mock(CorrespondenceWorker.class, CALLS_REAL_METHODS);
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final ExecutorService workers = mock(ExecutorService.class, delegatesTo(executor));
        final Mailer mailer = mock(Mailer.class);
        final SqsClient queues = mock(SqsClient.class);
        final DynamoDbClient database = mock(DynamoDbClient.class);
        final S3Client objects = mock(S3Client.class);
        final ExampleHttp http = mock(ExampleHttp.class);
        final AtomicBoolean running = new AtomicBoolean(true);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch acknowledged = new CountDownLatch(1);

        ActiveWorker() throws Exception {
            install("running", running);
            install("workers", workers);
            install("mailer", mailer);
            install("http", http);
            install("queues", queues);
            install("database", database);
            install("objects", objects);
            var entered = new CountDownLatch(1);
            executor.execute(() -> {
                entered.countDown();
                try {
                    release.await();
                    acknowledged.countDown();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(entered.await(5, SECONDS));
        }

        private void install(String name, Object dependency) throws ReflectiveOperationException {
            var field = CorrespondenceWorker.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(application, dependency);
        }

        void verifyRetry() throws Exception {
            assertFalse(running.get());
            assertTrue(executor.isShutdown());
            assertFalse(executor.isTerminated());
            verify(http).close();
            verifyNoInteractions(mailer, queues, database, objects);

            finishWork();
            application.close();
            application.close();
            verify(http).close();
            verify(mailer).close();
            verify(queues).close();
            verify(database).close();
            verify(objects).close();
        }

        void finishWork() throws InterruptedException {
            release.countDown();
            assertTrue(acknowledged.await(5, SECONDS));
        }

        @Override
        public void close() {
            release.countDown();
            executor.close();
        }
    }
}
