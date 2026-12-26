package org.simplejavamail.examples.handoff;

import com.sun.net.httpserver.HttpsServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

class HandoffShutdownTest {
    @TempDir
    Path archive;

    @Test
    void interruptDuringRealListenerStopSurvivesTheArchiveWrite() throws Exception {
        var receiver = new HandoffReceiver(archive, false);
        var listener = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var server = mock(HttpsServer.class, delegatesTo(listener));
        try (var handlers = new PackageHandlers()) {
            listener.setExecutor(handlers);
            listener.start();
            install(receiver, "https", server);
            install(receiver, "httpsWorkers", handlers);
            var write = handlers.startWrite(receiver, archive);
            var close = new FutureTask<>(() -> {
                receiver.close();
                return Thread.currentThread().isInterrupted();
            });
            var caller = Thread.ofPlatform().daemon().unstarted(close);
            doAnswer(call -> {
                caller.interrupt();
                listener.stop(call.getArgument(0));
                return null;
            }).when(server).stop(anyInt());
            caller.start();
            try {
                assertTrue(handlers.waitingOrReturned.await(5, SECONDS));
                assertFalse(write.isDone());
            } finally {
                handlers.allowWrite.countDown();
            }
            assertTrue(close.get(5, SECONDS), "The receiver lost the interrupt during listener shutdown");
            assertEquals("saved", Files.readString(write.get(5, SECONDS)));
            assertTrue(handlers.isTerminated());
            verify(server).stop(1);
        } finally {
            listener.stop(0);
        }
    }

    @Test
    void closeWaitsForTheLastWriteEvenWhenTheCallerIsInterrupted() throws Exception {
        var receiver = new HandoffReceiver(archive, false);
        var server = mock(HttpsServer.class);
        try (var handlers = new PackageHandlers()) {
            install(receiver, "https", server);
            install(receiver, "httpsWorkers", handlers);
            var write = handlers.startWrite(receiver, archive);
            var closing = new FutureTask<>(() -> {
                Thread.currentThread().interrupt();
                try {
                    receiver.close();
                    return Thread.currentThread().isInterrupted();
                } finally {
                    handlers.waitingOrReturned.countDown();
                }
            });
            Thread.ofPlatform().daemon().start(closing);
            try {
                assertTrue(handlers.waitingOrReturned.await(5, SECONDS));
                verify(server).stop(1);
                assertFalse(handlers.isTerminated());
                assertTrue(handlers.sawWait, "Close returned without waiting for the active handler");
                assertFalse(closing.isDone());
            } finally {
                handlers.allowWrite.countDown();
            }
            assertTrue(closing.get(5, SECONDS), "Close lost the caller's interruption");
            assertEquals("saved", Files.readString(write.get(5, SECONDS)));
            assertTrue(handlers.isTerminated());
            receiver.close();
            verify(server).stop(1);
        }
    }

    @Test
    void bothCloseCallersWaitThroughAnInterruptionDuringTheWrite() throws Exception {
        var receiver = new HandoffReceiver(archive, false);
        try (var handlers = new PackageHandlers()) {
            install(receiver, "httpsWorkers", handlers);
            var write = handlers.startWrite(receiver, archive);
            var first = new FutureTask<>(() -> {
                receiver.close();
                return Thread.currentThread().isInterrupted();
            });
            var second = new FutureTask<>(() -> {
                receiver.close();
                return write.isDone();
            });
            var caller = Thread.ofPlatform().daemon().start(first);
            try {
                assertTrue(handlers.waitingOrReturned.await(5, SECONDS));
                caller.interrupt();
                assertTrue(handlers.interruptedDuringWait.await(5, SECONDS));
                var other = Thread.ofPlatform().daemon().start(second);
                awaitBlockedCloseOrReturn(other);
                assertFalse(second.isDone(), "The other caller returned before the handler finished");
            } finally {
                handlers.allowWrite.countDown();
            }
            assertTrue(first.get(5, SECONDS), "The interrupted caller must get its signal back");
            assertTrue(second.get(5, SECONDS));
            assertEquals("saved", Files.readString(write.get(5, SECONDS)));
        }
    }

    private static void awaitBlockedCloseOrReturn(Thread caller) throws InterruptedException {
        long start = System.nanoTime();
        while (caller.isAlive() && caller.getState() == Thread.State.RUNNABLE) {
            assertTrue(System.nanoTime() - start < SECONDS.toNanos(5), "Second close did not reach the drain");
            Thread.sleep(1);
        }
    }

    @Test
    void shutdownHookFinishesOnlyAfterTheArchiveWrite() throws Exception {
        var output = archive.resolve("child.log");
        var arguments = archive.resolve("child.args");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(arguments, "-cp\n\"" + classpath.replace('\\', '/') + "\"\n" + ShutdownProcess.class.getName());
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + arguments, archive.toString()).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(child.waitFor(20, SECONDS), "Receiver shutdown did not finish");
            var log = Files.readString(output);
            assertEquals(0, child.exitValue(), log);
            assertTrue(Files.exists(archive.resolve("closed")), log);
            assertEquals("saved", Files.readString(archive.resolve("package")));
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                child.waitFor(5, SECONDS);
            }
        }
    }

    /** Exercise the receiver's real close without binding its fixed HTTPS port or loading the Docker identity. */
    private static void install(HandoffReceiver receiver, String name, Object value) throws ReflectiveOperationException {
        var field = HandoffReceiver.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(receiver, value);
    }

    private static final class PackageHandlers extends ThreadPoolExecutor {
        final CountDownLatch waitingOrReturned = new CountDownLatch(1);
        final CountDownLatch allowWrite = new CountDownLatch(1);
        final CountDownLatch interruptedDuringWait = new CountDownLatch(1);
        volatile boolean sawWait;
        private HandoffReceiver receiver;

        PackageHandlers() {
            super(1, 1, 0, SECONDS, new LinkedBlockingQueue<>());
        }

        Future<Path> startWrite(HandoffReceiver receiver, Path archive) throws Exception {
            this.receiver = receiver;
            var entered = new CountDownLatch(1);
            var write = submit(() -> {
                entered.countDown();
                try {
                    allowWrite.await();
                } catch (InterruptedException stopped) {
                    // Hold the worker until the test releases it, so early close and interrupted
                    // archive writes are independently observable failures.
                    allowWrite.await();
                    throw new AssertionError("Shutdown interrupted the archive write", stopped);
                }
                // Real package acceptance also needs this monitor. Close cannot hold it while waiting.
                synchronized (receiver) {
                    return Files.writeString(archive.resolve("package"), "saved");
                }
            });
            assertTrue(entered.await(5, SECONDS));
            return write;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            sawWait = true;
            waitingOrReturned.countDown();
            // Fail at the blocking call itself if a future close holds the monitor needed by the writer.
            // Otherwise a deadlock in the application would also prevent this test from cleaning up.
            assertFalse(Thread.holdsLock(receiver), "Close holds the archive writer's monitor");
            try {
                return super.awaitTermination(timeout, unit);
            } catch (InterruptedException interrupted) {
                interruptedDuringWait.countDown();
                throw interrupted;
            }
        }
    }

    public static final class ShutdownProcess {
        public static void main(String[] args) throws Exception {
            Path archive = Path.of(args[0]);
            var receiver = new HandoffReceiver(archive, false);
            var handlers = new PackageHandlers();
            var listener = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            listener.setExecutor(handlers);
            listener.start();
            install(receiver, "https", listener);
            install(receiver, "httpsWorkers", handlers);
            var write = handlers.startWrite(receiver, archive);
            Thread.startVirtualThread(() -> {
                try {
                    handlers.waitingOrReturned.await();
                    handlers.allowWrite.countDown();
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    receiver.close();
                    if (!write.isDone() || !handlers.isTerminated()) {
                        throw new AssertionError("Shutdown hook returned with the archive worker still active");
                    }
                    Files.writeString(archive.resolve("closed"), "done");
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }));
            System.exit(0);
        }
    }
}
